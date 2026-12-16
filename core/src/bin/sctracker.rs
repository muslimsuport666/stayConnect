#[path = "scserver/p2p.rs"]
#[allow(dead_code)]
mod p2p;

use serde::Deserialize;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Ipv6Addr, SocketAddr, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc;
use std::thread;
use std::time::Duration;

const MAX_ADMIN_RESPONSE: usize = 1024 * 1024;
const MAX_DIRECT_PEERS: usize = 1000;
const MAX_PARALLEL_PROBES: usize = 32;
const PROBE_TIMEOUT: Duration = Duration::from_secs(5);

type ProbePeer = ([u8; 32], [u8; 16], String);

#[derive(Deserialize)]
struct AdminResponse {
    status: String,
    #[serde(default)]
    error: Option<String>,
    response: serde_json::Value,
}

#[derive(Deserialize)]
struct GetPeersResponse {
    peers: Vec<AdminPeer>,
}

#[derive(Deserialize)]
struct AdminPeer {
    up: bool,
    key: Option<String>,
    address: Option<String>,
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let data_dir = PathBuf::from(std::env::var("SC_DATA").unwrap_or_else(|_| ".".into()));
    std::fs::create_dir_all(&data_dir)?;

    let admin_api = std::env::var("SC_YGG_ADMIN")
        .unwrap_or_else(|_| "127.0.0.1:9001".into())
        .parse::<SocketAddr>()?;
    if !admin_api.ip().is_loopback() {
        return Err(
            "SC_YGG_ADMIN must be loopback-only; Yggdrasil-NG admin API has no authentication"
                .into(),
        );
    }
    let target_port = std::env::var("SC_PUBLIC_PORT")
        .unwrap_or_else(|_| "7700".into())
        .parse::<u16>()?;
    if target_port == 0 {
        return Err("SC_PUBLIC_PORT must be nonzero".into());
    }
    let interval = std::env::var("SC_TRACKER_INTERVAL_SECS")
        .unwrap_or_else(|_| "300".into())
        .parse::<u64>()?
        .clamp(30, 86_400);

    let mut db = p2p::P2pDb::open(&data_dir, None, target_port, 1)?;
    println!(
        "sctracker: Yggdrasil-NG admin tcp://{admin_api}, target port {target_port}, interval {interval}s"
    );
    loop {
        if let Err(error) = discover(&mut db, admin_api, target_port) {
            eprintln!("tracker cycle failed: {error}");
        }
        std::thread::sleep(Duration::from_secs(interval));
    }
}

fn discover(db: &mut p2p::P2pDb, admin_api: SocketAddr, target_port: u16) -> Result<(), String> {
    let peers = get_connected_peers(admin_api)?;
    let mut candidates: Vec<ProbePeer> = Vec::new();

    for peer in peers
        .into_iter()
        .filter(|peer| peer.up)
        .take(MAX_DIRECT_PEERS)
    {
        let (Some(key), Some(address)) = (peer.key, peer.address) else {
            continue;
        };
        let Some(key) = decode_key(&key) else {
            continue;
        };
        let Ok(address) = address.parse::<Ipv6Addr>() else {
            continue;
        };
        let ygg = address.octets();
        if ygg[0] & 0xfe != 0x02 || p2p::ygg_address_for_key(&key) != ygg {
            continue;
        }

        let base = format!("http://[{address}]:{target_port}");
        candidates.push((key, ygg, base));
    }

    let checked = candidates.len();
    let responses = probe_peers(&candidates, |base| {
        p2p::http_request_with_timeout(base, "GET", "/p2p/v1/node", &[], None, PROBE_TIMEOUT)
            .ok()
            .filter(|response| response.status == 200)
            .map(|response| response.body)
    });
    let added = responses
        .into_iter()
        .filter(|(key, ygg, response)| {
            db.store_discovered_peer(response, key, ygg, target_port)
                .is_ok()
        })
        .count();

    println!(
        "tracker: {} direct Ygg peers checked on port {}, {} signed stayConnect node(s) added",
        checked, target_port, added
    );
    Ok(())
}

fn probe_peers<F>(peers: &[ProbePeer], request: F) -> Vec<([u8; 32], [u8; 16], Vec<u8>)>
where
    F: Fn(&str) -> Option<Vec<u8>> + Sync,
{
    if peers.is_empty() {
        return Vec::new();
    }

    let next = AtomicUsize::new(0);
    let (tx, rx) = mpsc::channel();
    thread::scope(|scope| {
        for _ in 0..peers.len().min(MAX_PARALLEL_PROBES) {
            let tx = tx.clone();
            let next = &next;
            let request = &request;
            scope.spawn(move || loop {
                let i = next.fetch_add(1, Ordering::Relaxed);
                let Some((key, ygg, base)) = peers.get(i) else {
                    break;
                };
                if let Some(response) = request(base) {
                    let _ = tx.send((*key, *ygg, response));
                }
            });
        }
        drop(tx);
        rx.into_iter().collect()
    })
}

fn get_connected_peers(admin_api: SocketAddr) -> Result<Vec<AdminPeer>, String> {
    let mut stream = TcpStream::connect_timeout(&admin_api, Duration::from_secs(3))
        .map_err(|error| format!("cannot connect to Yggdrasil-NG admin API: {error}"))?;
    stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .map_err(|error| error.to_string())?;
    stream
        .set_write_timeout(Some(Duration::from_secs(5)))
        .map_err(|error| error.to_string())?;
    stream
        .write_all(b"{\"request\":\"getPeers\",\"arguments\":{},\"keepalive\":false}\n")
        .map_err(|error| error.to_string())?;

    let mut response = Vec::new();
    BufReader::new(stream)
        .take(MAX_ADMIN_RESPONSE as u64)
        .read_until(b'\n', &mut response)
        .map_err(|error| error.to_string())?;
    if response.len() >= MAX_ADMIN_RESPONSE {
        return Err("Yggdrasil-NG admin response exceeded 1 MiB".into());
    }

    let response: AdminResponse = serde_json::from_slice(&response)
        .map_err(|error| format!("invalid admin JSON: {error}"))?;
    if response.status != "success" {
        return Err(response
            .error
            .unwrap_or_else(|| "admin request failed".into()));
    }
    serde_json::from_value::<GetPeersResponse>(response.response)
        .map(|response| response.peers)
        .map_err(|error| format!("invalid getPeers payload: {error}"))
}

fn decode_key(value: &str) -> Option<[u8; 32]> {
    let bytes = sccore::binfmt::from_hex(value);
    bytes.try_into().ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_yggdrasil_ng_get_peers_response() {
        let response = br#"{"status":"success","request":{"request":"getPeers"},"response":{"peers":[{"up":true,"key":"abababababababababababababababababababababababababababababababab","address":"200:abcd::1"},{"up":false,"key":"-","address":"-"}]}}"#;
        let response: AdminResponse = serde_json::from_slice(response).unwrap();
        let peers: GetPeersResponse = serde_json::from_value(response.response).unwrap();
        assert_eq!(peers.peers.len(), 2);
        assert!(peers.peers[0].up);
        assert_eq!(peers.peers[0].address.as_deref(), Some("200:abcd::1"));
        assert!(!peers.peers[1].up);
    }

    #[test]
    fn admin_api_response_errors_are_reported() {
        let response = br#"{"status":"error","error":"admin disabled","response":null}"#;
        let response: AdminResponse = serde_json::from_slice(response).unwrap();
        assert_eq!(response.status, "error");
        assert_eq!(response.error.as_deref(), Some("admin disabled"));
    }

    #[test]
    fn probes_peers_concurrently() {
        let peers: Vec<ProbePeer> = (0..12)
            .map(|i| ([i; 32], [i; 16], format!("http://peer-{i}")))
            .collect();
        let active = AtomicUsize::new(0);
        let peak = AtomicUsize::new(0);

        let responses = probe_peers(&peers, |base| {
            let current = active.fetch_add(1, Ordering::SeqCst) + 1;
            peak.fetch_max(current, Ordering::SeqCst);
            thread::sleep(Duration::from_millis(20));
            active.fetch_sub(1, Ordering::SeqCst);
            Some(base.as_bytes().to_vec())
        });

        assert_eq!(responses.len(), peers.len());
        assert!(peak.load(Ordering::SeqCst) > 1);
    }
}
