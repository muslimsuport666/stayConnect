//! Распределённое хранение: нарезка таблицы на части, манифест и слияние.
//!
//! Части режутся по хешу: запись попадает в часть по первым байтам своего
//! хеша, поэтому поиск в наборе частей даёт тот же ответ, что и в целой
//! таблице. Каждая часть — самодостаточный файл того же формата, её можно
//! держать на своём узле и отдавать по сети.

use std::fs;
use std::path::{Path, PathBuf};

use crate::format::{Kind, Stats};
use crate::table::{Table, TableView};
use crate::{Error, Result};

/// Описание одной части таблицы.
#[derive(Clone, Debug)]
pub struct ShardInfo {
    /// Имя файла части.
    pub file: String,
    /// Сколько записей в части.
    pub entries: u64,
    /// Размер файла части.
    pub bytes: u64,
    /// SHA-256 файла части — для проверки при передаче.
    pub sha256: String,
}

/// Манифест набора частей.
#[derive(Clone, Debug)]
pub struct Manifest {
    /// Версия манифеста.
    pub version: u32,
    /// Когда создан (unix-секунды).
    pub created_unix: u64,
    /// Всего записей во всех частях.
    pub total_entries: u64,
    /// Части по алфавиту.
    pub shards: Vec<ShardInfo>,
}

impl Manifest {
    /// Разобрать манифест из JSON.
    pub fn from_json(text: &str) -> Result<Manifest> {
        let v: serde_json::Value = serde_json::from_str(text)?;
        let shards = v
            .get("shards")
            .and_then(|s| s.as_array())
            .map(|arr| {
                arr.iter()
                    .filter_map(|s| {
                        Some(ShardInfo {
                            file: s.get("file")?.as_str()?.to_string(),
                            entries: s.get("entries")?.as_u64()?,
                            bytes: s.get("bytes")?.as_u64().unwrap_or(0),
                            sha256: s
                                .get("sha256")
                                .and_then(|h| h.as_str())
                                .unwrap_or_default()
                                .to_string(),
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();
        Ok(Manifest {
            version: v.get("version").and_then(|x| x.as_u64()).unwrap_or(1) as u32,
            created_unix: v.get("created_unix").and_then(|x| x.as_u64()).unwrap_or(0),
            total_entries: v
                .get("total_entries")
                .and_then(|x| x.as_u64())
                .unwrap_or(0),
            shards,
        })
    }

    /// Разобрать манифест из файла.
    pub fn read(path: &Path) -> Result<Manifest> {
        let text = fs::read_to_string(path)
            .map_err(|e| Error::Invalid(format!("не прочитать манифест {}: {e}", path.display())))?;
        Manifest::from_json(&text)
    }

    /// Собрать манифест в JSON.
    pub fn to_json(&self) -> String {
        let shards: Vec<serde_json::Value> = self
            .shards
            .iter()
            .map(|s| {
                serde_json::json!({
                    "file": s.file,
                    "entries": s.entries,
                    "bytes": s.bytes,
                    "sha256": s.sha256,
                })
            })
            .collect();
        let v = serde_json::json!({
            "version": self.version,
            "created_unix": self.created_unix,
            "total_entries": self.total_entries,
            "shards": shards,
        });
        serde_json::to_string_pretty(&v).unwrap_or_default()
    }
}

/// Нарезать таблицу на count частей по хешу.
pub fn shard(src: &Path, out_dir: &Path, count: usize) -> Result<Vec<ShardInfo>> {
    if count == 0 {
        return Err(Error::Invalid("число частей должно быть больше нуля".into()));
    }
    fs::create_dir_all(out_dir)?;
    // Убираем части от прошлого нарезки: иначе в набор попадут старые файлы.
    for old in fs::read_dir(out_dir)? {
        let old = old?;
        let path = old.path();
        let is_part = path
            .file_name()
            .and_then(|n| n.to_str())
            .map(|n| n.starts_with("part-") && n.ends_with(".rbt"))
            .unwrap_or(false);
        if is_part {
            fs::remove_file(path)?;
        }
    }
    let view = TableView::open(src)?;
    let mut parts: Vec<Vec<(Kind, String)>> = vec![Vec::new(); count];
    for hit in view.hits() {
        let hit = hit?;
        let idx = shard_index(&hit.hash, count);
        parts[idx].push((hit.kind, hit.value));
    }
    let mut infos = Vec::new();
    for (i, part) in parts.iter().enumerate() {
        let name = format!("part-{i:02}.rbt");
        let path = out_dir.join(&name);
        if path.exists() {
            fs::remove_file(&path)?;
        }
        let mut table = Table::create(&path)?;
        for (kind, value) in part {
            table.add(*kind, value)?;
        }
        table.commit()?;
        infos.push(ShardInfo {
            file: name,
            entries: part.len() as u64,
            bytes: fs::metadata(&path)?.len(),
            sha256: file_sha256(&path)?,
        });
    }
    Ok(infos)
}

/// Номер части для хеша.
fn shard_index(hash: &[u8; 32], count: usize) -> usize {
    let mut head = [0u8; 8];
    head.copy_from_slice(&hash[0..8]);
    (u64::from_le_bytes(head) % count as u64) as usize
}

/// Собрать манифест по частям в каталоге.
pub fn manifest(dir: &Path) -> Result<Manifest> {
    let mut shards = Vec::new();
    let mut total = 0u64;
    for path in shard_files(dir)? {
        let bytes = fs::metadata(&path)?.len();
        let entries = TableView::open(&path)?.stats().entries;
        total += entries;
        shards.push(ShardInfo {
            file: path
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default(),
            entries,
            bytes,
            sha256: file_sha256(&path)?,
        });
    }
    Ok(Manifest {
        version: 1,
        created_unix: std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0),
        total_entries: total,
        shards,
    })
}

/// Слить части в одну таблицу.
pub fn merge(dir: &Path, out: &Path) -> Result<Stats> {
    if out.exists() {
        fs::remove_file(out)?;
    }
    let mut table = Table::create(out)?;
    for path in shard_files(dir)? {
        let view = TableView::open(&path)?;
        for hit in view.hits() {
            let hit = hit?;
            table.add(hit.kind, &hit.value)?;
        }
    }
    table.commit()
}

/// Найти значение в наборе частей.
pub fn lookup_shards(dir: &Path, hash: &[u8; 32]) -> Result<Option<crate::table::Hit>> {
    for path in shard_files(dir)? {
        let view = TableView::open(&path)?;
        if let Some(hit) = view.lookup_hash(hash)? {
            return Ok(Some(hit));
        }
    }
    Ok(None)
}

/// Файлы частей в каталоге по алфавиту.
pub fn shard_files(dir: &Path) -> Result<Vec<PathBuf>> {
    let mut out = Vec::new();
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) == Some("rbt") {
            out.push(path);
        }
    }
    out.sort();
    Ok(out)
}

/// SHA-256 файла — для манифеста.
pub fn file_sha256(path: &Path) -> Result<String> {
    use std::io::Read;
    let mut f = fs::File::open(path)?;
    let mut hasher = <sha2::Sha256 as sha2::Digest>::new();
    let mut buf = vec![0u8; 64 * 1024];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        sha2::Digest::update(&mut hasher, &buf[..n]);
    }
    Ok(hex::encode(sha2::Digest::finalize(hasher)))
}
