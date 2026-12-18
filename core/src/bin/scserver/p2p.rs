use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::net::{Ipv6Addr, SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use aes_gcm::aead::{Aead, Payload};
use aes_gcm::{Aes256Gcm, KeyInit, Nonce};
use curve25519_dalek::montgomery::MontgomeryPoint;
use hkdf::Hkdf;
use sccore::binfmt::{to_hex, Reader, Writer};
use sccore::crypto::{ed_pub, ed_sign, ed_verify, sha256};
use sha2::Sha256;

const MAX_RECORD: usize = 16 * 1024;
const MAX_RECORD_BLOCK: usize = 16 * 1024;
const MAX_BLOCK: usize = 64 * 1024 + 256;
const MAX_PEERS: usize = 100_000;
const MAX_SHARES: usize = 20_000;
const MAX_SHARE_SIZE: usize = 256;
const MAX_SHARE_BLOB: usize = 384;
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
    flags: u8,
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
    shares_dir: PathBuf,
    sign_seed: [u8; 32],
    sign_pub: [u8; 32],
    box_seed: [u8; 32],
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
        let shares_dir = dir.join("shares");
        fs::create_dir_all(&blocks_dir)?;
        fs::create_dir_all(&peers_dir)?;
        fs::create_dir_all(&shares_dir)?;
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
            shares_dir,
            sign_seed,
            sign_pub,
            box_seed,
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

    pub fn store_share(&self, raw: &[u8]) -> Result<(), String> {
        let share = parse_share(raw)?;
        let mut plain = unwrap_share(
            &self.box_seed,
            &self.box_pub,
            &share.wrapped,
            &share_info(&share.record_id, share.index),
        )?;
        if plain.len() != 32 {
            plain.fill(0);
            return Err("invalid share payload".into());
        }
        plain.fill(0);

        let _lock = self.lock_shared_dir().map_err(|e| e.to_string())?;
        let path = self.share_path(&share.record_id, &share.owner, share.index);
        if !path.exists() {
            let count = fs::read_dir(&self.shares_dir)
                .map_err(|e| e.to_string())?
                .filter_map(Result::ok)
                .filter(|entry| entry.path().extension().is_some_and(|ext| ext == "scs"))
                .count();
            if count >= MAX_SHARES {
                return Err("share capacity reached".into());
            }
        }
        atomic_write(&path, raw).map_err(|e| e.to_string())
    }

    pub fn release_share(
        &self,
        record_id: &[u8; 16],
        owner: &[u8; 32],
        index: u8,
        buyer_box: &[u8; 32],
    ) -> Result<Option<Vec<u8>>, String> {
        let _lock = self.lock_shared_dir().map_err(|e| e.to_string())?;
        let path = self.share_path(record_id, owner, index);
        let raw = match fs::read(path) {
            Ok(raw) => raw,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(error) => return Err(error.to_string()),
        };
        let share = parse_share(&raw)?;
        let info = share_info(record_id, index);
        let mut plain = unwrap_share(&self.box_seed, &self.box_pub, &share.wrapped, &info)?;
        if plain.len() != 32 {
            plain.fill(0);
            return Err("invalid share payload".into());
        }
        let wrapped = wrap_share(&plain, buyer_box, &info);
        plain.fill(0);
        wrapped.map(Some)
    }

    fn share_path(&self, record_id: &[u8; 16], owner: &[u8; 32], index: u8) -> PathBuf {
        self.shares_dir.join(format!(
            "{}-{}-{index}.scs",
            to_hex(record_id),
            to_hex(owner)
        ))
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

    pub fn notary_urls(&self) -> Vec<String> {
        let now = now_ms();
        let mut urls: Vec<String> = self
            .peers
            .values()
            .filter(|peer| {
                now.saturating_sub(peer.ts) <= 7 * 24 * 60 * 60 * 1000
                    && peer.flags & 2 != 0
                    && is_ygg(peer.ygg)
                    && peer.port != 0
            })
            .map(|peer| format!("http://[{}]:{}", Ipv6Addr::from(peer.ygg), peer.port))
            .collect();
        urls.sort();
        urls.dedup();
        urls.truncate(32);
        urls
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
    let flags = u8::try_from(r.u8().map_err(|e| e.0)?).map_err(|e| e.to_string())?;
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
        flags,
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

struct ShareBlob {
    record_id: [u8; 16],
    owner: [u8; 32],
    index: u8,
    wrapped: Vec<u8>,
}

fn parse_share(raw: &[u8]) -> Result<ShareBlob, String> {
    if raw.len() > MAX_SHARE_BLOB {
        return Err("share blob too large".into());
    }
    let mut r = Reader::new(raw);
    if r.fixed(4).map_err(|e| e.0)? != b"SCS1" {
        return Err("bad share magic".into());
    }
    let record_id: [u8; 16] = r.fixed(16).map_err(|e| e.0)?.try_into().unwrap();
    let owner: [u8; 32] = r.fixed(32).map_err(|e| e.0)?.try_into().unwrap();
    let index = u8::try_from(r.u8().map_err(|e| e.0)?).map_err(|e| e.to_string())?;
    let threshold = r.u8().map_err(|e| e.0)?;
    let wrapped = r.bytes(MAX_SHARE_SIZE).map_err(|e| e.0)?;
    let signed_len = r.pos;
    let signature = r.fixed(64).map_err(|e| e.0)?;
    r.done().map_err(|e| e.0)?;
    if index == 0 || threshold == 0 || wrapped.len() < 60 {
        return Err("invalid share".into());
    }
    if !ed_verify(&owner, &raw[..signed_len], &signature) {
        return Err("bad share signature".into());
    }
    Ok(ShareBlob {
        record_id,
        owner,
        index,
        wrapped,
    })
}

fn share_info(record_id: &[u8; 16], index: u8) -> Vec<u8> {
    let mut info = Vec::with_capacity(17);
    info.extend_from_slice(record_id);
    info.push(index);
    info
}

fn share_wrap_key(
    shared: &[u8; 32],
    ephemeral_pub: &[u8; 32],
    recipient_pub: &[u8; 32],
    info: &[u8],
) -> Result<[u8; 32], String> {
    let mut salt = Vec::with_capacity(64);
    salt.extend_from_slice(ephemeral_pub);
    salt.extend_from_slice(recipient_pub);
    let mut hkdf_info = b"stayconnect share v1".to_vec();
    hkdf_info.extend_from_slice(info);
    let hkdf = Hkdf::<Sha256>::new(Some(&salt), shared);
    let mut key = [0u8; 32];
    hkdf.expand(&hkdf_info, &mut key)
        .map_err(|_| "share key derivation failed".to_string())?;
    Ok(key)
}

fn unwrap_share(
    box_seed: &[u8; 32],
    box_pub: &[u8; 32],
    wrapped: &[u8],
    info: &[u8],
) -> Result<Vec<u8>, String> {
    if wrapped.len() < 60 || wrapped.len() > MAX_SHARE_SIZE {
        return Err("invalid wrapped share size".into());
    }
    let ephemeral_pub: [u8; 32] = wrapped[..32].try_into().unwrap();
    let mut shared = MontgomeryPoint(ephemeral_pub)
        .mul_clamped(*box_seed)
        .to_bytes();
    if shared == [0; 32] {
        return Err("invalid wrapped share key".into());
    }
    let key_result = share_wrap_key(&shared, &ephemeral_pub, box_pub, info);
    shared.fill(0);
    let mut key = key_result?;
    let cipher = Aes256Gcm::new_from_slice(&key).map_err(|_| "invalid share key".to_string())?;
    let result = cipher
        .decrypt(
            Nonce::from_slice(&wrapped[32..44]),
            Payload {
                msg: &wrapped[44..],
                aad: info,
            },
        )
        .map_err(|_| "share is not encrypted for this storage node".to_string());
    key.fill(0);
    result
}

fn wrap_share(plain: &[u8], recipient_pub: &[u8; 32], info: &[u8]) -> Result<Vec<u8>, String> {
    let mut ephemeral_seed = [0u8; 32];
    getrandom::getrandom(&mut ephemeral_seed).map_err(|e| e.to_string())?;
    let ephemeral_pub = MontgomeryPoint::mul_base_clamped(ephemeral_seed).to_bytes();
    let mut shared = MontgomeryPoint(*recipient_pub)
        .mul_clamped(ephemeral_seed)
        .to_bytes();
    ephemeral_seed.fill(0);
    if shared == [0; 32] {
        return Err("invalid recipient box key".into());
    }
    let mut nonce = [0u8; 12];
    getrandom::getrandom(&mut nonce).map_err(|e| e.to_string())?;
    let key_result = share_wrap_key(&shared, &ephemeral_pub, recipient_pub, info);
    shared.fill(0);
    let mut key = key_result?;
    let cipher = Aes256Gcm::new_from_slice(&key).map_err(|_| "invalid share key".to_string())?;
    let ciphertext = cipher
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: plain,
                aad: info,
            },
        )
        .map_err(|_| "share encryption failed".to_string());
    key.fill(0);
    let ciphertext = ciphertext?;
    let mut wrapped = Vec::with_capacity(32 + 12 + ciphertext.len());
    wrapped.extend_from_slice(&ephemeral_pub);
    wrapped.extend_from_slice(&nonce);
    wrapped.extend_from_slice(&ciphertext);
    Ok(wrapped)
}

#[cfg(test)]
mod tests {
    use super::*;
    use sccore::binfmt::from_hex;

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
        node_record_with_flags(seed, ygg, port, 2)
    }

    fn node_record_with_flags(seed: &[u8; 32], ygg: [u8; 16], port: u16, flags: u8) -> Vec<u8> {
        let sign = ed_pub(seed);
        let mut w = Writer::new();
        w.fixed(b"SCN1")
            .fixed(&sign)
            .fixed(&[1; 32])
            .fixed(&ygg)
            .u16(port as u32)
            .u8(flags.into())
            .u64(now_ms());
        let mut raw = w.into_vec();
        raw.extend_from_slice(&ed_sign(seed, &raw));
        raw
    }

    fn signed_share(
        owner_seed: &[u8; 32],
        record_id: [u8; 16],
        index: u8,
        threshold: u8,
        recipient_box: &[u8; 32],
    ) -> Vec<u8> {
        let wrapped =
            wrap_share(&[0x47; 32], recipient_box, &share_info(&record_id, index)).unwrap();
        let mut w = Writer::new();
        w.fixed(b"SCS1")
            .fixed(&record_id)
            .fixed(&ed_pub(owner_seed))
            .u8(index.into())
            .u8(threshold.into())
            .bytes(&wrapped);
        let mut raw = w.into_vec();
        raw.extend_from_slice(&ed_sign(owner_seed, &raw));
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
    fn shares_are_recipient_checked_persistent_and_releasable() {
        let dir = temp_dir();
        let db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        let record_id = [4; 16];
        let owner_seed = [9; 32];
        let share = signed_share(&owner_seed, record_id, 2, 1, &db.box_pub);
        db.store_share(&share).unwrap();

        let buyer_seed = [8; 32];
        let buyer_box = MontgomeryPoint::mul_base_clamped(buyer_seed).to_bytes();
        let wrapped = db
            .release_share(&record_id, &ed_pub(&owner_seed), 2, &buyer_box)
            .unwrap()
            .unwrap();
        assert_eq!(
            unwrap_share(
                &buyer_seed,
                &buyer_box,
                &wrapped,
                &share_info(&record_id, 2)
            )
            .unwrap(),
            [0x47; 32]
        );
        drop(db);

        let db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        assert!(db
            .release_share(&record_id, &ed_pub(&owner_seed), 1, &buyer_box)
            .unwrap()
            .is_none());
        assert!(db
            .release_share(&record_id, &ed_pub(&owner_seed), 2, &buyer_box)
            .unwrap()
            .is_some());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn shares_for_other_nodes_and_invalid_signatures_are_rejected() {
        let dir = temp_dir();
        let db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        let record_id = [3; 16];
        let owner_seed = [7; 32];
        let other_seed = [2; 32];
        let other_pub = MontgomeryPoint::mul_base_clamped(other_seed).to_bytes();
        let share = signed_share(&owner_seed, record_id, 1, 1, &other_pub);
        assert!(db.store_share(&share).is_err());

        let mut bad_signature = signed_share(&owner_seed, record_id, 1, 1, &db.box_pub);
        let last = bad_signature.len() - 1;
        bad_signature[last] ^= 0x80;
        assert!(db.store_share(&bad_signature).is_err());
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
    fn notary_urls_include_only_announced_notary_peers() {
        let dir = temp_dir();
        let mut db = P2pDb::open(&dir, None, 7700, 10).unwrap();
        let notary_ygg = [0x02, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1];
        let regular_ygg = [0x02, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2];
        db.store_peer(&node_record_with_flags(&[6; 32], notary_ygg, 7700, 2))
            .unwrap();
        db.store_peer(&node_record_with_flags(&[7; 32], regular_ygg, 7700, 1))
            .unwrap();

        assert_eq!(db.notary_urls(), vec!["http://[201::1]:7700"]);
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
