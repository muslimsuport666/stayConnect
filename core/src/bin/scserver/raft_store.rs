use std::collections::BTreeMap;
use std::error::Error;
use std::fmt::Debug;
use std::io::Cursor;
use std::ops::RangeBounds;
use std::path::Path;
use std::sync::Arc;

use openraft::storage::{LogState, Snapshot};
use openraft::{
    BasicNode, Entry, EntryPayload, LogId, OptionalSend, RaftLogId, RaftLogReader,
    RaftSnapshotBuilder, RaftStorage, RaftTypeConfig, SnapshotMeta, StorageError, StorageIOError,
    StoredMembership, Vote,
};
use redb::{Database, ReadableDatabase, ReadableTable, ReadableTableMetadata, TableDefinition};
use serde::{Deserialize, Serialize};
use tokio::sync::RwLock;

pub use openraft_sledstore::{ExampleRequest, ExampleResponse};

openraft::declare_raft_types!(
    pub TypeConfig:
        D = ExampleRequest,
        R = ExampleResponse,
);

type NodeId = u64;
type StorageResult<T> = Result<T, StorageError<NodeId>>;

const STORE: TableDefinition<&[u8], &[u8]> = TableDefinition::new("raft_store");
const LOGS: TableDefinition<&[u8], &[u8]> = TableDefinition::new("raft_logs");
const STATE: TableDefinition<&[u8], &[u8]> = TableDefinition::new("raft_state");
const DATA: TableDefinition<&[u8], &[u8]> = TableDefinition::new("raft_data");

#[derive(Serialize, Deserialize)]
struct ExampleSnapshot {
    meta: SnapshotMeta<NodeId, BasicNode>,
    data: Vec<u8>,
}

#[derive(Serialize, Deserialize, Default)]
struct SerializableStateMachine {
    last_applied_log: Option<LogId<NodeId>>,
    last_membership: StoredMembership<NodeId, BasicNode>,
    data: BTreeMap<String, String>,
}

#[derive(Clone)]
pub struct ExampleStateMachine {
    db: Arc<Database>,
}

impl ExampleStateMachine {
    fn get_last_applied_log(&self) -> StorageResult<Option<LogId<NodeId>>> {
        decode_value(&self.db, STATE, b"last_applied_log")
    }

    fn get_last_membership(&self) -> StorageResult<StoredMembership<NodeId, BasicNode>> {
        Ok(decode_value(&self.db, STATE, b"last_membership")?.unwrap_or_default())
    }

    pub fn get_all(&self) -> StorageResult<Vec<String>> {
        let txn = self.db.begin_read().map_err(read_state_err)?;
        let table = txn.open_table(DATA).map_err(read_state_err)?;
        let mut values = Vec::new();
        for item in table.iter().map_err(read_state_err)? {
            let (_, value) = item.map_err(read_state_err)?;
            values.push(
                String::from_utf8(value.value().to_vec())
                    .map_err(|error| StorageIOError::read_state_machine(&error))?,
            );
        }
        Ok(values)
    }

    pub fn get_from_sequence(&self, sequence: u64) -> StorageResult<Vec<String>> {
        let txn = self.db.begin_read().map_err(read_state_err)?;
        let table = txn.open_table(DATA).map_err(read_state_err)?;
        let start = format!("ledger/{sequence:020}");
        let mut values = Vec::new();
        for item in table.range(start.as_bytes()..).map_err(read_state_err)? {
            let (_, value) = item.map_err(read_state_err)?;
            values.push(
                String::from_utf8(value.value().to_vec())
                    .map_err(|error| StorageIOError::read_state_machine(&error))?,
            );
        }
        Ok(values)
    }

    pub fn row_count(&self) -> StorageResult<u64> {
        let txn = self.db.begin_read().map_err(read_state_err)?;
        let table = txn.open_table(DATA).map_err(read_state_err)?;
        Ok(table.len().map_err(read_state_err)?)
    }
}

pub struct RedbStore {
    db: Arc<Database>,
    pub state_machine: RwLock<ExampleStateMachine>,
}

impl RedbStore {
    pub fn open(path: &Path) -> Result<Arc<Self>, Box<dyn Error>> {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let db = Arc::new(if path.exists() {
            Database::open(path)?
        } else {
            Database::create(path)?
        });
        let write = db.begin_write()?;
        write.open_table(STORE)?;
        write.open_table(LOGS)?;
        write.open_table(STATE)?;
        write.open_table(DATA)?;
        write.commit()?;
        let state_machine = RwLock::new(ExampleStateMachine {
            db: Arc::clone(&db),
        });
        Ok(Arc::new(Self { db, state_machine }))
    }

    fn last_purged(&self) -> StorageResult<Option<LogId<NodeId>>> {
        decode_value(&self.db, STORE, b"last_purged_log_id")
    }

    fn set_vote(&self, vote: &Vote<NodeId>) -> StorageResult<()> {
        encode_value(&self.db, STORE, b"vote", vote)
            .map_err(|error| StorageIOError::write_vote(&error).into())
    }

    fn get_vote(&self) -> StorageResult<Option<Vote<NodeId>>> {
        decode_value(&self.db, STORE, b"vote")
    }

    fn load_snapshot(&self) -> StorageResult<Option<ExampleSnapshot>> {
        decode_value(&self.db, STORE, b"snapshot")
    }

    fn set_current_snapshot(&self, snapshot: &ExampleSnapshot) -> StorageResult<()> {
        encode_value(&self.db, STORE, b"snapshot", snapshot).map_err(|error| {
            StorageIOError::write_snapshot(Some(snapshot.meta.signature()), &error).into()
        })
    }

    fn next_snapshot_index(&self) -> StorageResult<u64> {
        let write = self.db.begin_write().map_err(write_err)?;
        let next = {
            let mut table = write.open_table(STORE).map_err(write_err)?;
            let current = table
                .get(b"snapshot_index".as_slice())
                .map_err(write_err)?
                .map(|value| serde_json::from_slice::<u64>(value.value()))
                .transpose()
                .map_err(read_err)?
                .unwrap_or(0);
            let next = current.saturating_add(1);
            table
                .insert(
                    b"snapshot_index".as_slice(),
                    serde_json::to_vec(&next)
                        .map_err(|error| StorageIOError::write(&error))?
                        .as_slice(),
                )
                .map_err(write_err)?;
            next
        };
        write.commit().map_err(write_err)?;
        Ok(next)
    }
}

fn read_err<E: Error + 'static>(error: E) -> StorageIOError<NodeId> {
    StorageIOError::read(&error)
}

fn write_err<E: Error + 'static>(error: E) -> StorageIOError<NodeId> {
    StorageIOError::write(&error)
}

fn read_state_err<E: Error + 'static>(error: E) -> StorageIOError<NodeId> {
    StorageIOError::read_state_machine(&error)
}

fn encode_value<T: Serialize>(
    db: &Database,
    definition: TableDefinition<&[u8], &[u8]>,
    key: &[u8],
    value: &T,
) -> StorageResult<()> {
    let bytes = serde_json::to_vec(value).map_err(write_err)?;
    let write = db.begin_write().map_err(write_err)?;
    {
        let mut table = write.open_table(definition).map_err(write_err)?;
        table.insert(key, bytes.as_slice()).map_err(write_err)?;
    }
    write.commit().map_err(write_err)?;
    Ok(())
}

fn decode_value<T: for<'de> Deserialize<'de>>(
    db: &Database,
    definition: TableDefinition<&[u8], &[u8]>,
    key: &[u8],
) -> StorageResult<Option<T>> {
    let read = db.begin_read().map_err(read_err)?;
    let table = read.open_table(definition).map_err(read_err)?;
    let Some(value) = table.get(key).map_err(read_err)? else {
        return Ok(None);
    };
    serde_json::from_slice(value.value())
        .map(Some)
        .map_err(|error| StorageIOError::read(&error).into())
}

fn id_to_bin(id: u64) -> [u8; 8] {
    id.to_be_bytes()
}

impl RaftLogReader<TypeConfig> for Arc<RedbStore> {
    async fn try_get_log_entries<RB: RangeBounds<u64> + Clone + Debug + OptionalSend>(
        &mut self,
        range: RB,
    ) -> StorageResult<Vec<Entry<TypeConfig>>> {
        let start = match range.start_bound() {
            std::ops::Bound::Included(index) => id_to_bin(*index),
            std::ops::Bound::Excluded(index) => id_to_bin(index.saturating_add(1)),
            std::ops::Bound::Unbounded => id_to_bin(0),
        };
        let read = self.db.begin_read().map_err(read_err)?;
        let table = read.open_table(LOGS).map_err(read_logs_err)?;
        let mut entries = Vec::new();
        for item in table.range(start.as_slice()..).map_err(read_logs_err)? {
            let (key, value) = item.map_err(read_logs_err)?;
            let index = u64::from_be_bytes(key.value().try_into().map_err(|_| {
                StorageIOError::read_logs(&std::io::Error::other("invalid log key"))
            })?);
            if !range.contains(&index) {
                break;
            }
            let entry = serde_json::from_slice(value.value())
                .map_err(|error| StorageIOError::read_logs(&error))?;
            entries.push(entry);
        }
        Ok(entries)
    }
}

fn read_logs_err<E: Error + 'static>(error: E) -> StorageIOError<NodeId> {
    StorageIOError::read_logs(&error)
}

fn write_logs_err<E: Error + 'static>(error: E) -> StorageIOError<NodeId> {
    StorageIOError::write_logs(&error)
}

impl RaftSnapshotBuilder<TypeConfig> for Arc<RedbStore> {
    async fn build_snapshot(&mut self) -> StorageResult<Snapshot<TypeConfig>> {
        let state = {
            let state_machine = self.state_machine.read().await;
            let applied = state_machine.get_last_applied_log()?;
            let membership = state_machine.get_last_membership()?;
            let mut data = BTreeMap::new();
            let read = self.db.begin_read().map_err(read_state_err)?;
            let table = read.open_table(DATA).map_err(read_state_err)?;
            for item in table.iter().map_err(read_state_err)? {
                let (key, value) = item.map_err(read_state_err)?;
                let key = String::from_utf8(key.value().to_vec())
                    .map_err(|error| StorageIOError::read_state_machine(&error))?;
                let value = String::from_utf8(value.value().to_vec())
                    .map_err(|error| StorageIOError::read_state_machine(&error))?;
                data.insert(key, value);
            }
            SerializableStateMachine {
                last_applied_log: applied,
                last_membership: membership,
                data,
            }
        };
        let serialized = serde_json::to_vec(&state)
            .map_err(|error| StorageIOError::read_state_machine(&error))?;
        let snapshot_index = self.next_snapshot_index()?;
        let snapshot_id = state.last_applied_log.map_or_else(
            || format!("--{snapshot_index}"),
            |last| format!("{}-{}-{snapshot_index}", last.leader_id, last.index),
        );
        let meta = SnapshotMeta {
            last_log_id: state.last_applied_log,
            last_membership: state.last_membership,
            snapshot_id,
        };
        self.set_current_snapshot(&ExampleSnapshot {
            meta: meta.clone(),
            data: serialized.clone(),
        })?;
        Ok(Snapshot {
            meta,
            snapshot: Box::new(Cursor::new(serialized)),
        })
    }
}

impl RaftStorage<TypeConfig> for Arc<RedbStore> {
    type LogReader = Self;
    type SnapshotBuilder = Self;

    async fn get_log_state(&mut self) -> StorageResult<LogState<TypeConfig>> {
        let last_purged = self.last_purged()?;
        let read = self.db.begin_read().map_err(read_logs_err)?;
        let table = read.open_table(LOGS).map_err(read_logs_err)?;
        let mut last_log_id = None;
        for item in table.iter().map_err(read_logs_err)? {
            let (_, value) = item.map_err(read_logs_err)?;
            let entry: Entry<TypeConfig> = serde_json::from_slice(value.value())
                .map_err(|error| StorageIOError::read_logs(&error))?;
            last_log_id = Some(*entry.get_log_id());
        }
        let last_log_id = std::cmp::max(last_log_id, last_purged);
        Ok(LogState {
            last_purged_log_id: last_purged,
            last_log_id,
        })
    }

    async fn save_vote(&mut self, vote: &Vote<NodeId>) -> StorageResult<()> {
        self.set_vote(vote)
    }

    async fn read_vote(&mut self) -> StorageResult<Option<Vote<NodeId>>> {
        self.get_vote()
    }

    async fn get_log_reader(&mut self) -> Self::LogReader {
        Arc::clone(self)
    }

    async fn append_to_log<I>(&mut self, entries: I) -> StorageResult<()>
    where
        I: IntoIterator<Item = Entry<TypeConfig>> + OptionalSend,
    {
        let write = self.db.begin_write().map_err(write_logs_err)?;
        {
            let mut table = write.open_table(LOGS).map_err(write_logs_err)?;
            for entry in entries {
                let key = id_to_bin(entry.log_id.index);
                let value = serde_json::to_vec(&entry).map_err(write_logs_err)?;
                table
                    .insert(key.as_slice(), value.as_slice())
                    .map_err(write_logs_err)?;
            }
        }
        write.commit().map_err(write_logs_err)?;
        Ok(())
    }

    async fn delete_conflict_logs_since(&mut self, log_id: LogId<NodeId>) -> StorageResult<()> {
        let start = id_to_bin(log_id.index);
        let write = self.db.begin_write().map_err(write_logs_err)?;
        {
            let mut table = write.open_table(LOGS).map_err(write_logs_err)?;
            let range = table.range(start.as_slice()..).map_err(write_logs_err)?;
            let mut keys = Vec::new();
            for item in range {
                let (key, _) = item.map_err(write_logs_err)?;
                keys.push(key.value().to_vec());
            }
            for key in keys {
                table.remove(key.as_slice()).map_err(write_logs_err)?;
            }
        }
        write.commit().map_err(write_logs_err)?;
        Ok(())
    }

    async fn purge_logs_upto(&mut self, log_id: LogId<NodeId>) -> StorageResult<()> {
        let end = id_to_bin(log_id.index);
        let write = self.db.begin_write().map_err(write_logs_err)?;
        {
            let mut store = write.open_table(STORE).map_err(write_logs_err)?;
            let serialized = serde_json::to_vec(&log_id).map_err(write_logs_err)?;
            store
                .insert(b"last_purged_log_id".as_slice(), serialized.as_slice())
                .map_err(write_logs_err)?;
            let mut logs = write.open_table(LOGS).map_err(write_logs_err)?;
            let range = logs.range(..=end.as_slice()).map_err(write_logs_err)?;
            let mut keys = Vec::new();
            for item in range {
                let (key, _) = item.map_err(write_logs_err)?;
                keys.push(key.value().to_vec());
            }
            for key in keys {
                logs.remove(key.as_slice()).map_err(write_logs_err)?;
            }
        }
        write.commit().map_err(write_logs_err)?;
        Ok(())
    }

    async fn last_applied_state(
        &mut self,
    ) -> StorageResult<(Option<LogId<NodeId>>, StoredMembership<NodeId, BasicNode>)> {
        let state_machine = self.state_machine.read().await;
        Ok((
            state_machine.get_last_applied_log()?,
            state_machine.get_last_membership()?,
        ))
    }

    async fn apply_to_state_machine(
        &mut self,
        entries: &[Entry<TypeConfig>],
    ) -> StorageResult<Vec<ExampleResponse>> {
        let _state_machine = self.state_machine.write().await;
        let write = self.db.begin_write().map_err(write_state_err)?;
        let results = {
            let mut state = write.open_table(STATE).map_err(write_state_err)?;
            let mut data = write.open_table(DATA).map_err(write_state_err)?;
            let mut results = Vec::with_capacity(entries.len());
            for entry in entries {
                let applied = serde_json::to_vec(&Some(entry.log_id)).map_err(write_state_err)?;
                state
                    .insert(b"last_applied_log".as_slice(), applied.as_slice())
                    .map_err(write_state_err)?;
                match &entry.payload {
                    EntryPayload::Blank => results.push(ExampleResponse { value: None }),
                    EntryPayload::Normal(ExampleRequest::Set { key, value }) => {
                        data.insert(key.as_bytes(), value.as_bytes())
                            .map_err(write_state_err)?;
                        results.push(ExampleResponse {
                            value: Some(value.clone()),
                        });
                    }
                    EntryPayload::Membership(membership) => {
                        let stored = StoredMembership::new(Some(entry.log_id), membership.clone());
                        let serialized = serde_json::to_vec(&stored).map_err(write_state_err)?;
                        state
                            .insert(b"last_membership".as_slice(), serialized.as_slice())
                            .map_err(write_state_err)?;
                        results.push(ExampleResponse { value: None });
                    }
                }
            }
            results
        };
        write.commit().map_err(write_state_err)?;
        Ok(results)
    }

    async fn get_snapshot_builder(&mut self) -> Self::SnapshotBuilder {
        Arc::clone(self)
    }

    async fn begin_receiving_snapshot(
        &mut self,
    ) -> StorageResult<Box<<TypeConfig as RaftTypeConfig>::SnapshotData>> {
        Ok(Box::new(Cursor::new(Vec::new())))
    }

    async fn install_snapshot(
        &mut self,
        meta: &SnapshotMeta<NodeId, BasicNode>,
        snapshot: Box<<TypeConfig as RaftTypeConfig>::SnapshotData>,
    ) -> StorageResult<()> {
        let serialized_snapshot = snapshot.into_inner();
        let state: SerializableStateMachine = serde_json::from_slice(&serialized_snapshot)
            .map_err(|error| StorageIOError::read_snapshot(Some(meta.signature()), &error))?;
        let _state_machine = self.state_machine.write().await;
        let write = self.db.begin_write().map_err(write_state_err)?;
        {
            let mut data = write.open_table(DATA).map_err(write_state_err)?;
            let mut keys = Vec::new();
            for item in data.iter().map_err(write_state_err)? {
                let (key, _) = item.map_err(write_state_err)?;
                keys.push(key.value().to_vec());
            }
            for key in keys {
                data.remove(key.as_slice()).map_err(write_state_err)?;
            }
            for (key, value) in &state.data {
                data.insert(key.as_bytes(), value.as_bytes())
                    .map_err(write_state_err)?;
            }
            let mut state_table = write.open_table(STATE).map_err(write_state_err)?;
            let applied = serde_json::to_vec(&state.last_applied_log).map_err(write_state_err)?;
            state_table
                .insert(b"last_applied_log".as_slice(), applied.as_slice())
                .map_err(write_state_err)?;
            let membership = serde_json::to_vec(&state.last_membership).map_err(write_state_err)?;
            state_table
                .insert(b"last_membership".as_slice(), membership.as_slice())
                .map_err(write_state_err)?;
            let snapshot = ExampleSnapshot {
                meta: meta.clone(),
                data: serialized_snapshot,
            };
            let snapshot_bytes = serde_json::to_vec(&snapshot).map_err(write_state_err)?;
            let mut store = write.open_table(STORE).map_err(write_state_err)?;
            store
                .insert(b"snapshot".as_slice(), snapshot_bytes.as_slice())
                .map_err(write_state_err)?;
        }
        write.commit().map_err(write_state_err)?;
        Ok(())
    }

    async fn get_current_snapshot(&mut self) -> StorageResult<Option<Snapshot<TypeConfig>>> {
        let Some(snapshot) = self.load_snapshot()? else {
            return Ok(None);
        };
        Ok(Some(Snapshot {
            meta: snapshot.meta,
            snapshot: Box::new(Cursor::new(snapshot.data)),
        }))
    }
}

fn write_state_err<E: Error + 'static>(error: E) -> StorageIOError<NodeId> {
    StorageIOError::write_state_machine(&error)
}

#[cfg(test)]
mod tests {
    use super::*;
    use openraft::CommittedLeaderId;

    #[test]
    fn redb_snapshot_and_state_machine_survive_reopen() {
        let directory = std::env::temp_dir().join(format!(
            "stayconnect-redb-store-{}-{}",
            std::process::id(),
            crate::p2p::now_ms()
        ));
        let path = directory.join("raft.redb");
        let store = RedbStore::open(&path).unwrap();
        let last_applied_log = LogId::new(CommittedLeaderId::new(1, 1), 1);
        let state = SerializableStateMachine {
            last_applied_log: Some(last_applied_log),
            last_membership: StoredMembership::default(),
            data: [("ledger/1".to_string(), "committed-row".to_string())]
                .into_iter()
                .collect(),
        };
        let snapshot_data = serde_json::to_vec(&state).unwrap();
        let meta = SnapshotMeta {
            last_log_id: Some(last_applied_log),
            last_membership: StoredMembership::default(),
            snapshot_id: "initial".to_string(),
        };
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let mut storage = Arc::clone(&store);
        runtime
            .block_on(async {
                storage
                    .install_snapshot(&meta, Box::new(Cursor::new(snapshot_data)))
                    .await
            })
            .unwrap();
        assert_eq!(
            runtime
                .block_on(async { store.state_machine.read().await.get_all() })
                .unwrap(),
            vec!["committed-row"]
        );

        let snapshot = runtime
            .block_on(async {
                let mut builder = Arc::clone(&store);
                builder.build_snapshot().await
            })
            .unwrap();
        let snapshot_state: SerializableStateMachine =
            serde_json::from_slice(&(*snapshot.snapshot).clone().into_inner()).unwrap();
        assert_eq!(snapshot_state.data["ledger/1"], "committed-row");

        drop(storage);
        drop(store);
        let reopened = RedbStore::open(&path).unwrap();
        assert_eq!(
            runtime
                .block_on(async { reopened.state_machine.read().await.get_all() })
                .unwrap(),
            vec!["committed-row"]
        );
        assert_eq!(
            runtime
                .block_on(async { reopened.state_machine.read().await.row_count() })
                .unwrap(),
            1
        );
        assert_eq!(
            runtime
                .block_on(async { reopened.state_machine.read().await.get_from_sequence(1) })
                .unwrap(),
            vec!["committed-row"]
        );
        std::fs::remove_dir_all(directory).unwrap();
    }
}
