//! Нотариус-сервер на общем Rust-ядре (sccore): тот же движок журнала, что и на телефонах.
//! HTTP-нотариус с журналом, который фиксируется Raft-кворумом.
//!
//! Эндпоинты, совместимые с телефонным StorageServer:
//!   GET  /n/v1/info        — ключ нотариуса и параметры сети
//!   POST /n/v1/challenge   — одноразовый nonce для регистрации
//!   POST /n/v1/tx          — подписать заявку, вернуть запись журнала
//!   GET  /n/v1/ledger?from=N — записи журнала с номера N
//!   /p2p/v1/*              — совместимое с Android файловое P2P-хранилище
//!
//! Переменные окружения: SC_PORT (8090), SC_DATA, SC_ADMIN, SC_QUORUM_BOOTSTRAP,
//! SC_YGG_ADDR, SC_YGG_NODE, SC_YGG_TARGET, SC_YGG_PEERS, SC_PUBLIC_PORT, SC_SOCKS, SC_BOOTSTRAP.
//! Команды консоли: help, status, peers, raft-add, raft-promote, logs [1..500], quit.
//! Не входит: аппаратная аттестация.

#[path = "scserver/p2p.rs"]
mod p2p;
#[path = "scserver/raft.rs"]
mod raft;

use std::collections::VecDeque;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Ipv6Addr, SocketAddr, TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex, OnceLock};

use p2p::{now_ms, P2pDb, SyncCursor, MAX_PAGE};
use sccore::binfmt::{to_hex, Reader, Writer};
use sccore::Engine;

struct Store {
    eng: Engine,
    seed: [u8; 32],
    admin_key_hex: String,
    bootstrap_urls: Vec<String>,
    rows: Vec<Vec<u8>>,
    ledger_path: PathBuf,
    p2p: P2pDb,
    raft: Arc<raft::ServerRaft>,
    socks: Option<SocketAddr>,
}

struct YggNodeRuntime {
    child: Child,
    address: Ipv6Addr,
    socks: Option<SocketAddr>,
    connected_peers: Arc<AtomicUsize>,
    best_peer_rtt_ms: Arc<AtomicUsize>,
}

impl Drop for YggNodeRuntime {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

static RECENT_LOGS: OnceLock<Mutex<VecDeque<String>>> = OnceLock::new();

fn log_line(line: impl Into<String>) {
    let line = line.into();
    println!("{line}");
    let logs = RECENT_LOGS.get_or_init(|| Mutex::new(VecDeque::new()));
    let mut logs = logs.lock().unwrap();
    if logs.len() == 500 {
        logs.pop_front();
    }
    logs.push_back(line);
}

fn recent_logs(limit: usize) -> Vec<String> {
    RECENT_LOGS
        .get_or_init(|| Mutex::new(VecDeque::new()))
        .lock()
        .unwrap()
        .iter()
        .rev()
        .take(limit)
        .rev()
        .cloned()
        .collect()
}

fn read_env_port(name: &str, default: u16) -> Result<u16, Box<dyn std::error::Error>> {
    match std::env::var(name) {
        Ok(value) => Ok(value.parse()?),
        Err(std::env::VarError::NotPresent) => Ok(default),
        Err(error) => Err(error.into()),
    }
}

fn read_env_bool(name: &str, default: bool) -> Result<bool, Box<dyn std::error::Error>> {
    match std::env::var(name) {
        Ok(value) if value == "1" || value.eq_ignore_ascii_case("true") => Ok(true),
        Ok(value) if value == "0" || value.eq_ignore_ascii_case("false") => Ok(false),
        Ok(_) => Err(format!("{name} must be true or false").into()),
        Err(std::env::VarError::NotPresent) => Ok(default),
        Err(error) => Err(error.into()),
    }
}

fn parse_ygg_peer_uris(value: &str) -> Result<Vec<String>, String> {
    let mut peers = Vec::new();
    for peer in value
        .split(',')
        .map(str::trim)
        .filter(|peer| !peer.is_empty())
    {
        let endpoint = peer
            .strip_prefix("tcp://")
            .ok_or_else(|| format!("invalid Ygg peer {peer:?}: expected tcp://host:port"))?;
        if endpoint.contains(['/', '?', '#', '@']) {
            return Err(format!(
                "invalid Ygg peer {peer:?}: expected a plain TCP address"
            ));
        }
        let (host, port) = endpoint
            .rsplit_once(':')
            .ok_or_else(|| format!("invalid Ygg peer {peer:?}: missing port"))?;
        let port = port
            .parse::<u16>()
            .ok()
            .filter(|port| *port > 0)
            .ok_or_else(|| format!("invalid Ygg peer {peer:?}: port must be 1..65535"))?;
        let host = if let Some(host) = host
            .strip_prefix('[')
            .and_then(|host| host.strip_suffix(']'))
        {
            host.parse::<Ipv6Addr>()
                .map_err(|_| format!("invalid Ygg peer {peer:?}: bad IPv6 address"))?;
            format!("[{host}]")
        } else {
            if host.is_empty()
                || host.contains(':')
                || !host
                    .chars()
                    .all(|ch| ch.is_ascii_alphanumeric() || matches!(ch, '.' | '-'))
            {
                return Err(format!("invalid Ygg peer {peer:?}: bad host"));
            }
            host.to_owned()
        };
        let normalized = format!("tcp://{host}:{port}");
        if !peers.contains(&normalized) {
            peers.push(normalized);
        }
    }
    Ok(peers)
}

fn write_ygg_peer_file(
    data_dir: &Path,
    peers: &[String],
) -> Result<Option<PathBuf>, Box<dyn std::error::Error>> {
    if peers.is_empty() {
        return Ok(None);
    }
    let mut manual_peers = serde_json::Map::new();
    for peer in peers {
        manual_peers.insert(peer.clone(), serde_json::json!({"up": true}));
    }
    let contents = serde_json::json!({"stayConnect-manual-peers": manual_peers});
    let path = data_dir.join("ygg-manual-peers.json");
    std::fs::write(&path, serde_json::to_vec(&contents)?)?;
    Ok(Some(path))
}

fn configured_socks() -> Result<Option<SocketAddr>, Box<dyn std::error::Error>> {
    match std::env::var("SC_SOCKS") {
        Ok(value) if value.eq_ignore_ascii_case("none") || value.is_empty() => Ok(None),
        Ok(value) => Ok(Some(value.parse()?)),
        Err(std::env::VarError::NotPresent) => Ok(Some("127.0.0.1:17720".parse()?)),
        Err(error) => Err(error.into()),
    }
}

fn default_ygg_node_path() -> Result<PathBuf, Box<dyn std::error::Error>> {
    let exe = std::env::current_exe()?;
    let parent = exe
        .parent()
        .ok_or("server executable has no parent directory")?;
    Ok(parent.join("stayconnect-tcp-node-linux-x86_64"))
}

fn start_ygg_node(
    data_dir: &Path,
    app_port: u16,
    public_port: u16,
    socks: Option<SocketAddr>,
) -> Result<Option<YggNodeRuntime>, Box<dyn std::error::Error>> {
    let setting = std::env::var("SC_YGG_NODE").unwrap_or_default();
    if setting.eq_ignore_ascii_case("off") {
        return Ok(None);
    }
    let path = if setting.is_empty() {
        default_ygg_node_path()?
    } else {
        PathBuf::from(setting)
    };
    if !path.is_file() {
        if std::env::var_os("SC_YGG_NODE").is_none() {
            log_line(format!(
                "Ygg: bundled tcp_node not found at {}; set SC_YGG_NODE=off to use an external node",
                path.display()
            ));
            return Ok(None);
        }
        return Err(format!("tcp_node executable not found: {}", path.display()).into());
    }
    if socks.is_some_and(|addr| !addr.ip().is_loopback()) {
        return Err("SC_SOCKS must be a loopback address when using the bundled tcp_node".into());
    }
    let target: u8 = std::env::var("SC_YGG_TARGET")
        .unwrap_or_else(|_| "4".into())
        .parse()?;
    if !(1..=32).contains(&target) {
        return Err("SC_YGG_TARGET must be between 1 and 32".into());
    }
    let manual_peers = parse_ygg_peer_uris(&std::env::var("SC_YGG_PEERS").unwrap_or_default())
        .map_err(|error| std::io::Error::new(std::io::ErrorKind::InvalidInput, error))?;
    let peer_file = write_ygg_peer_file(data_dir, &manual_peers)?;

    let key_path = data_dir.join("ygg.key");
    let mut command = Command::new(&path);
    command
        .arg("--key")
        .arg(&key_path)
        .arg("--target")
        .arg(target.to_string())
        .arg("--forward")
        .arg(format!("{public_port}:{app_port}"))
        .arg("--open")
        .arg(public_port.to_string())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(peer_file) = peer_file {
        command.arg("--peers").arg(peer_file);
        log_line(format!(
            "Ygg: configured {} manual peer(s)",
            manual_peers.len()
        ));
    }
    if let Some(socks) = socks {
        command.arg("--socks").arg(socks.to_string());
    }
    let mut child = command.spawn()?;
    let stdout = child
        .stdout
        .take()
        .ok_or("tcp_node stdout was not captured")?;
    let stderr = child
        .stderr
        .take()
        .ok_or("tcp_node stderr was not captured")?;
    let (address_tx, address_rx) = mpsc::channel();
    let connected_peers = Arc::new(AtomicUsize::new(0));
    let best_peer_rtt_ms = Arc::new(AtomicUsize::new(0));
    let peer_count = Arc::clone(&connected_peers);
    let best_rtt = Arc::clone(&best_peer_rtt_ms);
    std::thread::spawn(move || {
        for line in BufReader::new(stdout).lines() {
            match line {
                Ok(line) => {
                    if let Some(address) = line
                        .strip_prefix("device address:")
                        .and_then(|value| value.trim().parse::<Ipv6Addr>().ok())
                    {
                        let _ = address_tx.send(address);
                    }
                    if let Some(count) = line
                        .strip_prefix("peers:")
                        .and_then(|value| value.split_whitespace().next())
                        .and_then(|value| value.parse::<usize>().ok())
                    {
                        peer_count.store(count, Ordering::Relaxed);
                        best_rtt.store(0, Ordering::Relaxed);
                    }
                    if line.trim_start().starts_with("out ") {
                        if let Some(rtt) = line
                            .split_once("rtt=")
                            .and_then(|(_, value)| value.split_whitespace().next())
                            .and_then(|value| value.parse::<usize>().ok())
                        {
                            let current = best_rtt.load(Ordering::Relaxed);
                            if current == 0 || rtt < current {
                                best_rtt.store(rtt, Ordering::Relaxed);
                            }
                        }
                    }
                    log_line(format!("[tcp_node] {line}"));
                }
                Err(error) => {
                    log_line(format!("[tcp_node] stdout error: {error}"));
                    break;
                }
            }
        }
    });
    std::thread::spawn(move || {
        for line in BufReader::new(stderr).lines() {
            match line {
                Ok(line) => log_line(format!("[tcp_node] {line}")),
                Err(error) => {
                    log_line(format!("[tcp_node] stderr error: {error}"));
                    break;
                }
            }
        }
    });
    let address = match address_rx.recv_timeout(std::time::Duration::from_secs(60)) {
        Ok(address) if address.octets()[0] & 0xfe == 0x02 => address,
        Ok(address) => {
            let _ = child.kill();
            let _ = child.wait();
            return Err(format!("tcp_node reported a non-Yggdrasil address: {address}").into());
        }
        Err(error) => {
            let _ = child.kill();
            let _ = child.wait();
            return Err(format!("tcp_node did not report its Ygg address: {error}").into());
        }
    };
    Ok(Some(YggNodeRuntime {
        child,
        address,
        socks,
        connected_peers,
        best_peer_rtt_ms,
    }))
}

fn configured_ygg_addr() -> Result<Option<Ipv6Addr>, Box<dyn std::error::Error>> {
    match std::env::var("SC_YGG_ADDR") {
        Ok(value) => {
            let address: Ipv6Addr = value.parse()?;
            if address.octets()[0] & 0xfe != 0x02 {
                return Err("SC_YGG_ADDR must be a Yggdrasil IPv6 address".into());
            }
            Ok(Some(address))
        }
        Err(std::env::VarError::NotPresent) => Ok(None),
        Err(error) => Err(error.into()),
    }
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let data = std::env::var("SC_DATA").unwrap_or_else(|_| ".".into());
    let dir = PathBuf::from(&data);
    std::fs::create_dir_all(&dir)?;
    let port = read_env_port("SC_PORT", 8090)?;
    // Адрес привязки: 127.0.0.1 по умолчанию; 0.0.0.0 — чтобы подключаться из локальной сети.
    let host = std::env::var("SC_HOST").unwrap_or_else(|_| "127.0.0.1".into());
    let public_port = read_env_port("SC_PUBLIC_PORT", 7700)?;
    let socks = configured_socks()?;
    let ygg_node = start_ygg_node(&dir, port, public_port, socks)?;
    let configured_ygg = configured_ygg_addr()?;
    let ygg_addr = match (&ygg_node, configured_ygg) {
        (Some(node), Some(configured)) if node.address != configured => {
            return Err(format!(
                "SC_YGG_ADDR ({configured}) does not match the bundled tcp_node address ({})",
                node.address
            )
            .into());
        }
        (Some(node), _) => Some(node.address),
        (None, configured) => configured,
    };
    let ygg = ygg_addr.map(|addr| addr.octets());
    let socks = ygg_node.as_ref().and_then(|node| node.socks).or(socks);
    if ygg.is_none() {
        log_line("Ygg: disabled; set SC_YGG_ADDR and use SC_YGG_NODE=off for an external node");
    }

    if std::env::var_os("SC_PRIMARY_URL").is_some() {
        return Err("SC_PRIMARY_URL is no longer supported; configure a quorum cluster".into());
    }
    let node_address = ygg_addr
        .map(|address| format!("[{address}]:{public_port}"))
        .ok_or("Yggdrasil address is required for server quorum transport")?;
    let bootstrap = read_env_bool("SC_QUORUM_BOOTSTRAP", false)?;
    let key_path = dir.join("scserver.key");
    if !key_path.exists() && !bootstrap {
        return Err(
            "scserver.key is missing; copy the cluster key before starting a non-bootstrap node"
                .into(),
        );
    }
    let seed = load_or_make_key(&key_path)?;
    let node_seed = load_or_make_key(&dir.join("scserver-node.key"))?;
    let trusted_node_keys =
        raft::parse_trusted_node_keys(&std::env::var("SC_RAFT_TRUSTED_KEYS").unwrap_or_default())?;
    let has_trusted_node_keys = !trusted_node_keys.is_empty();
    let migration_marker = dir.join("scserver-raft-migration-v1");
    let migration_pending = !migration_marker.exists();
    let legacy_rows = if migration_pending {
        match raft::read_legacy_committed_rows(&dir)?.filter(|rows| !rows.is_empty()) {
            Some(rows) => rows,
            None => read_ledger(&dir.join("scserver-ledger.bin")).map_err(std::io::Error::other)?,
        }
    } else {
        Vec::new()
    };
    let notary_pub = sccore::crypto::ed_pub(&seed);
    let admin_hex = match std::env::var("SC_ADMIN") {
        Ok(value) if value.len() == 64 && value.bytes().all(|byte| byte.is_ascii_hexdigit()) => {
            value
        }
        Ok(_) => return Err("SC_ADMIN must be a 64-character hex public key".into()),
        Err(std::env::VarError::NotPresent) => to_hex(&notary_pub),
        Err(error) => return Err(error.into()),
    };
    let mut cluster_urls: Vec<String> = std::env::var("SC_CLUSTER_SERVERS")
        .unwrap_or_default()
        .split(',')
        .map(str::trim)
        .filter(|url| !url.is_empty())
        .take(32)
        .map(|url| url.trim_end_matches('/').to_string())
        .collect();
    let node_id = match std::env::var("SC_NODE_ID") {
        Ok(value) => value.parse::<u64>()?,
        Err(std::env::VarError::NotPresent) => raft::node_id(&node_address),
        Err(error) => return Err(error.into()),
    };
    let raft = Arc::new(raft::ServerRaft::open(
        &dir,
        node_id,
        node_address.clone(),
        socks,
        node_seed,
        trusted_node_keys,
        bootstrap,
    )?);
    if !bootstrap && raft.members().is_empty() && !has_trusted_node_keys {
        return Err(
            "joining node requires SC_RAFT_TRUSTED_KEYS for at least one current cluster member"
                .into(),
        );
    }
    let ledger_path = dir.join("scserver-ledger.bin");
    let mut rows = raft.committed_rows()?;
    if migration_pending {
        let common_rows = rows.len().min(legacy_rows.len());
        if rows[..common_rows] != legacy_rows[..common_rows] {
            return Err("committed Raft ledger conflicts with the preserved legacy ledger".into());
        }
        if rows.len() < legacy_rows.len() {
            if !bootstrap {
                return Err(
                    "legacy ledger data is not part of this quorum; preserve it and use an empty data directory for a joining node"
                        .into(),
                );
            }
            let mut validator = Engine::new(seed, admin_hex.clone());
            for raw in &legacy_rows {
                validator
                    .append_replica_entry(raw)
                    .map_err(|error| format!("legacy ledger validation failed: {}", error.msg))?;
            }
            let deadline = std::time::Instant::now() + std::time::Duration::from_secs(15);
            while raft.leader_id() != Some(node_id) {
                if std::time::Instant::now() >= deadline {
                    return Err("timed out waiting for the initial quorum leader".into());
                }
                std::thread::sleep(std::time::Duration::from_millis(100));
            }
            for raw in &legacy_rows[rows.len()..] {
                raft.commit_row(seq_of(raw), raw)
                    .map_err(|error| format!("failed to import legacy ledger: {error}"))?;
                rows.push(raw.clone());
            }
        }
    }
    rewrite_ledger(&ledger_path, &rows)?;
    if migration_pending {
        p2p::atomic_write(&migration_marker, b"done")?;
    }
    let mut eng = Engine::new(seed, admin_hex.clone());
    eng.load(&rows);
    cluster_urls.push(format!("http://{node_address}"));
    cluster_urls.sort();
    cluster_urls.dedup();
    eng.set_server_urls(cluster_urls.clone());
    let notary_hex = eng.notary_hex.clone();
    let last = eng.last_seq();
    let max_blocks = std::env::var("SC_MAX_BLOCKS")
        .unwrap_or_else(|_| "10000".into())
        .parse()?;
    let p2p = P2pDb::open(&dir, ygg, public_port, max_blocks)?;
    let node_rpc_key = raft.node_public_key_hex();

    let store = Mutex::new(Store {
        eng,
        seed,
        admin_key_hex: admin_hex.clone(),
        bootstrap_urls: cluster_urls,
        rows,
        ledger_path,
        p2p,
        raft,
        socks,
    });
    let store: &'static Mutex<Store> = Box::leak(Box::new(store));

    log_line(format!(
        "scserver: quorum node {}  RPC key {}  notary {}  admin {}  seq {}  on {}:{}  ygg {:?}:{}",
        node_id, node_rpc_key, notary_hex, admin_hex, last, host, port, ygg_addr, public_port
    ));

    let listener = TcpListener::bind((host.as_str(), port))?;
    listener.set_nonblocking(true)?;
    let active_http_connections = Arc::new(AtomicUsize::new(0));
    start_crawler(
        store,
        socks,
        ygg_node
            .as_ref()
            .map(|node| Arc::clone(&node.connected_peers)),
        ygg_node
            .as_ref()
            .map(|node| Arc::clone(&node.best_peer_rtt_ms)),
    );
    let (stop_tx, stop_rx) = mpsc::channel();
    start_console(
        store,
        ygg_addr,
        public_port,
        ygg_node
            .as_ref()
            .map(|node| Arc::clone(&node.connected_peers)),
        stop_tx,
    );
    log_line("console: type help for commands");
    loop {
        if stop_rx.try_recv().is_ok() {
            log_line("server stopping from console");
            break;
        }
        match listener.accept() {
            Ok((stream, _)) => {
                if active_http_connections
                    .try_update(Ordering::AcqRel, Ordering::Relaxed, |active| {
                        (active < MAX_HTTP_CONNECTIONS).then_some(active + 1)
                    })
                    .is_ok()
                {
                    let active = Arc::clone(&active_http_connections);
                    std::thread::spawn(move || {
                        let _permit = ConnectionPermit(active);
                        if let Err(error) = serve(stream, store) {
                            log_line(format!("HTTP connection error: {error}"));
                        }
                    });
                } else {
                    let mut stream = stream;
                    stream.set_write_timeout(Some(std::time::Duration::from_secs(2)))?;
                    if let Err(error) =
                        write_response(&mut stream, resp(503, b"server busy".to_vec()))
                    {
                        log_line(format!("HTTP overload response failed: {error}"));
                    }
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => {}
            Err(error) => return Err(error.into()),
        }
    }
    drop(ygg_node);
    Ok(())
}

fn load_or_make_key(path: &Path) -> Result<[u8; 32], Box<dyn std::error::Error>> {
    match std::fs::read(path) {
        Ok(bytes) if bytes.len() == 32 => {
            return Ok(bytes.try_into().expect("checked key length"));
        }
        Ok(_) => return Err(format!("invalid key length in {}", path.display()).into()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error.into()),
    }
    let mut seed = [0u8; 32];
    getrandom::getrandom(&mut seed).map_err(|error| std::io::Error::other(error.to_string()))?;
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(path)?;
    file.write_all(&seed)?;
    file.sync_all()?;
    Ok(seed)
}

/// Журнал в файле: подряд uv(len) ‖ raw для каждой записи.
fn read_ledger(path: &PathBuf) -> Result<Vec<Vec<u8>>, String> {
    let data = match std::fs::read(path) {
        Ok(data) => data,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(error) => return Err(error.to_string()),
    };
    let mut r = Reader::new(&data);
    let mut out = Vec::new();
    while r.has_more() {
        out.push(r.bytes(256 * 1024).map_err(|error| error.0)?);
    }
    Ok(out)
}

fn append_ledger(path: &Path, raw: &[u8]) -> std::io::Result<()> {
    let mut f = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(path)?;
    let mut w = Writer::new();
    w.bytes(raw);
    f.write_all(&w.into_vec())?;
    f.sync_data()
}

fn rewrite_ledger(path: &Path, rows: &[Vec<u8>]) -> std::io::Result<()> {
    let mut writer = Writer::new();
    for row in rows {
        writer.bytes(row);
    }
    p2p::atomic_write(path, &writer.into_vec())
}

struct Resp {
    code: u16,
    body: Vec<u8>,
}

const MAX_HTTP_CONNECTIONS: usize = 64;
const MAX_HTTP_LINE_BYTES: usize = 8 * 1024;
const MAX_HTTP_HEADER_BYTES: usize = 8 * 1024;
const MAX_HTTP_BODY_BYTES: usize = 4 * 1024 * 1024;

struct ConnectionPermit(Arc<AtomicUsize>);

impl Drop for ConnectionPermit {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn resp(code: u16, body: Vec<u8>) -> Resp {
    Resp { code, body }
}

fn write_response(stream: &mut TcpStream, response: Resp) -> std::io::Result<()> {
    let head = format!(
        "HTTP/1.1 {} X\r\nContent-Type: application/octet-stream\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        response.code,
        response.body.len()
    );
    stream.write_all(head.as_bytes())?;
    stream.write_all(&response.body)?;
    stream.flush()
}

fn read_http_line(reader: &mut impl BufRead, limit: usize) -> std::io::Result<Option<Vec<u8>>> {
    let mut line = Vec::new();
    loop {
        let available = reader.fill_buf()?;
        if available.is_empty() {
            return if line.is_empty() {
                Ok(None)
            } else {
                Ok(Some(line))
            };
        }
        let take = available
            .iter()
            .position(|byte| *byte == b'\n')
            .map_or(available.len(), |index| index + 1);
        if line.len().saturating_add(take) > limit {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "HTTP line exceeds limit",
            ));
        }
        let ended = available[take - 1] == b'\n';
        line.extend_from_slice(&available[..take]);
        reader.consume(take);
        if ended {
            return Ok(Some(line));
        }
    }
}

fn serve(mut stream: TcpStream, store: &'static Mutex<Store>) -> std::io::Result<()> {
    stream.set_read_timeout(Some(std::time::Duration::from_secs(15)))?;
    stream.set_write_timeout(Some(std::time::Duration::from_secs(15)))?;
    let remote_addr = stream.peer_addr()?;
    let mut reader = BufReader::new(stream.try_clone()?);

    let line = match read_http_line(&mut reader, MAX_HTTP_LINE_BYTES) {
        Ok(Some(line)) => line,
        Ok(None) => return Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::InvalidData => {
            return write_response(&mut stream, resp(431, b"request line too large".to_vec()))
        }
        Err(error) => return Err(error),
    };
    let request = match std::str::from_utf8(&line) {
        Ok(line) => line,
        Err(_) => return write_response(&mut stream, resp(400, b"invalid request line".to_vec())),
    };
    let mut parts = request.split_whitespace();
    let (Some(method), Some(target), Some(version)) = (parts.next(), parts.next(), parts.next())
    else {
        return write_response(&mut stream, resp(400, b"invalid request line".to_vec()));
    };
    if parts.next().is_some() || !matches!(version, "HTTP/1.0" | "HTTP/1.1") {
        return write_response(&mut stream, resp(400, b"invalid request line".to_vec()));
    }

    let mut content_length = None;
    let mut header_bytes = 0usize;
    loop {
        let header = match read_http_line(&mut reader, MAX_HTTP_HEADER_BYTES - header_bytes) {
            Ok(Some(header)) => header,
            Ok(None) => {
                return write_response(&mut stream, resp(400, b"incomplete headers".to_vec()))
            }
            Err(error) if error.kind() == std::io::ErrorKind::InvalidData => {
                return write_response(&mut stream, resp(431, b"headers too large".to_vec()))
            }
            Err(error) => return Err(error),
        };
        header_bytes += header.len();
        let header = match std::str::from_utf8(&header) {
            Ok(header) => header,
            Err(_) => return write_response(&mut stream, resp(400, b"invalid header".to_vec())),
        };
        let t = header.trim_end();
        if t.is_empty() {
            break;
        }
        let Some((name, value)) = t.split_once(':') else {
            return write_response(&mut stream, resp(400, b"invalid header".to_vec()));
        };
        if name.eq_ignore_ascii_case("transfer-encoding") {
            return write_response(
                &mut stream,
                resp(400, b"transfer encoding unsupported".to_vec()),
            );
        }
        if name.eq_ignore_ascii_case("content-length") {
            let parsed = match value.trim().parse::<usize>() {
                Ok(length) => length,
                Err(_) => {
                    return write_response(
                        &mut stream,
                        resp(400, b"invalid content length".to_vec()),
                    )
                }
            };
            if content_length.is_some_and(|length| length != parsed) {
                return write_response(
                    &mut stream,
                    resp(400, b"conflicting content lengths".to_vec()),
                );
            }
            content_length = Some(parsed);
        }
    }
    let length = content_length.unwrap_or(0);
    if length > MAX_HTTP_BODY_BYTES {
        return write_response(&mut stream, resp(413, b"request body too large".to_vec()));
    }
    let mut body = vec![0u8; length];
    reader.read_exact(&mut body)?;

    let path = target.split('?').next().unwrap_or("");
    let query = target.split('?').nth(1).unwrap_or("");
    let r = route(method, path, query, &body, remote_addr, store);
    write_response(&mut stream, r)
}

fn route(
    method: &str,
    path: &str,
    query: &str,
    body: &[u8],
    remote_addr: SocketAddr,
    store: &Mutex<Store>,
) -> Resp {
    if method == "POST" && path.starts_with("/raft/v1/") {
        return store
            .lock()
            .unwrap()
            .raft
            .rpc(path.trim_start_matches("/raft/v1/"), body)
            .map(|(code, body)| resp(code, body))
            .unwrap_or_else(|| resp(404, b"unknown Raft endpoint".to_vec()));
    }
    if method == "GET" && (path == "/n/v1/info" || path == "/n/v1/ledger") {
        if let Err(error) = refresh_raft_state(store) {
            return resp(
                503,
                format!("quorum state unavailable: {error}").into_bytes(),
            );
        }
    }
    if path == "/p2p/v1/block" && method == "PUT" {
        return match store.lock().unwrap().p2p.store_block(body) {
            Ok(_) => resp(204, Vec::new()),
            Err(e) => resp(400, e.into_bytes()),
        };
    }
    if path == "/p2p/v1/share" && method == "PUT" {
        return match store.lock().unwrap().p2p.store_share(body) {
            Ok(()) => resp(204, Vec::new()),
            Err(error) if error == "share capacity reached" => resp(507, error.into_bytes()),
            Err(error) => resp(400, error.into_bytes()),
        };
    }
    if path == "/p2p/v1/release" && method == "POST" {
        return release_share(body, store);
    }
    if path.starts_with("/p2p/v1/block/") && method == "GET" {
        let cid = path.trim_start_matches("/p2p/v1/block/");
        let bytes = sccore::binfmt::from_hex(cid);
        if bytes.len() != 32 || to_hex(&bytes) != cid {
            return resp(400, b"bad cid".to_vec());
        }
        let cid: [u8; 32] = bytes.try_into().expect("checked CID length");
        return store
            .lock()
            .unwrap()
            .p2p
            .get_block(&cid)
            .map(|b| resp(200, b))
            .unwrap_or_else(|| resp(404, Vec::new()));
    }
    match (method, path) {
        ("GET", "/n/v1/info") => resp(200, store.lock().unwrap().eng.info()),
        ("POST", "/n/v1/challenge") => match store.lock().unwrap().eng.challenge() {
            Ok(challenge) => resp(200, challenge),
            Err(error) => resp(
                500,
                format!("secure random generator failed: {error}").into_bytes(),
            ),
        },
        ("POST", "/n/v1/tx") => submit_transaction(body, store),
        ("GET", "/n/v1/ledger") => {
            let from = query
                .split('&')
                .find_map(|kv| kv.strip_prefix("from="))
                .and_then(|v| v.parse::<u64>().ok())
                .unwrap_or(1)
                .max(1);
            let s = store.lock().unwrap();
            let mut w = Writer::new();
            let slice: Vec<&Vec<u8>> = s
                .rows
                .iter()
                .filter(|raw| seq_of(raw) >= from)
                .take(500)
                .collect();
            w.uv(slice.len() as u64);
            for raw in slice {
                w.bytes(raw);
            }
            resp(200, w.into_vec())
        }
        ("GET", "/p2p/v1/node") => store
            .lock()
            .unwrap()
            .p2p
            .node_record()
            .map(|r| resp(200, r))
            .unwrap_or_else(|| resp(503, b"SC_YGG_ADDR or SC_PUBLIC_PORT is invalid".to_vec())),
        ("GET", "/p2p/v1/peers") => resp(200, store.lock().unwrap().p2p.peers_payload()),
        ("POST", "/p2p/v1/announce") => {
            let source_ygg = match remote_addr.ip() {
                std::net::IpAddr::V6(address) if p2p::is_ygg(address.octets()) => address.octets(),
                _ => return resp(400, b"announce requires a Yggdrasil connection".to_vec()),
            };
            match store
                .lock()
                .unwrap()
                .p2p
                .store_announced_peer(body, &source_ygg)
            {
                Ok(()) => resp(204, Vec::new()),
                Err(e) => resp(400, e.into_bytes()),
            }
        }
        ("GET", "/p2p/v1/index") => {
            let since = query_param(query, "since").unwrap_or(0);
            let offset = query_param(query, "offset").unwrap_or(0) as usize;
            resp(200, store.lock().unwrap().p2p.index_payload(since, offset))
        }
        _ => resp(404, b"not found".to_vec()),
    }
}

fn release_share(body: &[u8], store: &Mutex<Store>) -> Resp {
    let mut request = Reader::new(body);
    let receipt = match request.bytes(8192) {
        Ok(receipt) => receipt,
        Err(error) => return resp(400, error.0.into_bytes()),
    };
    let index = match request.u8() {
        Ok(index) => index,
        Err(error) => return resp(400, error.0.into_bytes()),
    };
    let timestamp = match request.u64() {
        Ok(timestamp) => timestamp,
        Err(error) => return resp(400, error.0.into_bytes()),
    };
    let signature = match request.fixed(64) {
        Ok(signature) => signature,
        Err(error) => return resp(400, error.0.into_bytes()),
    };
    if let Err(error) = request.done() {
        return resp(400, error.0.into_bytes());
    }

    let entry = match sccore::wire::parse_entry(&receipt) {
        Ok(entry) => entry,
        Err(error) => return resp(400, error.0.into_bytes()),
    };
    let now = now_ms();
    if now.abs_diff(timestamp) > 10 * 60_000 {
        return resp(403, b"stale request".to_vec());
    }

    let s = store.lock().unwrap();
    let notary_pub = sccore::crypto::ed_pub(&s.seed);
    if !entry.notary_valid(&notary_pub) {
        return resp(403, b"receipt is not signed by this notary".to_vec());
    }
    if !matches!(
        entry.ty,
        sccore::wire::tx::TICKET | sccore::wire::tx::PURCHASE | sccore::wire::tx::NEARBY
    ) {
        return resp(403, b"receipt does not grant key access".to_vec());
    }
    if matches!(
        entry.ty,
        sccore::wire::tx::TICKET | sccore::wire::tx::NEARBY
    ) && now.saturating_sub(entry.ts) > 90 * 60_000
    {
        return resp(403, b"ticket expired".to_vec());
    }

    let mut access = Reader::new(&entry.body);
    let record_id: [u8; 16] = match access.fixed(16) {
        Ok(bytes) => bytes.try_into().unwrap(),
        Err(error) => return resp(400, error.0.into_bytes()),
    };
    let buyer_box: [u8; 32] = match access.fixed(32) {
        Ok(bytes) => bytes.try_into().unwrap(),
        Err(error) => return resp(400, error.0.into_bytes()),
    };
    let owner: [u8; 32] = match access.fixed(32) {
        Ok(bytes) => bytes.try_into().unwrap(),
        Err(error) => return resp(400, error.0.into_bytes()),
    };
    if let Err(error) = access.bytes(64).and_then(|_| access.done()) {
        return resp(400, error.0.into_bytes());
    }

    let mut message = Writer::new();
    message
        .fixed(b"SCREL1")
        .bytes(&receipt)
        .u8(index)
        .u64(timestamp);
    if !sccore::crypto::ed_verify(&entry.actor, &message.into_vec(), &signature) {
        return resp(403, b"bad signature".to_vec());
    }

    let index = match u8::try_from(index) {
        Ok(index) => index,
        Err(_) => return resp(400, b"bad share index".to_vec()),
    };
    match s.p2p.release_share(&record_id, &owner, index, &buyer_box) {
        Ok(Some(wrapped)) => resp(200, wrapped),
        Ok(None) => resp(404, Vec::new()),
        Err(error) => resp(500, error.into_bytes()),
    }
}

fn submit_transaction(body: &[u8], store: &Mutex<Store>) -> Resp {
    let (leader_id, local_id, leader_address, socks) = {
        let s = store.lock().unwrap();
        let leader = s.raft.leader_id();
        let address = leader.and_then(|id| {
            s.raft
                .members()
                .get(&id)
                .map(|node| raft::public_address(&node.addr))
        });
        (leader, s.raft.id, address, s.socks)
    };
    if leader_id != Some(local_id) {
        let Some(address) = leader_address else {
            return resp(503, b"quorum leader is unavailable".to_vec());
        };
        let leader_url = format!("http://{address}");
        return match p2p::http_request(&leader_url, "POST", "/n/v1/tx", body, socks) {
            Ok(response) => resp(response.status, response.body),
            Err(error) => resp(
                503,
                format!("quorum leader unavailable: {error}").into_bytes(),
            ),
        };
    }

    let mut s = store.lock().unwrap();
    if let Err(error) = refresh_raft_state_locked(&mut s) {
        return resp(
            503,
            format!("quorum state unavailable: {error}").into_bytes(),
        );
    }
    match s.eng.submit(body) {
        Ok(raw) => {
            let sequence = seq_of(&raw);
            match s.raft.commit_row(sequence, &raw) {
                Ok(()) => {
                    if let Err(error) = append_ledger(&s.ledger_path, &raw) {
                        log_line(format!("committed ledger cache append failed: {error}"));
                    }
                    s.rows.push(raw.clone());
                    resp(200, raw)
                }
                Err(error) => {
                    if let Err(reset_error) = reset_engine(&mut s) {
                        log_line(format!(
                            "ledger rollback after quorum failure failed: {reset_error}"
                        ));
                    }
                    resp(503, format!("quorum commit failed: {error}").into_bytes())
                }
            }
        }
        Err(rej) => resp(rej.code, rej.msg.into_bytes()),
    }
}

fn reset_engine(store: &mut Store) -> Result<(), String> {
    store.eng = Engine::new(store.seed, store.admin_key_hex.clone());
    store.eng.load(&store.rows);
    store.eng.set_server_urls(server_urls(store));
    Ok(())
}

fn server_urls(store: &Store) -> Vec<String> {
    let mut urls = store.bootstrap_urls.clone();
    urls.extend(
        store
            .raft
            .members()
            .into_values()
            .map(|node| format!("http://{}", raft::public_address(&node.addr))),
    );
    urls.extend(store.p2p.notary_urls());
    urls.sort();
    urls.dedup();
    urls.truncate(32);
    urls
}

fn refresh_raft_state(store: &Mutex<Store>) -> Result<(), String> {
    let mut store = store.lock().unwrap();
    refresh_raft_state_locked(&mut store)
}

fn refresh_raft_state_locked(store: &mut Store) -> Result<(), String> {
    let local_count = u64::try_from(store.rows.len())
        .map_err(|error| format!("invalid local ledger length: {error}"))?;
    let committed_count = store.raft.committed_row_count()?;
    if committed_count < local_count {
        let committed = store.raft.committed_rows()?;
        store.rows = committed;
        reset_engine(&mut *store)?;
        rewrite_ledger(&store.ledger_path, &store.rows).map_err(|error| error.to_string())?;
    } else {
        let start = local_count
            .checked_add(1)
            .ok_or_else(|| "ledger sequence overflow".to_string())?;
        let committed = store.raft.committed_rows_from(start)?;
        let appended_count = u64::try_from(committed.len())
            .map_err(|error| format!("invalid committed ledger length: {error}"))?;
        let expected_count = local_count
            .checked_add(appended_count)
            .ok_or_else(|| "ledger sequence overflow".to_string())?;
        if committed_count != expected_count {
            return Err(format!(
                "Raft ledger row count mismatch: expected {expected_count}, found {committed_count}"
            ));
        }
        for raw in &committed {
            store
                .eng
                .append_replica_entry(raw)
                .map_err(|error| error.msg)?;
            store.rows.push(raw.clone());
            append_ledger(&store.ledger_path, raw).map_err(|error| error.to_string())?;
        }
    }
    let urls = server_urls(&store);
    store.eng.set_server_urls(urls);
    Ok(())
}

fn query_param(query: &str, name: &str) -> Option<u64> {
    query
        .split('&')
        .find_map(|pair| pair.strip_prefix(&format!("{name}=")))
        .and_then(|value| value.parse::<u64>().ok())
}

fn raft_address(value: &str) -> Result<String, String> {
    let value = value
        .strip_prefix("http://")
        .ok_or_else(|| "expected an http:// Yggdrasil URL".to_string())?
        .trim_end_matches('/');
    let address = value
        .parse::<SocketAddr>()
        .map_err(|error| format!("invalid socket address: {error}"))?;
    if !address.is_ipv6() {
        return Err("Raft peers must use Yggdrasil IPv6 addresses".into());
    }
    Ok(address.to_string())
}

fn raft_public_key(value: &str) -> Result<[u8; 32], String> {
    if value.len() != 64 || !value.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return Err("public key must be 64 hex characters".into());
    }
    let key: [u8; 32] = sccore::binfmt::from_hex(value)
        .try_into()
        .map_err(|_| "public key must be 64 hex characters")?;
    if !sccore::crypto::ed_pub_valid(&key) {
        return Err("invalid Ed25519 public key".into());
    }
    Ok(key)
}

/// Номер записи журнала из raw (SCL1 или SCL2).
fn seq_of(raw: &[u8]) -> u64 {
    sccore::wire::parse_entry(raw).map(|e| e.seq).unwrap_or(0)
}

fn start_console(
    store: &'static Mutex<Store>,
    ygg_addr: Option<Ipv6Addr>,
    public_port: u16,
    ygg_peers: Option<Arc<AtomicUsize>>,
    stop: mpsc::Sender<()>,
) {
    std::thread::spawn(move || {
        for line in std::io::stdin().lock().lines() {
            let Ok(line) = line else { break };
            let mut parts = line.split_whitespace();
            match parts.next().unwrap_or("").to_ascii_lowercase().as_str() {
                "" => {}
                "help" => println!(
                    "commands: help, status, peers, logs [1..500], raft-add <http://[ygg-ip]:port> <rpc-public-key-hex>, raft-promote <node-id...>, quit"
                ),
                "status" => {
                    let state = store.lock().unwrap();
                    let members = state.raft.members();
                    println!(
                        "node={} leader={:?} voters={:?} members={:?} address={} notary={} seq={} admins={} stayconnect_peers={} ygg_peers={} ygg={}",
                        state.raft.id,
                        state.raft.leader_id(),
                        state.raft.voter_ids(),
                        members.iter().map(|(id, node)| (id, &node.addr)).collect::<Vec<_>>(),
                        state.raft.address,
                        state.eng.notary_hex,
                        state.eng.last_seq(),
                        state.eng.admins_sorted().len(),
                        state.p2p.peer_urls().len(),
                        ygg_peers
                            .as_ref()
                            .map(|peers| peers.load(Ordering::Relaxed).to_string())
                            .unwrap_or_else(|| "external/unknown".into()),
                        ygg_addr
                            .map(|address| format!("http://[{address}]:{public_port}"))
                            .unwrap_or_else(|| "disabled".into()),
                    );
                }
                "raft-add" => {
                    let Some(url) = parts.next() else {
                        println!("usage: raft-add <http://[ygg-ip]:port> <rpc-public-key-hex>");
                        continue;
                    };
                    let Some(key_hex) = parts.next() else {
                        println!("usage: raft-add <http://[ygg-ip]:port> <rpc-public-key-hex>");
                        continue;
                    };
                    if parts.next().is_some() {
                        println!("usage: raft-add <http://[ygg-ip]:port> <rpc-public-key-hex>");
                        continue;
                    }
                    match (raft_address(url), raft_public_key(key_hex)) {
                        (Ok(address), Ok(public_key)) => {
                            let id = raft::node_id(&address);
                            let result = store
                                .lock()
                                .unwrap()
                                .raft
                                .add_learner(id, address, public_key);
                            match result {
                                Ok(()) => println!("learner {id} added; promote only after it catches up"),
                                Err(error) => println!("unable to add learner: {error}"),
                            }
                        }
                        (Err(error), _) => println!("invalid learner address: {error}"),
                        (_, Err(error)) => println!("invalid learner public key: {error}"),
                    }
                }
                "raft-promote" => {
                    let ids = parts
                        .map(str::parse::<u64>)
                        .collect::<Result<Vec<_>, _>>();
                    match ids {
                        Ok(ids) if !ids.is_empty() => {
                            match store.lock().unwrap().raft.change_membership(ids) {
                                Ok(()) => println!("membership change committed by quorum"),
                                Err(error) => println!("unable to change membership: {error}"),
                            }
                        }
                        _ => println!("usage: raft-promote <all-voter-node-ids...>"),
                    }
                }
                "peers" => {
                    let peers = store.lock().unwrap().p2p.peer_urls();
                    println!("Known peers: {}", peers.len());
                    for peer in peers.iter().take(100) {
                        println!("  {peer}");
                    }
                    if peers.len() > 100 {
                        println!("  ... {} more", peers.len() - 100);
                    }
                }
                "logs" => {
                    let limit = match parts.next() {
                        None => 50,
                        Some(value) => match value.parse::<usize>() {
                            Ok(limit) if (1..=500).contains(&limit) => limit,
                            _ => {
                                println!("usage: logs [1..500]");
                                continue;
                            }
                        },
                    };
                    for line in recent_logs(limit) {
                        println!("{line}");
                    }
                }
                "quit" | "exit" => {
                    let _ = stop.send(());
                    break;
                }
                command => println!("unknown command: {command}; type help"),
            }
        }
    });
}

fn start_crawler(
    store: &'static Mutex<Store>,
    socks: Option<SocketAddr>,
    ygg_peers: Option<Arc<AtomicUsize>>,
    ygg_best_rtt_ms: Option<Arc<AtomicUsize>>,
) {
    let interval = std::env::var("SC_SYNC_INTERVAL_SECS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .unwrap_or(300)
        .clamp(30, 86_400);
    let bootstrap: Vec<String> = std::env::var("SC_BOOTSTRAP")
        .unwrap_or_default()
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .collect();
    if bootstrap.is_empty() {
        log_line(
            "P2P: SC_BOOTSTRAP is empty; initial stayConnect peer discovery needs a bootstrap URL",
        );
    }
    std::thread::spawn(move || loop {
        sync_once(
            store,
            socks,
            &bootstrap,
            ygg_peers.as_deref(),
            ygg_best_rtt_ms.as_deref(),
        );
        std::thread::sleep(std::time::Duration::from_secs(interval));
    });
}

fn sync_once(
    store: &'static Mutex<Store>,
    socks: Option<std::net::SocketAddr>,
    bootstrap: &[String],
    ygg_peers: Option<&AtomicUsize>,
    ygg_best_rtt_ms: Option<&AtomicUsize>,
) {
    if let Err(error) = store.lock().unwrap().p2p.refresh_peers() {
        log_line(format!("P2P peer database reload failed: {error}"));
    }
    let (mut peers, self_record) = {
        let s = store.lock().unwrap();
        (s.p2p.peer_urls(), s.p2p.node_record())
    };
    peers.extend(bootstrap.iter().cloned());
    peers.sort();
    peers.dedup();
    let mut offset = 0;
    while offset < peers.len() {
        let ygg_count = ygg_peers.map_or(0, |count| count.load(Ordering::Relaxed));
        let ygg_rtt = ygg_best_rtt_ms
            .map(|value| value.load(Ordering::Relaxed))
            .filter(|value| *value > 0);
        let end = (offset + sync_concurrency(ygg_count, ygg_rtt)).min(peers.len());
        let batch = &peers[offset..end];
        std::thread::scope(|scope| {
            for base in batch {
                let base = base.clone();
                let self_record = self_record.as_deref();
                scope.spawn(move || {
                    if let Err(e) = sync_peer(store, &base, self_record, socks) {
                        log_line(format!("P2P sync {base}: {e}"));
                    }
                });
            }
        });
        offset = end;
    }
}

fn sync_concurrency(peers_up: usize, best_peer_rtt_ms: Option<usize>) -> usize {
    match (peers_up, best_peer_rtt_ms) {
        (0..=1, _) => 1,
        (_, Some(rtt)) if rtt > 250 => 1,
        (2, _) | (_, None) => 2,
        (_, Some(rtt)) if rtt > 150 => 2,
        _ => 4,
    }
}

fn sync_peer(
    store: &'static Mutex<Store>,
    base: &str,
    self_record: Option<&[u8]>,
    socks: Option<std::net::SocketAddr>,
) -> Result<(), String> {
    if let Some(record) = self_record {
        p2p_request(base, "POST", "/p2p/v1/announce", record, socks)
            .map_err(|error| format!("announce: {error}"))?;
    }

    let peers = p2p_request(base, "GET", "/p2p/v1/peers", &[], socks)
        .map_err(|error| format!("peers: {error}"))?;
    let mut r = Reader::new(&peers);
    let n = r.uv().map_err(|e| e.0)?;
    if n > 1000 {
        return Err("peer list too large".into());
    }
    for _ in 0..n {
        let peer = r.bytes(512).map_err(|e| e.0)?;
        let result = store.lock().unwrap().p2p.store_peer(&peer);
        if let Err(e) = result {
            eprintln!("ignored invalid peer record from {base}: {e}");
        }
    }
    r.done().map_err(|e| e.0)?;

    sync_pull(store, base, socks).map_err(|error| format!("pull: {error}"))?;
    sync_push(store, base, socks).map_err(|error| format!("push: {error}"))?;
    Ok(())
}

fn sync_pull(
    store: &'static Mutex<Store>,
    base: &str,
    socks: Option<std::net::SocketAddr>,
) -> Result<(), String> {
    const MAX_DOWNLOADS_PER_PEER: usize = 500;
    let mut downloaded = 0;
    let mut previous_page: Option<(usize, [u8; 16], [u8; 16])> = None;
    loop {
        let cursor = store.lock().unwrap().p2p.cursor(base, false);
        let path = format!(
            "/p2p/v1/index?since={}&offset={}",
            cursor.since, cursor.offset
        );
        let raw = p2p_request(base, "GET", &path, &[], socks).map_err(|error| {
            format!(
                "index since={} offset={}: {error}",
                cursor.since, cursor.offset
            )
        })?;
        let mut r = Reader::new(&raw);
        let n = r.uv().map_err(|e| e.0)? as usize;
        if n > MAX_PAGE {
            return Err("index page too large".into());
        }
        let mut items = Vec::with_capacity(n);
        for _ in 0..n {
            let id: [u8; 16] = r.fixed(16).map_err(|e| e.0)?.try_into().unwrap();
            let cid: [u8; 32] = r.fixed(32).map_err(|e| e.0)?.try_into().unwrap();
            let version = r.u64().map_err(|e| e.0)?;
            items.push((id, cid, version));
        }
        r.done().map_err(|e| e.0)?;

        if n > 0 {
            let signature = (n, items[0].0, items[n - 1].0);
            if cursor.offset > 0 && previous_page.as_ref() == Some(&signature) {
                let mut s = store.lock().unwrap();
                s.p2p
                    .set_cursor(
                        base,
                        false,
                        SyncCursor {
                            since: now_ms().saturating_sub(1000),
                            offset: 0,
                        },
                    )
                    .map_err(|e| e.to_string())?;
                break;
            }
            previous_page = Some(signature);
        }

        let mut processed = 0usize;
        for (id, cid, version) in &items {
            if store.lock().unwrap().p2p.has_version(id, *version) {
                processed += 1;
                continue;
            }
            if downloaded >= MAX_DOWNLOADS_PER_PEER {
                store
                    .lock()
                    .unwrap()
                    .p2p
                    .set_cursor(
                        base,
                        false,
                        SyncCursor {
                            since: cursor.since,
                            offset: cursor.offset + processed,
                        },
                    )
                    .map_err(|e| e.to_string())?;
                return Ok(());
            }
            let block_path = format!("/p2p/v1/block/{}", to_hex(cid));
            let block = p2p_request(base, "GET", &block_path, &[], socks)
                .map_err(|error| format!("download block {}: {error}", to_hex(cid)))?;
            let result = store.lock().unwrap().p2p.store_block(&block);
            if let Err(e) = result {
                store
                    .lock()
                    .unwrap()
                    .p2p
                    .set_cursor(
                        base,
                        false,
                        SyncCursor {
                            since: cursor.since,
                            offset: cursor.offset + processed,
                        },
                    )
                    .map_err(|save| save.to_string())?;
                return Err(format!("invalid block {}: {e}", to_hex(cid)));
            }
            processed += 1;
            downloaded += 1;
        }
        let next_offset = cursor.offset + n;
        if n == MAX_PAGE {
            store
                .lock()
                .unwrap()
                .p2p
                .set_cursor(
                    base,
                    false,
                    SyncCursor {
                        since: cursor.since,
                        offset: next_offset,
                    },
                )
                .map_err(|e| e.to_string())?;
            if downloaded >= MAX_DOWNLOADS_PER_PEER {
                return Ok(());
            }
        } else {
            store
                .lock()
                .unwrap()
                .p2p
                .set_cursor(
                    base,
                    false,
                    SyncCursor {
                        since: now_ms().saturating_sub(1000),
                        offset: 0,
                    },
                )
                .map_err(|e| e.to_string())?;
            break;
        }
    }
    Ok(())
}

fn sync_push(
    store: &'static Mutex<Store>,
    base: &str,
    socks: Option<std::net::SocketAddr>,
) -> Result<(), String> {
    const PAGE: usize = 500;
    let cursor = store.lock().unwrap().p2p.cursor(base, true);
    let refs = store
        .lock()
        .unwrap()
        .p2p
        .index_page(cursor.since, cursor.offset, PAGE);
    let mut sent = 0usize;
    for item in &refs {
        let Some(block) = store.lock().unwrap().p2p.get_block(&item.cid) else {
            return Err(format!("local block {} is missing", to_hex(&item.cid)));
        };
        if let Err(e) = p2p_request(base, "PUT", "/p2p/v1/block", &block, socks) {
            store
                .lock()
                .unwrap()
                .p2p
                .set_cursor(
                    base,
                    true,
                    SyncCursor {
                        since: cursor.since,
                        offset: cursor.offset + sent,
                    },
                )
                .map_err(|save| save.to_string())?;
            return Err(format!("upload block {}: {e}", to_hex(&item.cid)));
        }
        sent += 1;
    }
    let next = if refs.len() == PAGE {
        SyncCursor {
            since: cursor.since,
            offset: cursor.offset + refs.len(),
        }
    } else {
        SyncCursor {
            since: now_ms().saturating_sub(1000),
            offset: 0,
        }
    };
    store
        .lock()
        .unwrap()
        .p2p
        .set_cursor(base, true, next)
        .map_err(|e| e.to_string())
}

fn p2p_request(
    base: &str,
    method: &str,
    path: &str,
    body: &[u8],
    socks: Option<std::net::SocketAddr>,
) -> Result<Vec<u8>, String> {
    let response = p2p::http_request(base, method, path, body, socks)?;
    let success = if method == "GET" {
        response.status == 200
    } else {
        response.status < 300
    };
    if !success {
        return Err(format!("HTTP {}", response.status));
    }
    Ok(response.body)
}

#[cfg(test)]
mod tests {
    use super::{
        now_ms, parse_ygg_peer_uris, read_http_line, read_ledger, rewrite_ledger, sync_concurrency,
        write_ygg_peer_file,
    };
    use std::io::{Cursor, ErrorKind};
    use std::path::PathBuf;

    fn temp_path() -> PathBuf {
        std::env::temp_dir().join(format!(
            "stayconnect-scserver-test-{}-{}",
            std::process::id(),
            now_ms()
        ))
    }

    #[test]
    fn ygg_health_limits_sync_concurrency() {
        assert_eq!(sync_concurrency(0, None), 1);
        assert_eq!(sync_concurrency(4, Some(300)), 1);
        assert_eq!(sync_concurrency(2, Some(50)), 2);
        assert_eq!(sync_concurrency(4, Some(80)), 4);
    }

    #[test]
    fn parses_and_writes_manual_ygg_peers() {
        let peers = parse_ygg_peer_uris(
            " tcp://192.168.1.198:148, tcp://192.168.1.198:148, tcp://[2001:db8::1]:1514 ",
        )
        .unwrap();
        assert_eq!(
            peers,
            vec!["tcp://192.168.1.198:148", "tcp://[2001:db8::1]:1514"]
        );
        assert!(parse_ygg_peer_uris("tcp://192.168.1.198:0").is_err());
        assert!(parse_ygg_peer_uris("http://192.168.1.198:148").is_err());

        let dir = temp_path();
        std::fs::create_dir_all(&dir).unwrap();
        let file = write_ygg_peer_file(&dir, &peers).unwrap().unwrap();
        let contents: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        assert_eq!(
            contents["stayConnect-manual-peers"]["tcp://192.168.1.198:148"]["up"],
            true
        );
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn http_request_lines_are_bounded() {
        let mut reader = Cursor::new(b"GET / HTTP/1.1\r\n".to_vec());
        assert_eq!(
            read_http_line(&mut reader, 32).unwrap().unwrap(),
            b"GET / HTTP/1.1\r\n"
        );

        let mut reader = Cursor::new(b"0123456789\n".to_vec());
        assert_eq!(
            read_http_line(&mut reader, 8).unwrap_err().kind(),
            ErrorKind::InvalidData
        );
    }

    #[test]
    fn ledger_rewrite_replaces_the_file_contents() {
        let path = temp_path();
        std::fs::write(&path, b"old ledger").unwrap();
        let rows = vec![b"first".to_vec(), b"second".to_vec()];

        rewrite_ledger(&path, &rows).unwrap();
        assert_eq!(read_ledger(&path).unwrap(), rows);

        std::fs::remove_file(path).unwrap();
    }
}
