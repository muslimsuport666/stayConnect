//! Нотариус-сервер на общем Rust-ядре (sccore): тот же движок журнала, что и на телефонах.
//! Минимальный HTTP без внешних зависимостей. Журнал хранится в файле (append), при старте читается.
//!
//! Эндпоинты (как у Go-сервера и телефонного StorageServer):
//!   GET  /n/v1/info        — ключ нотариуса и параметры сети
//!   POST /n/v1/challenge   — одноразовый nonce для регистрации
//!   POST /n/v1/tx          — подписать заявку, вернуть запись журнала
//!   GET  /n/v1/ledger?from=N — записи журнала с номера N
//!   /p2p/v1/*              — совместимое с Android файловое P2P-хранилище
//!
//! Переменные окружения: SC_PORT (8090), SC_DATA, SC_ADMIN, SC_YGG_ADDR, SC_PUBLIC_PORT,
//! SC_SOCKS, SC_BOOTSTRAP, SC_SYNC_INTERVAL_SECS.
//! Не входит: кластер/Raft и аппаратная аттестация.

#[path = "scserver/p2p.rs"]
mod p2p;

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::Mutex;

use sccore::binfmt::{to_hex, Reader, Writer};
use sccore::Engine;
use p2p::{now_ms, P2pDb, SyncCursor, MAX_PAGE};

struct Store {
    eng: Engine,
    rows: Vec<Vec<u8>>,
    ledger_path: PathBuf,
    p2p: P2pDb,
}

fn main() {
    let data = std::env::var("SC_DATA").unwrap_or_else(|_| ".".into());
    let dir = PathBuf::from(&data);
    let _ = std::fs::create_dir_all(&dir);
    let port: u16 = std::env::var("SC_PORT").ok().and_then(|p| p.parse().ok()).unwrap_or(8090);
    // Адрес привязки: 127.0.0.1 по умолчанию; 0.0.0.0 — чтобы подключаться из локальной сети.
    let host = std::env::var("SC_HOST").unwrap_or_else(|_| "127.0.0.1".into());
    let public_port = std::env::var("SC_PUBLIC_PORT")
        .ok()
        .and_then(|p| p.parse().ok())
        .unwrap_or(7700);
    let ygg = std::env::var("SC_YGG_ADDR")
        .ok()
        .and_then(|a| a.parse::<std::net::Ipv6Addr>().ok())
        .map(|a| a.octets())
        .filter(|a| a[0] & 0xfe == 0x02);

    // Ключ нотариуса: файл из 32 байт, иначе сгенерировать и сохранить.
    let key_path = dir.join("scserver.key");
    let seed = load_or_make_key(&key_path);
    // Админ сети: из SC_ADMIN (hex) или сам нотариус (владелец).
    let admin_hex = std::env::var("SC_ADMIN").ok().filter(|s| s.len() == 64).unwrap_or_else(|| {
        to_hex(&sccore::crypto::ed_pub(&seed))
    });

    let mut eng = Engine::new(seed, admin_hex.clone());
    let ledger_path = dir.join("scserver-ledger.bin");
    let rows = read_ledger(&ledger_path);
    eng.load(&rows);
    let notary_hex = eng.notary_hex.clone();
    let last = eng.last_seq();
    let max_blocks = std::env::var("SC_MAX_BLOCKS")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(10_000);
    let p2p = P2pDb::open(&dir, ygg, public_port, max_blocks).expect("open P2P store");

    let store = Mutex::new(Store { eng, rows, ledger_path, p2p });
    let store: &'static Mutex<Store> = Box::leak(Box::new(store));

    println!(
        "scserver: notary {}  admin {}  seq {}  on {}:{}  ygg {:?}:{}",
        notary_hex, admin_hex, last, host, port, ygg.map(std::net::Ipv6Addr::from), public_port
    );

    start_crawler(store);

    let listener = TcpListener::bind((host.as_str(), port)).expect("bind");
    for conn in listener.incoming() {
        let Ok(stream) = conn else { continue };
        std::thread::spawn(move || {
            let _ = serve(stream, store);
        });
    }
}

fn load_or_make_key(path: &PathBuf) -> [u8; 32] {
    if let Ok(b) = std::fs::read(path) {
        if b.len() == 32 {
            let mut s = [0u8; 32];
            s.copy_from_slice(&b);
            return s;
        }
    }
    let mut s = [0u8; 32];
    let _ = getrandom::getrandom(&mut s);
    let _ = std::fs::write(path, &s);
    s
}

/// Журнал в файле: подряд uv(len) ‖ raw для каждой записи.
fn read_ledger(path: &PathBuf) -> Vec<Vec<u8>> {
    let Ok(data) = std::fs::read(path) else { return Vec::new() };
    let mut r = Reader::new(&data);
    let mut out = Vec::new();
    while r.has_more() {
        match r.bytes(256 * 1024) {
            Ok(rec) => out.push(rec),
            Err(_) => break,
        }
    }
    out
}

fn append_ledger(path: &PathBuf, raw: &[u8]) {
    if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(path) {
        let mut w = Writer::new();
        w.bytes(raw);
        let _ = f.write_all(&w.into_vec());
    }
}

struct Resp {
    code: u16,
    body: Vec<u8>,
}
fn resp(code: u16, body: Vec<u8>) -> Resp {
    Resp { code, body }
}

fn serve(mut stream: TcpStream, store: &'static Mutex<Store>) -> std::io::Result<()> {
    stream.set_read_timeout(Some(std::time::Duration::from_secs(15)))?;
    let mut reader = BufReader::new(stream.try_clone()?);

    let mut line = String::new();
    if reader.read_line(&mut line)? == 0 {
        return Ok(());
    }
    let mut parts = line.split_whitespace();
    let method = parts.next().unwrap_or("").to_string();
    let target = parts.next().unwrap_or("").to_string();

    let mut length = 0usize;
    loop {
        let mut h = String::new();
        if reader.read_line(&mut h)? == 0 {
            break;
        }
        let t = h.trim_end();
        if t.is_empty() {
            break;
        }
        if let Some(v) = t.to_ascii_lowercase().strip_prefix("content-length:") {
            length = v.trim().parse().unwrap_or(0);
        }
    }
    let mut body = vec![0u8; length.min(4 * 1024 * 1024)];
    reader.read_exact(&mut body)?;

    let path = target.split('?').next().unwrap_or("");
    let query = target.split('?').nth(1).unwrap_or("");
    let r = route(&method, path, query, &body, store);

    let head = format!(
        "HTTP/1.1 {} X\r\nContent-Type: application/octet-stream\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        r.code,
        r.body.len()
    );
    stream.write_all(head.as_bytes())?;
    stream.write_all(&r.body)?;
    stream.flush()
}

fn route(method: &str, path: &str, query: &str, body: &[u8], store: &Mutex<Store>) -> Resp {
    if path == "/p2p/v1/block" && method == "PUT" {
        return match store.lock().unwrap().p2p.store_block(body) {
            Ok(_) => resp(204, Vec::new()),
            Err(e) => resp(400, e.into_bytes()),
        };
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
        ("POST", "/n/v1/challenge") => resp(200, store.lock().unwrap().eng.challenge()),
        ("POST", "/n/v1/tx") => {
            let mut s = store.lock().unwrap();
            match s.eng.submit(body) {
                Ok(raw) => {
                    s.rows.push(raw.clone());
                    append_ledger(&s.ledger_path, &raw);
                    resp(200, raw)
                }
                Err(rej) => resp(rej.code, rej.msg.into_bytes()),
            }
        }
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
        ("POST", "/p2p/v1/announce") => match store.lock().unwrap().p2p.store_peer(body) {
            Ok(()) => resp(204, Vec::new()),
            Err(e) => resp(400, e.into_bytes()),
        },
        ("GET", "/p2p/v1/index") => {
            let since = query_param(query, "since").unwrap_or(0);
            let offset = query_param(query, "offset").unwrap_or(0) as usize;
            resp(200, store.lock().unwrap().p2p.index_payload(since, offset))
        }
        _ => resp(404, b"not found".to_vec()),
    }
}

fn query_param(query: &str, name: &str) -> Option<u64> {
    query
        .split('&')
        .find_map(|pair| pair.strip_prefix(&format!("{name}=")))
        .and_then(|value| value.parse::<u64>().ok())
}

/// Номер записи журнала из raw (SCL1 или SCL2).
fn seq_of(raw: &[u8]) -> u64 {
    sccore::wire::parse_entry(raw).map(|e| e.seq).unwrap_or(0)
}

fn start_crawler(store: &'static Mutex<Store>) {
    let interval = std::env::var("SC_SYNC_INTERVAL_SECS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .unwrap_or(300)
        .clamp(30, 86_400);
    let socks = match std::env::var("SC_SOCKS") {
        Ok(v) if v.eq_ignore_ascii_case("none") || v.is_empty() => None,
        Ok(v) => v.parse().ok(),
        Err(_) => Some("127.0.0.1:17720".parse().expect("valid default SOCKS address")),
    };
    let bootstrap: Vec<String> = std::env::var("SC_BOOTSTRAP")
        .unwrap_or_default()
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .collect();
    std::thread::spawn(move || loop {
        sync_once(store, socks, &bootstrap);
        std::thread::sleep(std::time::Duration::from_secs(interval));
    });
}

fn sync_once(
    store: &'static Mutex<Store>,
    socks: Option<std::net::SocketAddr>,
    bootstrap: &[String],
) {
    let (mut peers, self_record) = {
        let s = store.lock().unwrap();
        (s.p2p.peer_urls(), s.p2p.node_record())
    };
    peers.extend(bootstrap.iter().cloned());
    peers.sort();
    peers.dedup();
    for base in peers {
        if let Err(e) = sync_peer(store, &base, self_record.as_deref(), socks) {
            eprintln!("P2P sync {base}: {e}");
        }
    }
}

fn sync_peer(
    store: &'static Mutex<Store>,
    base: &str,
    self_record: Option<&[u8]>,
    socks: Option<std::net::SocketAddr>,
) -> Result<(), String> {
    if let Some(record) = self_record {
        p2p_request(base, "POST", "/p2p/v1/announce", record, socks)?;
    }

    let peers = p2p_request(base, "GET", "/p2p/v1/peers", &[], socks)?;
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

    sync_pull(store, base, socks)?;
    sync_push(store, base, socks)?;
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
        let raw = p2p_request(base, "GET", &path, &[], socks)?;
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
                        SyncCursor { since: now_ms().saturating_sub(1000), offset: 0 },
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
                        SyncCursor { since: cursor.since, offset: cursor.offset + processed },
                    )
                    .map_err(|e| e.to_string())?;
                return Ok(());
            }
            let block_path = format!("/p2p/v1/block/{}", to_hex(cid));
            let block = p2p_request(base, "GET", &block_path, &[], socks)?;
            let result = store.lock().unwrap().p2p.store_block(&block);
            if let Err(e) = result {
                store
                    .lock()
                    .unwrap()
                    .p2p
                    .set_cursor(
                        base,
                        false,
                        SyncCursor { since: cursor.since, offset: cursor.offset + processed },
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
                    SyncCursor { since: cursor.since, offset: next_offset },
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
                    SyncCursor { since: now_ms().saturating_sub(1000), offset: 0 },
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
                    SyncCursor { since: cursor.since, offset: cursor.offset + sent },
                )
                .map_err(|save| save.to_string())?;
            return Err(e);
        }
        sent += 1;
    }
    let next = if refs.len() == PAGE {
        SyncCursor { since: cursor.since, offset: cursor.offset + refs.len() }
    } else {
        SyncCursor { since: now_ms().saturating_sub(1000), offset: 0 }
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
    let success = if method == "GET" { response.status == 200 } else { response.status < 300 };
    if !success {
        return Err(format!("HTTP {}", response.status));
    }
    Ok(response.body)
}
