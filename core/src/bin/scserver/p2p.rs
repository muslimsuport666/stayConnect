use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::net::{Ipv6Addr, SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use curve25519_dalek::montgomery::MontgomeryPoint;
use sccore::binfmt::{from_hex, to_hex, Reader, Writer};
use sccore::crypto::{ed_pub, ed_sign, ed_verify, sha256};

const MAX_RECORD: usize = 16 * 1024;
const MAX_RECORD_BLOCK: usize = 16 * 1024;
const MAX_BLOCK: usize = 64 * 1024 + 256;
const MAX_PEERS: usize = 100_000;
pub const MAX_PAGE: usize = 20_000;
static TEMP_ID: AtomicU64 = AtomicU64::new(0);

#[derive(Clone)]
pub struct SyncCursor {
    pub since: u64,
    pub offset: usize,
}

#[derive(Clone)]
pub struct ObjectRef {
    pub id: [u8; 16],
    pub cid: [u8; 32],
    pub version: u64,
    pub stored_at: u64,
}

#[derive(Clone)]
struct NodeRecord {
    sign: [u8; 32],
    ygg: [u8; 16],
    port: u16,
    ts: u64,
    raw: Vec<u8>,
}

#[derive(Clone)]
struct ObjectMeta {
    reference: ObjectRef,
    owner: [u8; 32],
}

pub struct P2pDb {
    dir: PathBuf,
    lock_path: PathBuf,
    blocks_dir: PathBuf,
    peers_dir: PathBuf,
    sign_seed: [u8; 32],
    sign_pub: [u8; 32],
    box_pub: [u8; 32],
    ygg: Option<[u8; 16]>,
    public_port: u16,
    objects: HashMap<[u8; 16], ObjectMeta>,
    peers: HashMap<[u8; 32], NodeRecord>,
    pull: HashMap<String, SyncCursor>,
    push: HashMap<String, SyncCursor>,
    max_blocks: usize,
}

impl P2pDb {
    pub fn open(
        data_dir: &Path,
        ygg: Option<[u8; 16]>,
        public_port: u16,
        max_blocks: usize,
    ) -> std::io::Result<Self> {
        let dir = data_dir.join("p2p");
        let blocks_dir = dir.join("blocks");
        let peers_dir = dir.join("peers");
        fs::create_dir_all(&blocks_dir)?;
        fs::create_dir_all(&peers_dir)?;
        let lock_path = dir.join("p2p.lock");
        let startup_lock = OpenOptions::new()
            .create(true)
            .read(true)
            .write(true)
            .truncate(false)
            .open(&lock_path)?;
        startup_lock.lock()?;
        let startup_guard = FileLockGuard {
            _file: startup_lock,
        };

        let mut identity = load_or_make_identity(&dir.join("node.key"))?;
        let sign_seed: [u8; 32] = identity[..32].try_into().expect("fixed identity length");
        let box_seed: [u8; 32] = identity[32..].try_into().expect("fixed identity length");
        identity.fill(0);

        let sign_pub = ed_pub(&sign_seed);
        let box_pub = MontgomeryPoint::mul_base_clamped(box_seed).to_bytes();
        let mut db = Self {
            dir: dir.clone(),
            lock_path,
            blocks_dir,
            peers_dir,
            sign_seed,
            sign_pub,
            box_pub,
            ygg,
            public_port,
            objects: HashMap::new(),
            peers: HashMap::new(),
            pull: HashMap::new(),
            push: HashMap::new(),
            max_blocks: max_blocks.max(1),
        };
        db.load_objects()?;
        db.load_peers()?;
        db.load_cursors();
        drop(startup_guard);
        Ok(db)
    }

    pub fn node_record(&self) -> Option<Vec<u8>> {
        let ygg = self.ygg?;
        if self.public_port == 0 {
            return None;
        }
        let mut w = Writer::new();
        w.fixed(b"SCN1")
            .fixed(&self.sign_pub)
            .fixed(&self.box_pub)
            .fixed(&ygg)
            .u16(self.public_port as u32)
            .u8(2)
            .u64(now_ms());
        let mut raw = w.into_vec();
        raw.extend_from_slice(&ed_sign(&self.sign_seed, &raw));
        Some(raw)
    }

    pub fn peers_payload(&self) -> Vec<u8> {
        let now = now_ms();
        let mut peers: Vec<&NodeRecord> = self
            .peers
            .values()
            .filter(|p| now.saturating_sub(p.ts) <= 7 * 24 * 60 * 60 * 1000)
            .collect();
        peers.sort_by(|a, b| b.ts.cmp(&a.ts));
        peers.truncate(300);

        let own = self.node_record();
        let mut w = Writer::new();
        w.uv(peers.len() as u64 + u64::from(own.is_some()));
        if let Some(raw) = own {
            w.bytes(&raw);
        }
        for peer in peers {
            w.bytes(&peer.raw);
        }
        w.into_vec()
    }

    pub fn store_peer(&mut self, raw: &[u8]) -> Result<(), String> {
        let _lock = self.lock_shared_dir().map_err(|e| e.to_string())?;
        self.load_peers().map_err(|e| e.to_string())?;
        let peer = parse_node(raw, now_ms())?;
        if peer.sign == self.sign_pub {
            return Ok(());
        }
        if self
            .peers
            .values()
            .any(|old| old.ygg == peer.ygg && old.sign != peer.sign)
        {
            return Err("Yggdrasil address is already pinned to another node key".into());
        }
        if let Some(old) = self.peers.get(&peer.sign) {
            if old.ts >= peer.ts {
                return Ok(());
            }
        }
        if self.peers.len() >= MAX_PEERS && !self.peers.contains_key(&peer.sign) {
            return Err("peer capacity reached".into());
        }
        atomic_write(
            &self.peers_dir.join(format!("{}.scn", to_hex(&peer.sign))),
            raw,
        )
        .map_err(|e| e.to_string())?;
        self.peers.insert(peer.sign, peer);
        Ok(())
    }

    fn lock_shared_dir(&self) -> std::io::Result<FileLockGuard> {
        let lock_file = OpenOptions::new()
            .read(true)
            .write(true)
            .open(&self.lock_path)?;
        lock_file.lock()?;
        Ok(FileLockGuard { _file: lock_file })
    }

    pub fn store_discovered_peer(
        &mut self,
        raw: &[u8],
        expected_sign: &[u8; 32],
        expected_ygg: &[u8; 16],
        expected_port: u16,
    ) -> Result<(), String> {
        let peer = parse_node(raw, now_ms())?;
        if &peer.sign != expected_sign || &peer.ygg != expected_ygg || peer.port != expected_port {
            return Err("node record does not match the Yggdrasil peer and target port".into());
        }
        self.store_peer(raw)
    }

    pub fn store_announced_peer(
        &mut self,
        raw: &[u8],
        source_ygg: &[u8; 16],
    ) -> Result<(), String> {
        let peer = parse_node(raw, now_ms())?;
        if &peer.ygg != source_ygg {
            return Err("announced Yggdrasil address does not match connection source".into());
        }
        self.store_discovered_peer(raw, &peer.sign, source_ygg, peer.port)
    }

    pub fn has_version(&self, id: &[u8; 16], version: u64) -> bool {
        self.objects
            .get(id)
            .is_some_and(|o| o.reference.version >= version)
    }

    pub fn store_block(&mut self, raw: &[u8]) -> Result<bool, String> {
        if raw.len() > MAX_BLOCK {
            return Err("block too large".into());
        }
        let (id, version, cid, owner) = parse_block(raw)?;
        let old = self.objects.get(&id).cloned();
        if old.as_ref().is_some_and(|o| o.owner != owner) {
            return Err("owner mismatch".into());
        }
        let old_reference = old.as_ref().map(|o| o.reference.clone());
        if old_reference.as_ref().is_some_and(|o| o.version >= version) {
            return Ok(false);
        }
        if old_reference.is_none() && self.objects.len() >= self.max_blocks {
            return Err("block capacity reached".into());
        }
        let block_path = self.blocks_dir.join(format!("{}.block", to_hex(&cid)));
        atomic_write(&block_path, raw).map_err(|e| e.to_string())?;
        let stored_at = now_ms();
        self.objects.insert(
            id,
            ObjectMeta {
                reference: ObjectRef {
                    id,
                    cid,
                    version,
                    stored_at,
                },
                owner,
            },
        );
        if let Some(old) = old_reference {
            if old.cid != cid {
                let old_still_used = self.objects.values().any(|o| o.reference.cid == old.cid);
                if !old_still_used {
                    let _ = fs::remove_file(
                        self.blocks_dir.join(format!("{}.block", to_hex(&old.cid))),
                    );
                }
            }
        }
        Ok(true)
    }

    pub fn get_block(&self, cid: &[u8; 32]) -> Option<Vec<u8>> {
        fs::read(self.blocks_dir.join(format!("{}.block", to_hex(cid))))
            .ok()
            .filter(|b| b.len() <= MAX_BLOCK && sha256(b) == *cid)
    }

    pub fn index_page(&self, since: u64, offset: usize, limit: usize) -> Vec<ObjectRef> {
        let mut refs: Vec<ObjectRef> = self
            .objects
            .values()
            .map(|o| o.reference.clone())
            .filter(|r| r.stored_at > since)
            .collect();
        refs.sort_by(|a, b| a.stored_at.cmp(&b.stored_at).then_with(|| a.id.cmp(&b.id)));
        refs.into_iter()
            .skip(offset)
            .take(limit.min(MAX_PAGE))
            .collect()
    }

    pub fn index_payload(&self, since: u64, offset: usize) -> Vec<u8> {
        let refs = self.index_page(since, offset, MAX_PAGE);
        let mut w = Writer::new();
        w.uv(refs.len() as u64);
        for item in refs {
            w.fixed(&item.id).fixed(&item.cid).u64(item.version);
        }
        w.into_vec()
    }

    pub fn cursor(&self, base: &str, pushing: bool) -> SyncCursor {
        let cursors = if pushing { &self.push } else { &self.pull };
        cursors.get(base).cloned().unwrap_or(SyncCursor {
            since: 0,
            offset: 0,
        })
    }

    pub fn set_cursor(
        &mut self,
        base: &str,
        pushing: bool,
        cursor: SyncCursor,
    ) -> std::io::Result<()> {
        let cursors = if pushing {
            &mut self.push
        } else {
            &mut self.pull
        };
        cursors.insert(base.to_string(), cursor);
        self.save_cursors()
    }

    pub fn peer_urls(&self) -> Vec<String> {
        let now = now_ms();
        self.peers
            .values()
            .filter(|p| now.saturating_sub(p.ts) <= 7 * 24 * 60 * 60 * 1000)
            .filter(|p| is_ygg(p.ygg) && p.port != 0)
            .map(|p| format!("http://[{}]:{}", Ipv6Addr::from(p.ygg), p.port))
            .collect()
    }

    fn load_objects(&mut self) -> std::io::Result<()> {
        for item in fs::read_dir(&self.blocks_dir)? {
            let item = item?;
            if !item.file_type()?.is_file()
                || item.path().extension().map_or(true, |e| e != "block")
            {
                continue;
            }
            let metadata = item.metadata()?;
            if metadata.len() as usize > MAX_BLOCK {
                continue;
            }
            let raw = fs::read(item.path())?;
            let Ok((id, version, cid, owner)) = parse_block(&raw) else {
                continue;
            };
            if item.file_name().to_string_lossy() != format!("{}.block", to_hex(&cid)) {
                continue;
            }
            let stored_at = metadata
                .modified()
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as u64)
                .unwrap_or_else(now_ms);
            let candidate = ObjectRef {
                id,
                cid,
                version,
                stored_at,
            };
            let replace = self
                .objects
                .get(&id)
                .map_or(true, |old| old.reference.version < version);
            if replace {
                self.objects.insert(
                    id,
                    ObjectMeta {
                        reference: candidate,
                        owner,
                    },
                );
            }
        }
        Ok(())
    }

    fn load_peers(&mut self) -> std::io::Result<()> {
        for item in fs::read_dir(&self.peers_dir)? {
            let item = item?;
            if !item.file_type()?.is_file() || item.path().extension().map_or(true, |e| e != "scn")
            {
                continue;
            }
            let raw = fs::read(item.path())?;
            if let Ok(peer) = parse_node(&raw, now_ms()) {
                if peer.sign != self.sign_pub {
                    if self
                        .peers
                        .values()
                        .any(|old| old.ygg == peer.ygg && old.sign != peer.sign)
                    {
                        continue;
                    }
                    let replace = self
                        .peers
                        .get(&peer.sign)
                        .map_or(true, |old| old.ts < peer.ts);
                    if replace {
                        self.peers.insert(peer.sign, peer);
                    }
                }
            }
        }
        Ok(())
    }

    pub fn refresh_peers(&mut self) -> std::io::Result<()> {
        self.load_peers()
    }

    fn load_cursors(&mut self) {
        let Ok(raw) = fs::read(self.dir.join("sync.bin")) else {
            return;
        };
        let mut r = Reader::new(&raw);
        if r.magic("SCP1").is_err() {
            return;
        }
        let Ok(n) = r.uv() else { return };
        if n > 100_000 {
            return;
        }
        for _ in 0..n {
            let Ok(base) = r.bytes(1024) else { return };
            let Ok(since) = r.u64() else { return };
            let Ok(offset) = r.u32() else { return };
            self.pull.insert(
                String::from_utf8_lossy(&base).into_owned(),
                SyncCursor {
                    since,
                    offset: offset as usize,
                },
            );
        }
        let Ok(n) = r.uv() else { return };
        if n > 100_000 {
            return;
        }
        for _ in 0..n {
            let Ok(base) = r.bytes(1024) else { return };
            let Ok(since) = r.u64() else { return };
            let Ok(offset) = r.u32() else { return };
            self.push.insert(
                String::from_utf8_lossy(&base).into_owned(),
                SyncCursor {
                    since,
                    offset: offset as usize,
                },
            );
        }
        if r.done().is_err() {
            self.pull.clear();
            self.push.clear();
        }
    }

    fn save_cursors(&self) -> std::io::Result<()> {
        let mut w = Writer::new();
        w.fixed(b"SCP1").uv(self.pull.len() as u64);
        for (base, c) in &self.pull {
            w.bytes(base.as_bytes()).u64(c.since).u32(c.offset as u64);
        }
        w.uv(self.push.len() as u64);
        for (base, c) in &self.push {
            w.bytes(base.as_bytes()).u64(c.since).u32(c.offset as u64);
        }
        atomic_write(&self.dir.join("sync.bin"), &w.into_vec())
    }
}

struct FileLockGuard {
    _file: File,
}

pub struct HttpResponse {
    pub status: u16,
    pub body: Vec<u8>,
}

pub fn http_request(
    base: &str,
    method: &str,
    path: &str,
    body: &[u8],
    socks: Option<SocketAddr>,
) -> Result<HttpResponse, String> {
    http_request_with_timeout(base, method, path, body, socks, Duration::from_secs(30))
}

pub fn http_request_with_timeout(
    base: &str,
    method: &str,
    path: &str,
    body: &[u8],
    socks: Option<SocketAddr>,
    timeout: Duration,
) -> Result<HttpResponse, String> {
    let (host, port) = parse_ygg_url(base)?;
    let mut stream = if let Some(proxy) = socks {
        let mut s = TcpStream::connect_timeout(&proxy, timeout)
            .map_err(|e| format!("SOCKS connect: {e}"))?;
        s.set_read_timeout(Some(timeout)).ok();
        s.set_write_timeout(Some(timeout)).ok();
        s.write_all(&[5, 1, 0]).map_err(|e| e.to_string())?;
        let mut greeting = [0; 2];
        s.read_exact(&mut greeting).map_err(|e| e.to_string())?;
        if greeting != [5, 0] {
            return Err("SOCKS5 proxy rejected no-auth".into());
        }
        let mut connect = vec![5, 1, 0, 4];
        connect.extend_from_slice(&host.octets());
        connect.extend_from_slice(&port.to_be_bytes());
        s.write_all(&connect).map_err(|e| e.to_string())?;
        let mut response = [0; 4];
        s.read_exact(&mut response).map_err(|e| e.to_string())?;
        if response[0] != 5 || response[1] != 0 {
            return Err(format!("SOCKS5 connect failed: {}", response[1]));
        }
        let addr_len = match response[3] {
            1 => 4,
            3 => {
                let mut n = [0; 1];
                s.read_exact(&mut n).map_err(|e| e.to_string())?;
                n[0] as usize
            }
            4 => 16,
            _ => return Err("invalid SOCKS5 address type".into()),
        };
        let mut discard = vec![0; addr_len + 2];
        s.read_exact(&mut discard).map_err(|e| e.to_string())?;
        s
    } else {
        TcpStream::connect_timeout(&SocketAddr::new(std::net::IpAddr::V6(host), port), timeout)
            .map_err(|e| format!("peer connect: {e}"))?
    };
    stream.set_read_timeout(Some(timeout)).ok();
    stream.set_write_timeout(Some(timeout)).ok();
    let request = format!(
        "{method} {path} HTTP/1.1\r\nHost: [{host}]:{port}\r\nConnection: close\r\nContent-Type: application/octet-stream\r\nContent-Length: {}\r\n\r\n",
        body.len()
    );
    stream
        .write_all(request.as_bytes())
        .map_err(|e| e.to_string())?;
    stream.write_all(body).map_err(|e| e.to_string())?;
    let mut response = Vec::new();
    stream
        .take((MAX_BLOCK * 2 + 1024 * 1024) as u64)
        .read_to_end(&mut response)
        .map_err(|e| e.to_string())?;
    parse_http_response(&response)
}

fn parse_http_response(raw: &[u8]) -> Result<HttpResponse, String> {
    let end = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or("bad HTTP headers")?;
    let headers = std::str::from_utf8(&raw[..end]).map_err(|_| "bad HTTP header text")?;
    let status = headers
        .lines()
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|s| s.parse::<u16>().ok())
        .ok_or("bad HTTP status")?;
    let chunked = headers.lines().any(|l| {
        l.to_ascii_lowercase().starts_with("transfer-encoding:")
            && l.to_ascii_lowercase().contains("chunked")
    });
    let body = &raw[end + 4..];
    let body = if chunked {
        decode_chunked(body)?
    } else {
        body.to_vec()
    };
    Ok(HttpResponse { status, body })
}

fn decode_chunked(raw: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    let mut pos = 0;
    loop {
        let line_end = raw[pos..]
            .windows(2)
            .position(|w| w == b"\r\n")
            .ok_or("bad chunk framing")?
            + pos;
        let size_text = std::str::from_utf8(&raw[pos..line_end])
            .map_err(|_| "bad chunk size")?
            .split(';')
            .next()
            .unwrap_or("");
        let size = usize::from_str_radix(size_text.trim(), 16).map_err(|_| "bad chunk size")?;
        pos = line_end + 2;
        if size == 0 {
            return Ok(out);
        }
        if pos + size + 2 > raw.len() || &raw[pos + size..pos + size + 2] != b"\r\n" {
            return Err("truncated HTTP chunk".into());
        }
        out.extend_from_slice(&raw[pos..pos + size]);
        pos += size + 2;
        if out.len() > MAX_BLOCK * 2 + 1024 * 1024 {
            return Err("HTTP body too large".into());
        }
    }
}

fn parse_ygg_url(base: &str) -> Result<(Ipv6Addr, u16), String> {
    let rest = base
        .strip_prefix("http://")
        .ok_or("peer URL must use HTTP")?;
    let rest = rest
        .strip_prefix('[')
        .ok_or("peer URL must use a Yggdrasil IPv6 address")?;
    let end = rest.find(']').ok_or("bad peer URL")?;
    let host: Ipv6Addr = rest[..end].parse().map_err(|_| "bad peer IPv6 address")?;
    if !is_ygg(host.octets()) && !(cfg!(test) && host.is_loopback()) {
        return Err("peer address is outside Yggdrasil 200::/7".into());
    }
    let port = rest[end + 1..]
        .strip_prefix(':')
        .ok_or("peer URL has no port")?
        .parse::<u16>()
        .map_err(|_| "bad peer port")?;
    if port == 0 {
        return Err("peer port is zero".into());
    }
    Ok((host, port))
}

fn parse_node(raw: &[u8], now: u64) -> Result<NodeRecord, String> {
    let mut r = Reader::new(raw);
    r.magic("SCN1").map_err(|e| e.0)?;
    let sign: [u8; 32] = r.fixed(32).map_err(|e| e.0)?.try_into().unwrap();
    let _box = r.fixed(32).map_err(|e| e.0)?;
    let ygg: [u8; 16] = r.fixed(16).map_err(|e| e.0)?.try_into().unwrap();
    let port = r.u16().map_err(|e| e.0)? as u16;
    let _flags = r.u8().map_err(|e| e.0)?;
    let ts = r.u64().map_err(|e| e.0)?;
    let signed = r.pos;
    let sig = r.fixed(64).map_err(|e| e.0)?;
    r.done().map_err(|e| e.0)?;
    if !ed_verify(&sign, &raw[..signed], &sig) {
        return Err("bad node signature".into());
    }
    if now.saturating_sub(ts) > 7 * 24 * 60 * 60 * 1000
        || ts.saturating_sub(now) > 60 * 60 * 1000
        || !is_ygg(ygg)
        || port == 0
    {
        return Err("invalid or stale node record".into());
    }
    Ok(NodeRecord {
        sign,
        ygg,
        port,
        ts,
        raw: raw.to_vec(),
    })
}

fn parse_block(raw: &[u8]) -> Result<([u8; 16], u64, [u8; 32], [u8; 32]), String> {
    if raw.len() > MAX_BLOCK || raw.len() < 4 + 16 + 32 + 8 + 64 {
        return Err("invalid block length".into());
    }
    let magic = &raw[..4];
    let mut r = Reader::new(raw);
    if magic == b"SCR1" || magic == b"SCR2" {
        if raw.len() > MAX_RECORD_BLOCK {
            return Err("record too big".into());
        }
        r.fixed(4).map_err(|e| e.0)?;
        let id: [u8; 16] = r.fixed(16).map_err(|e| e.0)?.try_into().unwrap();
        let version = r.u64().map_err(|e| e.0)?;
        let owner: [u8; 32] = r.fixed(32).map_err(|e| e.0)?.try_into().unwrap();
        let flags = r.u8().map_err(|e| e.0)?;
        let security = r.u8().map_err(|e| e.0)?;
        let ssid = r.bytes(32).map_err(|e| e.0)?;
        let bssid = r.bytes(6).map_err(|e| e.0)?;
        r.u32().map_err(|e| e.0)?;
        r.u32().map_err(|e| e.0)?;
        r.u8().map_err(|e| e.0)?;
        r.u64().map_err(|e| e.0)?;
        r.u32().map_err(|e| e.0)?;
        let threshold = r.u8().map_err(|e| e.0)?;
        let n = r.uv().map_err(|e| e.0)?;
        if n > 16 {
            return Err("too many guardians".into());
        }
        for _ in 0..n {
            r.fixed(32).map_err(|e| e.0)?;
            r.fixed(32).map_err(|e| e.0)?;
            r.fixed(16).map_err(|e| e.0)?;
            r.u8().map_err(|e| e.0)?;
        }
        let nonce = r.bytes(12).map_err(|e| e.0)?;
        r.bytes(MAX_RECORD).map_err(|e| e.0)?;
        if magic == b"SCR2" {
            r.bytes(1024).map_err(|e| e.0)?;
        }
        let signed = r.pos;
        let sig = r.fixed(64).map_err(|e| e.0)?;
        r.done().map_err(|e| e.0)?;
        if ssid.is_empty()
            || std::str::from_utf8(&ssid).is_err()
            || (bssid.len() != 0 && bssid.len() != 6)
            || nonce.len() != 12
            || security > 2
            || threshold as u64 > n
            || flags & !0x03 != 0
        {
            return Err("invalid record fields".into());
        }
        if !ed_verify(&owner, &raw[..signed], &sig) {
            return Err("bad record signature".into());
        }
        return Ok((id, version, sha256(raw), owner));
    }

    let magic_str = std::str::from_utf8(magic).map_err(|_| "bad object magic")?;
    let limit = match magic_str {
        "SCK2" => 64 * 1024,
        "SCV1" => 16 * 1024,
        "SCG1" => 2 * 1024,
        "SCM1" => 8 * 1024,
        _ => return Err("unsupported block type".into()),
    };
    r.fixed(4).map_err(|e| e.0)?;
    let id: [u8; 16] = r.fixed(16).map_err(|e| e.0)?.try_into().unwrap();
    let signer: [u8; 32] = r.fixed(32).map_err(|e| e.0)?.try_into().unwrap();
    let version = r.u64().map_err(|e| e.0)?;
    if magic_str == "SCK2" {
        r.u32().map_err(|e| e.0)?;
    }
    r.bytes(limit).map_err(|e| e.0)?;
    let signed = r.pos;
    let sig = r.fixed(64).map_err(|e| e.0)?;
    r.done().map_err(|e| e.0)?;
    if !ed_verify(&signer, &raw[..signed], &sig) {
        return Err("bad object signature".into());
    }
    Ok((id, version, sha256(raw), signer))
}

pub fn is_ygg(addr: [u8; 16]) -> bool {
    addr[0] & 0xfe == 0x02
}

#[allow(dead_code)]
pub fn ygg_address_for_key(public_key: &[u8; 32]) -> [u8; 16] {
    let mut inverted = *public_key;
    for byte in &mut inverted {
        *byte = !*byte;
    }

    let mut ones = 0usize;
    let mut found_zero = false;
    let mut address = [0u8; 16];
    address[0] = 0x02;
    let mut output_bit = 0usize;
    for bit_index in 0..256 {
        let bit = (inverted[bit_index / 8] >> (7 - bit_index % 8)) & 1;
        if !found_zero && bit == 1 {
            ones += 1;
        } else if !found_zero {
            found_zero = true;
        } else if output_bit < 112 {
            if bit == 1 {
                let bit_index = output_bit + 16;
                address[bit_index / 8] |= 1 << (7 - bit_index % 8);
            }
            output_bit += 1;
        }
    }
    address[1] = ones.min(255) as u8;
    address
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

fn load_or_make_identity(path: &Path) -> std::io::Result<Vec<u8>> {
    if let Ok(raw) = fs::read(path) {
        if raw.len() == 64 {
            return Ok(raw);
        }
    }
    let mut raw = vec![0u8; 64];
    getrandom::getrandom(&mut raw)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;
    atomic_write(path, &raw)?;
    Ok(raw)
}

pub fn atomic_write(path: &Path, data: &[u8]) -> std::io::Result<()> {
    let id = TEMP_ID.fetch_add(1, Ordering::Relaxed);
    let temp = path.with_extension(format!("tmp-{}-{id}", std::process::id()));
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&temp)?;
    file.write_all(data)?;
    file.sync_all()?;
    fs::rename(&temp, path)?;
    if let Some(parent) = path.parent() {
        if let Ok(dir) = File::open(parent) {
            let _ = dir.sync_all();
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir() -> PathBuf {
        std::env::temp_dir().join(format!(
            "stayconnect-p2p-test-{}-{}",
            std::process::id(),
            TEMP_ID.fetch_add(1, Ordering::Relaxed)
        ))
    }

    fn record(seed: &[u8; 32], id: [u8; 16], version: u64) -> Vec<u8> {
        let owner = ed_pub(seed);
        let mut w = Writer::new();
        w.fixed(b"SCR1")
            .fixed(&id)
            .u64(version)
            .fixed(&owner)
            .u8(0)
            .u8(0)
            .bytes(b"test-network")
            .bytes(&[])
            .u32(0)
            .u32(0)
            .u8(0)
            .u64(0)
            .u32(0)
            .u8(0)
            .uv(0)
            .bytes(&[7; 12])
            .bytes(b"ciphertext");
        let mut raw = w.into_vec();
        raw.extend_from_slice(&ed_sign(seed, &raw));
        raw
    }

    fn node_record(seed: &[u8; 32], ygg: [u8; 16], port: u16) -> Vec<u8> {
        let sign = ed_pub(seed);
        let mut w = Writer::new();
        w.fixed(b"SCN1")
            .fixed(&sign)
            .fixed(&[1; 32])
            .fixed(&ygg)
            .u16(port as u32)
            .u8(2)
            .u64(now_ms());
        let mut raw = w.into_vec();
        raw.extend_from_slice(&ed_sign(seed, &raw));
        raw
    }

    #[test]
    fn signed_blocks_persist_and_keep_latest_version() {
        let dir = temp_dir();
        let mut db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        let seed = [9; 32];
        let id = [4; 16];
        let v1 = record(&seed, id, 1);
        let v2 = record(&seed, id, 2);

        assert!(db.store_block(&v1).unwrap());
        assert!(!db.store_block(&v1).unwrap());
        assert!(db.store_block(&v2).unwrap());
        assert_eq!(
            db.store_block(&record(&[10; 32], id, 3)).unwrap_err(),
            "owner mismatch"
        );

        let cid = sha256(&v2);
        assert_eq!(db.get_block(&cid).unwrap(), v2);
        drop(db);

        let mut db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        assert!(db.has_version(&id, 2));
        assert!(!db.has_version(&id, 3));
        assert_eq!(db.index_page(0, 0, 10).len(), 1);
        assert_eq!(
            db.store_block(&record(&[10; 32], id, 3)).unwrap_err(),
            "owner mismatch"
        );
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn invalid_signature_is_rejected() {
        let dir = temp_dir();
        let mut db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        let mut raw = record(&[3; 32], [1; 16], 1);
        let last = raw.len() - 1;
        raw[last] ^= 0x80;
        assert!(db.store_block(&raw).is_err());
        assert!(db.index_page(0, 0, 10).is_empty());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn shared_directory_lock_serializes_threads() {
        let dir = temp_dir();
        let db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        let lock = db.lock_shared_dir().unwrap();
        let (tx, rx) = std::sync::mpsc::channel();
        let waiter = std::thread::spawn(move || {
            let _lock = db.lock_shared_dir().unwrap();
            tx.send(()).unwrap();
        });

        assert!(rx.recv_timeout(Duration::from_millis(30)).is_err());
        drop(lock);
        rx.recv_timeout(Duration::from_secs(1)).unwrap();
        waiter.join().unwrap();
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn shared_scr1_vector_is_accepted() {
        let raw =
            from_hex(include_str!("../../../../app/src/test/resources/scr1-valid.hex").trim());
        let (id, version, cid, owner) = parse_block(&raw).unwrap();

        assert_eq!(id, [4; 16]);
        assert_eq!(version, 1);
        assert_eq!(owner, ed_pub(&[9; 32]));
        assert_eq!(cid, sha256(&raw));
    }

    #[test]
    fn discovered_peer_must_match_ygg_key_address_and_service_port() {
        let dir = temp_dir();
        let mut db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        let seed = [6; 32];
        let sign = ed_pub(&seed);
        let ygg = [0x02, 0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1];
        let raw = node_record(&seed, ygg, 7700);

        assert!(db.store_discovered_peer(&raw, &sign, &ygg, 7700).is_ok());
        assert!(db
            .store_discovered_peer(&raw, &[7; 32], &ygg, 7700)
            .is_err());
        assert!(db.store_discovered_peer(&raw, &sign, &ygg, 8090).is_err());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn announced_peer_is_bound_to_source_ygg_and_node_key() {
        let dir = temp_dir();
        let mut db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        let ygg = [0x02, 0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1];
        let first = node_record(&[6; 32], ygg, 7700);
        let second = node_record(&[7; 32], ygg, 7700);
        let other_ygg = [0x02, 0x22, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2];

        assert!(db.store_announced_peer(&first, &ygg).is_ok());
        assert!(db.store_announced_peer(&first, &other_ygg).is_err());
        assert!(db.store_announced_peer(&second, &ygg).is_err());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn ygg_address_is_derived_from_peer_key() {
        let address = ygg_address_for_key(&[0; 32]);
        assert_eq!(address[0], 0x02);
        assert_eq!(address[1], 255);
        assert_eq!(&address[2..], &[0; 14]);
        assert_eq!(
            ygg_address_for_key(&[0xff; 32]),
            [0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]
        );
    }

    #[test]
    fn chunked_http_response_is_decoded() {
        let response =
            b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n";
        let parsed = parse_http_response(response).unwrap();
        assert_eq!(parsed.status, 200);
        assert_eq!(parsed.body, b"abc");
    }
}
