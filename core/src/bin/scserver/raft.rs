#[path = "raft_store.rs"]
mod raft_store;

use std::collections::{BTreeMap, BTreeSet};
use std::error::Error;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use openraft::error::{Infallible, InstallSnapshotError, NetworkError, Unreachable};
use openraft::network::{RPCOption, RaftNetwork, RaftNetworkFactory};
use openraft::raft::{
    AppendEntriesRequest, AppendEntriesResponse, InstallSnapshotRequest, InstallSnapshotResponse,
    VoteRequest, VoteResponse,
};
use openraft::storage::Adaptor;
use openraft::{BasicNode, Config, Raft};
use raft_store::{ExampleRequest, ExampleResponse, RedbStore, TypeConfig};
use serde::de::DeserializeOwned;
use serde::Serialize;

type NodeId = u64;
type RaftError<E = Infallible> = openraft::error::RaftError<NodeId, E>;
type RPCError<E = Infallible> = openraft::error::RPCError<NodeId, BasicNode, RaftError<E>>;

fn member_address(address: &str, public_key: &[u8; 32]) -> String {
    format!("{address}#{}", sccore::binfmt::to_hex(public_key))
}

fn parse_member_address(value: &str) -> Result<(String, [u8; 32]), String> {
    let (address, key_hex) = value
        .rsplit_once('#')
        .ok_or_else(|| "Raft membership address has no node key".to_string())?;
    let socket = address
        .parse::<SocketAddr>()
        .map_err(|error| format!("invalid Raft member address: {error}"))?;
    if !socket.is_ipv6() {
        return Err("Raft peers must use Yggdrasil IPv6 addresses".into());
    }
    if key_hex.len() != 64 || !key_hex.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return Err("Raft member node key must be 64 hex characters".into());
    }
    let key: [u8; 32] = sccore::binfmt::from_hex(key_hex)
        .try_into()
        .map_err(|_| "invalid Raft member node key")?;
    if !sccore::crypto::ed_pub_valid(&key) {
        return Err("invalid Raft member public key".into());
    }
    Ok((socket.to_string(), key))
}

pub fn public_address(value: &str) -> String {
    value
        .rsplit_once('#')
        .map_or(value, |(address, _)| address)
        .to_string()
}

pub fn parse_trusted_node_keys(value: &str) -> Result<BTreeMap<NodeId, [u8; 32]>, String> {
    let mut keys = BTreeMap::new();
    for pair in value.split(',').filter(|pair| !pair.trim().is_empty()) {
        let (id, key_hex) = pair
            .trim()
            .split_once('=')
            .ok_or_else(|| "trusted Raft keys must use node-id=public-key entries".to_string())?;
        let id = id
            .parse::<NodeId>()
            .map_err(|error| format!("invalid trusted Raft node id: {error}"))?;
        if key_hex.len() != 64 || !key_hex.bytes().all(|byte| byte.is_ascii_hexdigit()) {
            return Err(format!("invalid public key for trusted Raft node {id}"));
        }
        let key: [u8; 32] = sccore::binfmt::from_hex(key_hex)
            .try_into()
            .map_err(|_| format!("invalid public key for trusted Raft node {id}"))?;
        if !sccore::crypto::ed_pub_valid(&key) {
            return Err(format!("invalid public key for trusted Raft node {id}"));
        }
        if keys.insert(id, key).is_some() {
            return Err(format!("duplicate trusted Raft node id {id}"));
        }
    }
    Ok(keys)
}

pub fn read_legacy_committed_rows(
    data_dir: &std::path::Path,
) -> Result<Option<Vec<Vec<u8>>>, Box<dyn Error>> {
    let legacy_path = data_dir.join("scserver-raft");
    if !legacy_path.exists() {
        return Ok(None);
    }

    let db = Arc::new(sled::open(legacy_path)?);
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .worker_threads(1)
        .build()?;
    let legacy = runtime.block_on(openraft_sledstore::SledStore::new(db));
    let values = runtime.block_on(async { legacy.state_machine.read().await.get_all() })?;
    let mut rows = values
        .into_iter()
        .map(|value| {
            if value.len() % 2 != 0 || !value.bytes().all(|byte| byte.is_ascii_hexdigit()) {
                return Err(format!("invalid committed legacy ledger value: {value}").into());
            }
            Ok(sccore::binfmt::from_hex(&value))
        })
        .collect::<Result<Vec<_>, Box<dyn Error>>>()?;
    rows.sort_by_key(|row| {
        sccore::wire::parse_entry(row)
            .map(|entry| entry.seq)
            .unwrap_or(u64::MAX)
    });
    for (index, row) in rows.iter().enumerate() {
        let entry = sccore::wire::parse_entry(row).map_err(|error| error.0)?;
        if entry.seq != index as u64 + 1 {
            return Err(format!("legacy Raft ledger sequence gap at {}", index + 1).into());
        }
    }
    Ok(Some(rows))
}

pub fn node_id(address: &str) -> NodeId {
    let digest = sccore::crypto::sha256(address.as_bytes());
    u64::from_be_bytes(digest[..8].try_into().expect("SHA-256 prefix length")).max(1)
}

#[derive(Clone)]
struct YggNetwork {
    socks: Option<SocketAddr>,
    node_id: NodeId,
    node_seed: [u8; 32],
}

struct YggConnection {
    network: YggNetwork,
    target_id: NodeId,
    target_node: BasicNode,
}

impl YggNetwork {
    async fn send_rpc<Req, Resp, Err>(
        &self,
        target_id: NodeId,
        target_node: &BasicNode,
        endpoint: &str,
        request: Req,
    ) -> Result<Resp, openraft::error::RPCError<NodeId, BasicNode, Err>>
    where
        Req: Serialize + Send + 'static,
        Resp: DeserializeOwned,
        Err: std::error::Error,
    {
        let body = serde_json::to_vec(&request)
            .map_err(|error| openraft::error::RPCError::Network(NetworkError::new(&error)))?;
        let sender_id = self.node_id.to_be_bytes();
        let mut message = sender_id.to_vec();
        message.extend_from_slice(&body);
        let mut signed_body = sender_id.to_vec();
        signed_body.extend_from_slice(&sccore::crypto::ed_sign(&self.node_seed, &message));
        signed_body.extend_from_slice(&body);
        let (address, target_key) = parse_member_address(&target_node.addr).map_err(|error| {
            openraft::error::RPCError::Network(NetworkError::new(&std::io::Error::other(error)))
        })?;
        let base = format!("http://{address}");
        let path = format!("/raft/v1/{endpoint}");
        let socks = self.socks;
        let response = tokio::task::spawn_blocking(move || {
            crate::p2p::http_request_with_timeout(
                &base,
                "POST",
                &path,
                &signed_body,
                socks,
                Duration::from_secs(5),
            )
        })
        .await
        .map_err(|error| openraft::error::RPCError::Network(NetworkError::new(&error)))?
        .map_err(|error| {
            openraft::error::RPCError::Unreachable(Unreachable::new(&std::io::Error::other(error)))
        })?;

        if !(200..300).contains(&response.status) {
            let error = std::io::Error::other(format!("remote HTTP {}", response.status));
            return Err(openraft::error::RPCError::Unreachable(Unreachable::new(
                &error,
            )));
        }

        if response.body.len() < 72 {
            return Err(openraft::error::RPCError::Network(NetworkError::new(
                &std::io::Error::other("unsigned or truncated Raft response"),
            )));
        }
        let response_id =
            u64::from_be_bytes(response.body[..8].try_into().expect("checked length"));
        let signature = &response.body[8..72];
        let body = &response.body[72..];
        let mut message = response.body[..8].to_vec();
        message.extend_from_slice(body);
        if response_id != target_id || !sccore::crypto::ed_verify(&target_key, &message, signature)
        {
            return Err(openraft::error::RPCError::Network(NetworkError::new(
                &std::io::Error::other("invalid Raft response signature"),
            )));
        }
        serde_json::from_slice::<Resp>(body)
            .map_err(|error| openraft::error::RPCError::Network(NetworkError::new(&error)))
    }
}

impl RaftNetworkFactory<TypeConfig> for YggNetwork {
    type Network = YggConnection;

    async fn new_client(&mut self, target: NodeId, node: &BasicNode) -> Self::Network {
        YggConnection {
            network: self.clone(),
            target_id: target,
            target_node: node.clone(),
        }
    }
}

impl RaftNetwork<TypeConfig> for YggConnection {
    async fn append_entries(
        &mut self,
        request: AppendEntriesRequest<TypeConfig>,
        _option: RPCOption,
    ) -> Result<AppendEntriesResponse<NodeId>, RPCError> {
        self.network
            .send_rpc::<_, _, RaftError>(self.target_id, &self.target_node, "append", request)
            .await
    }

    async fn install_snapshot(
        &mut self,
        request: InstallSnapshotRequest<TypeConfig>,
        _option: RPCOption,
    ) -> Result<InstallSnapshotResponse<NodeId>, RPCError<InstallSnapshotError>> {
        self.network
            .send_rpc::<_, _, RaftError<InstallSnapshotError>>(
                self.target_id,
                &self.target_node,
                "snapshot",
                request,
            )
            .await
    }

    async fn vote(
        &mut self,
        request: VoteRequest<NodeId>,
        _option: RPCOption,
    ) -> Result<VoteResponse<NodeId>, RPCError> {
        self.network
            .send_rpc::<_, _, RaftError>(self.target_id, &self.target_node, "vote", request)
            .await
    }
}

pub struct ServerRaft {
    pub id: NodeId,
    pub address: String,
    pub raft: Raft<TypeConfig>,
    pub storage: Arc<RedbStore>,
    node_seed: [u8; 32],
    trusted_node_keys: BTreeMap<NodeId, [u8; 32]>,
    runtime: tokio::runtime::Runtime,
}

impl ServerRaft {
    pub fn open(
        data_dir: &std::path::Path,
        id: NodeId,
        address: String,
        socks: Option<SocketAddr>,
        node_seed: [u8; 32],
        trusted_node_keys: BTreeMap<NodeId, [u8; 32]>,
        bootstrap: bool,
    ) -> Result<Self, Box<dyn std::error::Error>> {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .worker_threads(2)
            .build()?;
        let storage = RedbStore::open(&data_dir.join("scserver-raft.redb"))?;
        let config = Config {
            heartbeat_interval: 500,
            election_timeout_min: 1500,
            election_timeout_max: 3000,
            ..Default::default()
        }
        .validate()?;
        let (log_store, state_machine) = Adaptor::new(storage.clone());
        let raft = runtime.block_on(Raft::new(
            id,
            Arc::new(config),
            YggNetwork {
                socks,
                node_id: id,
                node_seed,
            },
            log_store,
            state_machine,
        ))?;

        if bootstrap {
            let mut members = BTreeMap::new();
            members.insert(
                id,
                BasicNode {
                    addr: member_address(&address, &sccore::crypto::ed_pub(&node_seed)),
                },
            );
            match runtime.block_on(raft.initialize(members)) {
                Ok(()) => {}
                Err(openraft::error::RaftError::APIError(
                    openraft::error::InitializeError::NotAllowed(_),
                )) => {}
                Err(error) => return Err(Box::new(error)),
            }
        }

        Ok(Self {
            id,
            address,
            raft,
            storage,
            node_seed,
            trusted_node_keys,
            runtime,
        })
    }

    pub fn committed_rows(&self) -> Result<Vec<Vec<u8>>, String> {
        let state_machine = self.runtime.block_on(self.storage.state_machine.read());
        let mut rows = state_machine
            .get_all()
            .map_err(|error| error.to_string())?
            .into_iter()
            .map(|value| sccore::binfmt::from_hex(&value))
            .collect::<Vec<_>>();
        rows.sort_by_key(|row| {
            sccore::wire::parse_entry(row)
                .map(|entry| entry.seq)
                .unwrap_or(u64::MAX)
        });
        for (index, row) in rows.iter().enumerate() {
            let entry = sccore::wire::parse_entry(row).map_err(|error| error.0)?;
            if entry.seq != index as u64 + 1 {
                return Err(format!("Raft ledger sequence gap at {}", index + 1));
            }
        }
        Ok(rows)
    }

    pub fn committed_row_count(&self) -> Result<u64, String> {
        let state_machine = self.runtime.block_on(self.storage.state_machine.read());
        state_machine.row_count().map_err(|error| error.to_string())
    }

    pub fn committed_rows_from(&self, sequence: u64) -> Result<Vec<Vec<u8>>, String> {
        let state_machine = self.runtime.block_on(self.storage.state_machine.read());
        let values = state_machine
            .get_from_sequence(sequence)
            .map_err(|error| error.to_string())?;
        values
            .into_iter()
            .enumerate()
            .map(|(offset, value)| {
                let raw = sccore::binfmt::from_hex(&value);
                let entry = sccore::wire::parse_entry(&raw).map_err(|error| error.0)?;
                let offset = u64::try_from(offset)
                    .map_err(|error| format!("invalid committed ledger offset: {error}"))?;
                let expected = sequence
                    .checked_add(offset)
                    .ok_or_else(|| "ledger sequence overflow".to_string())?;
                if entry.seq != expected {
                    return Err(format!("Raft ledger sequence gap at {expected}"));
                }
                Ok(raw)
            })
            .collect()
    }

    pub fn commit_row(&self, sequence: u64, row: &[u8]) -> Result<(), String> {
        let request = ExampleRequest::Set {
            key: format!("ledger/{sequence:020}"),
            value: sccore::binfmt::to_hex(row),
        };
        self.runtime
            .block_on(async {
                tokio::time::timeout(Duration::from_secs(12), self.raft.client_write(request)).await
            })
            .map_err(|_| "quorum commit timed out".to_string())?
            .map(|response| {
                let _: Option<ExampleResponse> = Some(response.data);
            })
            .map_err(|error| error.to_string())
    }

    pub fn rpc(&self, endpoint: &str, signed_body: &[u8]) -> Option<(u16, Vec<u8>)> {
        if signed_body.len() < 72 {
            return Some((401, b"invalid Raft request signature".to_vec()));
        }
        let sender_id = u64::from_be_bytes(signed_body[..8].try_into().expect("checked length"));
        let signature = &signed_body[8..72];
        let body = &signed_body[72..];
        let member_key = self
            .members()
            .get(&sender_id)
            .and_then(|node| parse_member_address(&node.addr).ok().map(|(_, key)| key))
            .or_else(|| self.trusted_node_keys.get(&sender_id).copied());
        let mut message = signed_body[..8].to_vec();
        message.extend_from_slice(body);
        if !member_key.is_some_and(|key| sccore::crypto::ed_verify(&key, &message, signature)) {
            return Some((401, b"untrusted Raft RPC signer".to_vec()));
        }
        let result: Result<Vec<u8>, String> = match endpoint {
            "vote" => {
                let request = match serde_json::from_slice::<VoteRequest<NodeId>>(body) {
                    Ok(request) => request,
                    Err(error) => return Some((400, error.to_string().into_bytes())),
                };
                self.runtime
                    .block_on(self.raft.vote(request))
                    .map_err(|error| error.to_string())
                    .and_then(|response| serde_json::to_vec(&response).map_err(|e| e.to_string()))
            }
            "append" => {
                let request = match serde_json::from_slice::<AppendEntriesRequest<TypeConfig>>(body)
                {
                    Ok(request) => request,
                    Err(error) => return Some((400, error.to_string().into_bytes())),
                };
                self.runtime
                    .block_on(self.raft.append_entries(request))
                    .map_err(|error| error.to_string())
                    .and_then(|response| serde_json::to_vec(&response).map_err(|e| e.to_string()))
            }
            "snapshot" => {
                let request =
                    match serde_json::from_slice::<InstallSnapshotRequest<TypeConfig>>(body) {
                        Ok(request) => request,
                        Err(error) => return Some((400, error.to_string().into_bytes())),
                    };
                self.runtime
                    .block_on(self.raft.install_snapshot(request))
                    .map_err(|error| error.to_string())
                    .and_then(|response| serde_json::to_vec(&response).map_err(|e| e.to_string()))
            }
            _ => return None,
        };
        Some(match result {
            Ok(body) => {
                let sender_id = self.id.to_be_bytes();
                let mut message = sender_id.to_vec();
                message.extend_from_slice(&body);
                let mut signed = sender_id.to_vec();
                signed.extend_from_slice(&sccore::crypto::ed_sign(&self.node_seed, &message));
                signed.extend_from_slice(&body);
                (200, signed)
            }
            Err(error) => (500, error.into_bytes()),
        })
    }

    pub fn leader_id(&self) -> Option<NodeId> {
        self.raft.metrics().borrow().current_leader
    }

    pub fn members(&self) -> BTreeMap<NodeId, BasicNode> {
        self.raft
            .metrics()
            .borrow()
            .membership_config
            .membership()
            .nodes()
            .map(|(id, node)| (*id, node.clone()))
            .collect()
    }

    pub fn voter_ids(&self) -> Vec<NodeId> {
        self.raft
            .metrics()
            .borrow()
            .membership_config
            .membership()
            .voter_ids()
            .collect()
    }

    pub fn node_public_key_hex(&self) -> String {
        sccore::binfmt::to_hex(&sccore::crypto::ed_pub(&self.node_seed))
    }

    pub fn add_learner(
        &self,
        node_id: NodeId,
        address: String,
        public_key: [u8; 32],
    ) -> Result<(), String> {
        if !sccore::crypto::ed_pub_valid(&public_key) {
            return Err("invalid learner public key".into());
        }
        if self
            .members()
            .values()
            .filter_map(|node| parse_member_address(&node.addr).ok().map(|(_, key)| key))
            .any(|key| key == public_key)
        {
            return Err("learner key is already pinned to another cluster member".into());
        }
        self.runtime
            .block_on(async {
                tokio::time::timeout(
                    Duration::from_secs(20),
                    self.raft.add_learner(
                        node_id,
                        BasicNode {
                            addr: member_address(&address, &public_key),
                        },
                        true,
                    ),
                )
                .await
            })
            .map_err(|_| "adding learner timed out".to_string())?
            .map(|_| ())
            .map_err(|error| error.to_string())
    }

    pub fn change_membership(&self, members: Vec<NodeId>) -> Result<(), String> {
        let members = members.into_iter().collect::<BTreeSet<_>>();
        self.runtime
            .block_on(async {
                tokio::time::timeout(
                    Duration::from_secs(20),
                    self.raft.change_membership(members, false),
                )
                .await
            })
            .map_err(|_| "membership change timed out".to_string())?
            .map(|_| ())
            .map_err(|error| error.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::{Ipv6Addr, TcpListener, TcpStream};
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::thread::JoinHandle;
    use std::time::{Instant, SystemTime, UNIX_EPOCH};

    fn temp_dir(label: &str) -> std::path::PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        std::env::temp_dir().join(format!(
            "stayconnect-raft-{label}-{}-{nonce}",
            std::process::id()
        ))
    }

    fn register_request(actor_seed: &[u8; 32], nonce: &[u8; 16]) -> Vec<u8> {
        let actor = sccore::crypto::ed_pub(&actor_seed);
        let mut body = sccore::binfmt::Writer::new();
        body.fixed(&[2; 32]).fixed(&[3; 32]).u8(1).bytes(nonce);
        let body = body.into_vec();
        let message = sccore::wire::actor_message(sccore::wire::tx::REGISTER, &actor, &body);
        let signature = sccore::crypto::ed_sign(&actor_seed, &message);
        let mut request = sccore::binfmt::Writer::new();
        request
            .u8(sccore::wire::tx::REGISTER as u32)
            .fixed(&actor)
            .bytes(&body)
            .fixed(&signature)
            .bytes(&[]);
        request.into_vec()
    }

    fn start_rpc_listener(
        listener: TcpListener,
        raft: Arc<ServerRaft>,
    ) -> (Arc<AtomicBool>, JoinHandle<()>) {
        listener.set_nonblocking(true).unwrap();
        let stopping = Arc::new(AtomicBool::new(false));
        let thread_stopping = Arc::clone(&stopping);
        let thread = std::thread::spawn(move || {
            while !thread_stopping.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((stream, _)) => serve_raft_rpc(stream, &raft),
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                        std::thread::sleep(std::time::Duration::from_millis(5));
                    }
                    Err(error) if error.kind() == std::io::ErrorKind::Interrupted => {}
                    Err(_) => break,
                }
            }
        });
        (stopping, thread)
    }

    fn serve_raft_rpc(mut stream: TcpStream, raft: &ServerRaft) {
        let Ok(reader_stream) = stream.try_clone() else {
            return;
        };
        let mut reader = BufReader::new(reader_stream);
        let mut request_line = String::new();
        if reader.read_line(&mut request_line).is_err() {
            return;
        }
        let path = request_line
            .split_whitespace()
            .nth(1)
            .unwrap_or("")
            .trim_start_matches("/raft/v1/");
        let mut length = 0usize;
        loop {
            let mut line = String::new();
            if reader.read_line(&mut line).is_err() || line.trim().is_empty() {
                break;
            }
            if let Some(value) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                length = value.trim().parse().unwrap_or(0);
            }
        }
        let mut body = vec![0; length];
        if reader.read_exact(&mut body).is_err() {
            return;
        }
        let Some((status, body)) = raft.rpc(path, &body) else {
            return;
        };
        let status_text = if (200..300).contains(&status) {
            "OK"
        } else {
            "Error"
        };
        let response = format!(
            "HTTP/1.1 {status} {status_text}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            body.len()
        );
        if stream.write_all(response.as_bytes()).is_ok() {
            let _ = stream.write_all(&body);
        }
    }

    fn wait_until(timeout: std::time::Duration, mut predicate: impl FnMut() -> bool) {
        let deadline = Instant::now() + timeout;
        while !predicate() {
            assert!(
                Instant::now() < deadline,
                "timed out waiting for Raft condition"
            );
            std::thread::sleep(std::time::Duration::from_millis(20));
        }
    }

    #[test]
    fn three_nodes_replicate_committed_ledger_and_promote_by_membership_change() {
        let seed = [7; 32];
        let node_seeds = [[17; 32], [18; 32], [19; 32]];
        let root = temp_dir("cluster");
        let _ = std::fs::create_dir_all(&root);
        let listeners = (0..3)
            .map(|_| TcpListener::bind((Ipv6Addr::LOCALHOST, 0)).unwrap())
            .collect::<Vec<_>>();
        let addresses = listeners
            .iter()
            .map(|listener| listener.local_addr().unwrap().to_string())
            .collect::<Vec<_>>();
        let ids = addresses
            .iter()
            .map(|address| node_id(address))
            .collect::<Vec<_>>();
        let rafts = addresses
            .iter()
            .enumerate()
            .map(|(index, address)| {
                Arc::new(
                    ServerRaft::open(
                        &root.join(index.to_string()),
                        ids[index],
                        address.clone(),
                        None,
                        node_seeds[index],
                        if index == 0 {
                            BTreeMap::new()
                        } else {
                            [(ids[0], sccore::crypto::ed_pub(&node_seeds[0]))]
                                .into_iter()
                                .collect()
                        },
                        index == 0,
                    )
                    .unwrap(),
                )
            })
            .collect::<Vec<_>>();
        let mut listeners = listeners
            .into_iter()
            .zip(rafts.iter().cloned())
            .map(|(listener, raft)| start_rpc_listener(listener, raft))
            .collect::<Vec<_>>();

        wait_until(std::time::Duration::from_secs(8), || {
            rafts[0].leader_id() == Some(ids[0])
        });
        rafts[0]
            .add_learner(
                ids[1],
                addresses[1].clone(),
                sccore::crypto::ed_pub(&node_seeds[1]),
            )
            .unwrap();
        rafts[0]
            .add_learner(
                ids[2],
                addresses[2].clone(),
                sccore::crypto::ed_pub(&node_seeds[2]),
            )
            .unwrap();
        rafts[0].change_membership(ids.clone()).unwrap();
        let untrusted_id = u64::MAX;
        let untrusted_seed = [99; 32];
        let body = b"{}";
        let mut signed_message = untrusted_id.to_be_bytes().to_vec();
        signed_message.extend_from_slice(body);
        let mut forged = untrusted_id.to_be_bytes().to_vec();
        forged.extend_from_slice(&sccore::crypto::ed_sign(&untrusted_seed, &signed_message));
        forged.extend_from_slice(body);
        assert_eq!(rafts[0].rpc("vote", &forged).unwrap().0, 401);

        let admin_seed = [9; 32];
        let admin_key_hex = sccore::binfmt::to_hex(&sccore::crypto::ed_pub(&admin_seed));
        let cluster_urls = addresses
            .iter()
            .map(|address| format!("http://{address}"))
            .collect();
        let store = std::sync::Mutex::new(crate::Store {
            eng: sccore::Engine::new(seed, admin_key_hex.clone()),
            seed,
            admin_key_hex,
            bootstrap_urls: cluster_urls,
            rows: Vec::new(),
            ledger_path: root.join("scserver-ledger.bin"),
            p2p: crate::p2p::P2pDb::open(
                &root.join("p2p"),
                None,
                addresses[0].parse::<SocketAddr>().unwrap().port(),
                1000,
            )
            .unwrap(),
            raft: Arc::clone(&rafts[0]),
            socks: None,
        });
        let request = register_request(&admin_seed, &[4; 16]);
        let response = crate::submit_transaction(&request, &store);
        assert_eq!(response.code, 200);
        let row = response.body;
        for raft in &rafts {
            wait_until(std::time::Duration::from_secs(8), || {
                raft.committed_rows()
                    .is_ok_and(|rows| rows == [row.clone()])
            });
            assert_eq!(raft.committed_row_count().unwrap(), 1);
            assert_eq!(raft.committed_rows_from(1).unwrap(), vec![row.clone()]);
        }

        for _ in 0..2 {
            let (stopping, thread) = listeners.remove(1);
            stopping.store(true, Ordering::Relaxed);
            thread.join().unwrap();
        }
        let no_quorum_request = register_request(&[10; 32], &[5; 16]);
        let response = crate::submit_transaction(&no_quorum_request, &store);
        assert_eq!(response.code, 503);
        assert_eq!(rafts[0].committed_rows().unwrap(), vec![row.clone()]);
        let (stopping, thread) = listeners.remove(0);
        stopping.store(true, Ordering::Relaxed);
        thread.join().unwrap();
        drop(store);
        drop(rafts);
        let restarted = ServerRaft::open(
            &root.join("0"),
            ids[0],
            addresses[0].clone(),
            None,
            node_seeds[0],
            BTreeMap::new(),
            false,
        )
        .unwrap();
        assert_eq!(restarted.committed_rows().unwrap(), vec![row]);
        drop(restarted);
        std::fs::remove_dir_all(root).unwrap();
    }
}
