//! Чтение и запись радужной таблицы.
//!
//! Файл: [заголовок 128 Б][индекс N x 48 Б][блоб строк]. Индекс отсортирован
//! по хешу, поэтому поиск — бинарный, без чтения блоба. В блобе лежат сами
//! строки (MAC, название, пароль, кто отправил); индекс ведёт по хешу MAC и
//! по хешу пароля.
//!
//! Строки дописываются в конец блоками по 64 КиБ, каждый блок сжимается
//! deflate и хранит CRC32.

use std::collections::HashSet;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use memmap2::Mmap;

use crate::codec;
use crate::format::{
    BlockHeader, Header, IndexEntry, Stats, BLOCK_HEADER_LEN, CODEC_DEFLATE, CODEC_RAW,
    DEFAULT_INDEX_CAP, ENTRY_LEN, HEADER_LEN,
};
use crate::row::Row;
use crate::{Error, Result};

/// Что получилось при добавлении строки в таблицу.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AddOutcome {
    /// Строка добавлена (таких хешей раньше не было).
    Added,
    /// Всё, что в строке, уже есть в таблице — строка пропущена.
    Duplicate,
}

/// Найденная строка.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Hit {
    /// Сама строка.
    pub row: Row,
    /// Хеш, по которому нашли.
    pub hash: [u8; 32],
}

/// Запись индекса, ещё не записанная в блок.
#[derive(Clone, Copy, Debug)]
struct PendingEntry {
    hash: [u8; 32],
    in_off: u32,
    len: u32,
}

/// Таблица на запись: пополнение новыми строками.
pub struct Table {
    path: PathBuf,
    file: File,
    header: Header,
    index: Vec<IndexEntry>,
    pending: Vec<u8>,
    pending_entries: Vec<PendingEntry>,
    pending_hashes: HashSet<[u8; 32]>,
    blob_end: u64,
    raw_bytes: u64,
    comp_bytes: u64,
    pw_count: u32,
    mac_count: u32,
    row_count: u32,
}

impl Table {
    /// Создать новую пустую таблицу.
    pub fn create(path: impl AsRef<Path>) -> Result<Table> {
        let path = path.as_ref().to_path_buf();
        if let Some(dir) = path.parent() {
            if !dir.as_os_str().is_empty() {
                fs::create_dir_all(dir)?;
            }
        }
        let mut file = OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .open(&path)?;
        // В таблице лежат пароли в открытом виде — файл только для владельца.
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
        }
        let header = Header::empty(random_u64(), unix_now());
        file.set_len(HEADER_LEN as u64 + header.index_cap)?;
        file.seek(SeekFrom::Start(0))?;
        file.write_all(&header.encode())?;
        file.flush()?;
        Ok(Table {
            path,
            file,
            header,
            index: Vec::new(),
            pending: Vec::new(),
            pending_entries: Vec::new(),
            pending_hashes: HashSet::new(),
            blob_end: HEADER_LEN as u64 + header.index_cap,
            raw_bytes: 0,
            comp_bytes: 0,
            pw_count: 0,
            mac_count: 0,
            row_count: 0,
        })
    }

    /// Открыть существующую таблицу для пополнения.
    pub fn open(path: impl AsRef<Path>) -> Result<Table> {
        let path = path.as_ref().to_path_buf();
        let mut file = OpenOptions::new().read(true).write(true).open(&path)?;
        let mut head = [0u8; HEADER_LEN];
        file.read_exact(&mut head)?;
        let header = Header::decode(&head)?;
        let blob_off = header.index_off + header.index_cap;
        let file_len = file.metadata()?.len();
        if file_len < blob_off {
            return Err(Error::Format("файл короче, чем заявленный заголовком".into()));
        }
        let mut index = Vec::with_capacity(header.entry_count as usize);
        if header.index_len > 0 {
            file.seek(SeekFrom::Start(header.index_off))?;
            let mut buf = vec![0u8; header.index_len as usize];
            file.read_exact(&mut buf)?;
            for chunk in buf.chunks(ENTRY_LEN) {
                index.push(IndexEntry::decode(chunk));
            }
        }
        Ok(Table {
            path,
            file,
            header,
            index,
            pending: Vec::new(),
            pending_entries: Vec::new(),
            pending_hashes: HashSet::new(),
            blob_end: file_len,
            raw_bytes: header.raw_bytes,
            comp_bytes: header.comp_bytes,
            pw_count: header.pw_count,
            mac_count: header.mac_count,
            row_count: header.row_count,
        })
    }

    /// Открыть таблицу, если её нет — создать пустую.
    pub fn open_or_create(path: impl AsRef<Path>) -> Result<Table> {
        let path = path.as_ref();
        if path.exists() {
            Table::open(path)
        } else {
            Table::create(path)
        }
    }

    /// Добавить строку. Если и MAC, и пароль уже известны — строка пропускается.
    pub fn add_row(&mut self, row: &Row) -> Result<AddOutcome> {
        let mut new_keys: Vec<([u8; 32], bool)> = Vec::new();
        if let Some(k) = row.mac_key() {
            if self.index.binary_search_by(|e| e.hash.cmp(&k)).is_err() && self.pending_hashes.insert(k)
            {
                new_keys.push((k, true));
            }
        }
        if let Some(k) = row.password_key() {
            if self.index.binary_search_by(|e| e.hash.cmp(&k)).is_err()
                && self.pending_hashes.insert(k)
            {
                new_keys.push((k, false));
            }
        }
        if new_keys.is_empty() {
            return Ok(AddOutcome::Duplicate);
        }
        let bytes = row.encode()?;
        let in_off = self.pending.len() as u32;
        let len = bytes.len() as u32;
        self.pending.extend_from_slice(&bytes);
        for (k, is_mac) in new_keys {
            self.pending_entries.push(PendingEntry {
                hash: k,
                in_off,
                len,
            });
            if is_mac {
                self.mac_count += 1;
            } else {
                self.pw_count += 1;
            }
        }
        self.raw_bytes += bytes.len() as u64;
        self.row_count += 1;
        if self.pending.len() >= self.header.block_size as usize {
            self.flush_block()?;
        }
        Ok(AddOutcome::Added)
    }

    /// Добавить пакет строк. Возвращает, сколько строк стало новыми.
    pub fn add_batch(&mut self, rows: &[Row]) -> Result<u64> {
        let mut added = 0u64;
        for r in rows {
            if self.add_row(r)? == AddOutcome::Added {
                added += 1;
            }
        }
        Ok(added)
    }

    /// Записать накопленное и обновить индекс. Возвращает сводку.
    pub fn commit(&mut self) -> Result<Stats> {
        self.flush_block()?;
        let mut idx_bytes = self.serialize_index();
        let need = idx_bytes.len() as u64;
        if need > self.header.index_cap {
            // Файл пересобирается: блоки сдвигаются, индекс пишется заново.
            self.rewrite(need)?;
            idx_bytes = self.serialize_index();
        } else {
            self.file.seek(SeekFrom::Start(self.header.index_off))?;
            self.file.write_all(&idx_bytes)?;
        }
        self.header.entry_count = self.index.len() as u64;
        self.header.index_len = idx_bytes.len() as u64;
        self.header.index_crc = codec::crc32(&idx_bytes);
        self.header.raw_bytes = self.raw_bytes;
        self.header.comp_bytes = self.comp_bytes;
        self.header.pw_count = self.pw_count;
        self.header.mac_count = self.mac_count;
        self.header.row_count = self.row_count;
        self.header.updated_unix = unix_now();
        self.header.blob_len = self.blob_end - self.blob_off();
        self.file.seek(SeekFrom::Start(0))?;
        self.file.write_all(&self.header.encode())?;
        self.file.flush()?;
        Ok(self.stats())
    }

    /// Влить строки из другой таблицы: возвращает, сколько записей новых.
    ///
    /// Дубли отбрасываются по хешу, поэтому слияние идемпотентно и не зависит
    /// от порядка: две копии таблицы в итоге дают одну и ту же.
    pub fn merge_view(&mut self, view: &TableView) -> Result<u64> {
        let mut added = 0u64;
        for hit in view.hits() {
            let hit = hit?;
            if self.add_row(&hit.row)? == AddOutcome::Added {
                added += 1;
            }
        }
        Ok(added)
    }

    /// Сводка по таблице.
    pub fn stats(&self) -> Stats {
        Stats {
            entries: self.index.len() as u64,
            rows: self.row_count as u64,
            passwords: self.pw_count,
            macs: self.mac_count,
            raw_bytes: self.raw_bytes,
            comp_bytes: self.comp_bytes,
            blob_bytes: self.header.blob_len,
            index_bytes: self.header.index_len,
            file_bytes: self.file.metadata().map(|m| m.len()).unwrap_or(0),
        }
    }

    /// Смещение начала блоба в файле.
    fn blob_off(&self) -> u64 {
        self.header.index_off + self.header.index_cap
    }

    /// Записать накопленный блок: сжать, положить в конец файла, обновить индекс.
    fn flush_block(&mut self) -> Result<()> {
        if self.pending.is_empty() {
            return Ok(());
        }
        let raw = std::mem::take(&mut self.pending);
        let raw_len = raw.len() as u32;
        let crc = codec::crc32(&raw);
        let comp = codec::deflate(&raw);
        let (codec_id, data): (u32, Vec<u8>) = if comp.len() < raw.len() {
            (CODEC_DEFLATE, comp)
        } else {
            (CODEC_RAW, raw)
        };
        let block_off = self.blob_end;
        let head = BlockHeader {
            raw_len,
            comp_len: data.len() as u32,
            codec: codec_id,
            crc,
        };
        self.file.seek(SeekFrom::Start(block_off))?;
        self.file.write_all(&head.encode())?;
        self.file.write_all(&data)?;
        self.blob_end = block_off + BLOCK_HEADER_LEN as u64 + data.len() as u64;
        self.comp_bytes += data.len() as u64;
        for pe in self.pending_entries.drain(..) {
            let entry = IndexEntry {
                hash: pe.hash,
                block_off,
                in_off: pe.in_off,
                len: pe.len,
            };
            let pos = self
                .index
                .binary_search_by(|x| x.hash.cmp(&entry.hash))
                .unwrap_err();
            self.index.insert(pos, entry);
        }
        Ok(())
    }

    /// Пересобрать файл: индексу нужно больше места, чем зарезервировано.
    ///
    /// Блоб при этом сдвигается, поэтому ссылки на блоки в индексе тоже
    /// сдвигаются — иначе поиск пошёл бы не туда.
    fn rewrite(&mut self, need: u64) -> Result<()> {
        let new_cap = (need + need / 4).max(DEFAULT_INDEX_CAP).next_multiple_of(64 * 1024);
        let delta = new_cap - self.header.index_cap;
        let old_blob_off = self.blob_off();
        let blob = self.read_range(old_blob_off, self.blob_end)?;
        for e in self.index.iter_mut() {
            e.block_off += delta;
        }
        let idx_bytes = self.serialize_index();
        let tmp = self.path.with_extension("rbt.tmp");
        {
            let mut out = File::create(&tmp)?;
            out.set_len(HEADER_LEN as u64 + new_cap)?;
            out.write_all(&[0u8; HEADER_LEN])?;
            out.seek(SeekFrom::Start(HEADER_LEN as u64))?;
            out.write_all(&idx_bytes)?;
            out.seek(SeekFrom::Start(HEADER_LEN as u64 + new_cap))?;
            out.write_all(&blob)?;
            out.flush()?;
            out.sync_all()?;
        }
        fs::rename(&tmp, &self.path)?;
        self.file = OpenOptions::new().read(true).write(true).open(&self.path)?;
        self.header.index_cap = new_cap;
        self.blob_end = HEADER_LEN as u64 + new_cap + blob.len() as u64;
        Ok(())
    }

    /// Индекс в виде байтов.
    fn serialize_index(&self) -> Vec<u8> {
        let mut idx_bytes = Vec::with_capacity(self.index.len() * ENTRY_LEN);
        for e in &self.index {
            idx_bytes.extend_from_slice(&e.encode());
        }
        idx_bytes
    }

    fn read_range(&mut self, off: u64, end: u64) -> Result<Vec<u8>> {
        let mut buf = vec![0u8; (end - off) as usize];
        self.file.seek(SeekFrom::Start(off))?;
        self.file.read_exact(&mut buf)?;
        Ok(buf)
    }
}

/// Таблица на чтение: быстрый поиск по хешу.
pub struct TableView {
    mmap: Mmap,
    header: Header,
    cache: Mutex<Option<(u64, Arc<Vec<u8>>)>>,
}

impl TableView {
    /// Открыть таблицу на чтение.
    pub fn open(path: impl AsRef<Path>) -> Result<TableView> {
        let file = File::open(path)?;
        let mmap = unsafe { Mmap::map(&file)? };
        let header = Header::decode(&mmap[..HEADER_LEN])?;
        Ok(TableView {
            mmap,
            header,
            cache: Mutex::new(None),
        })
    }

    /// Заголовок таблицы.
    pub fn header(&self) -> &Header {
        &self.header
    }

    /// Найти строку по хешу (хеша MAC или хеша пароля).
    pub fn lookup_hash(&self, hash: &[u8; 32]) -> Result<Option<Hit>> {
        let Some(entry) = self.find(hash)? else {
            return Ok(None);
        };
        let block = self.block_data(entry.block_off)?;
        let start = entry.in_off as usize;
        let end = start + entry.len as usize;
        if end > block.len() {
            return Err(Error::Format("запись индекса уходит за пределы блока".into()));
        }
        let row = Row::decode(&block[start..end])?;
        Ok(Some(Hit {
            row,
            hash: *hash,
        }))
    }

    /// Все строки таблицы по порядку хеша.
    pub fn hits(&self) -> HitIter<'_> {
        HitIter {
            view: self,
            i: 0,
            total: self.header.entry_count,
        }
    }

    /// Сводка по таблице.
    pub fn stats(&self) -> Stats {
        Stats {
            entries: self.header.entry_count,
            rows: self.header.row_count as u64,
            passwords: self.header.pw_count,
            macs: self.header.mac_count,
            raw_bytes: self.header.raw_bytes,
            comp_bytes: self.header.comp_bytes,
            blob_bytes: self.header.blob_len,
            index_bytes: self.header.index_len,
            file_bytes: self.mmap.len() as u64,
        }
    }

    /// Проверить целостность: заголовок, порядок индекса, CRC блоков, строки.
    pub fn verify(&self) -> Result<()> {
        let idx_off = self.header.index_off as usize;
        let idx_len = self.header.index_len as usize;
        if idx_off + idx_len > self.mmap.len() {
            return Err(Error::Format("индекс выходит за пределы файла".into()));
        }
        let idx = &self.mmap[idx_off..idx_off + idx_len];
        if codec::crc32(idx) != self.header.index_crc {
            return Err(Error::Format("CRC индекса не сходится — файл повреждён".into()));
        }
        let mut prev: Option<[u8; 32]> = None;
        let mut pw = 0u32;
        let mut mac = 0u32;
        let mut rows: std::collections::HashSet<(u64, u32)> = std::collections::HashSet::new();
        for chunk in idx.chunks(ENTRY_LEN) {
            let e = IndexEntry::decode(chunk);
            if let Some(p) = prev {
                if p >= e.hash {
                    return Err(Error::Format("индекс не отсортирован или есть повтор".into()));
                }
            }
            prev = Some(e.hash);
            let block = self.block_data(e.block_off)?;
            let start = e.in_off as usize;
            if start + e.len as usize > block.len() {
                return Err(Error::Format("запись индекса уходит за пределы блока".into()));
            }
            let row = Row::decode(&block[start..start + e.len as usize])?;
            // Хеш в индексе должен вести к этой строке.
            if row.mac_key() == Some(e.hash) {
                mac += 1;
            } else if row.password_key() == Some(e.hash) {
                pw += 1;
            } else {
                return Err(Error::Format(
                    "хеш в индексе не соответствует строке".into(),
                ));
            }
            rows.insert((e.block_off, e.in_off));
        }
        if idx.len() as u64 / ENTRY_LEN as u64 != self.header.entry_count {
            return Err(Error::Format(
                "число записей в индексе не совпадает с заголовком".into(),
            ));
        }
        if pw != self.header.pw_count || mac != self.header.mac_count {
            return Err(Error::Format(
                "счётчики видов записей не совпадают с заголовком".into(),
            ));
        }
        if rows.len() as u32 != self.header.row_count {
            return Err(Error::Format(
                "число строк не совпадает с заголовком".into(),
            ));
        }
        self.verify_blocks()?;
        Ok(())
    }

    fn verify_blocks(&self) -> Result<()> {
        let blob_off = self.header.index_off + self.header.index_cap;
        let blob_end = blob_off + self.header.blob_len;
        let mut off = blob_off;
        while off < blob_end {
            let head = BlockHeader::decode(&self.mmap[off as usize..])?;
            let data_off = off as usize + BLOCK_HEADER_LEN;
            let data_end = data_off + head.comp_len as usize;
            if data_end > self.mmap.len() || data_end as u64 > blob_end {
                return Err(Error::Format("блок обрезан".into()));
            }
            let data = &self.mmap[data_off..data_end];
            let raw = match head.codec {
                CODEC_RAW => data.to_vec(),
                CODEC_DEFLATE => codec::inflate(data, head.raw_len as usize)?,
                other => return Err(Error::Format(format!("неизвестный кодек блока: {other}"))),
            };
            if codec::crc32(&raw) != head.crc {
                return Err(Error::Format(format!("битый блок на смещении {off}")));
            }
            off = data_end as u64;
        }
        Ok(())
    }

    fn find(&self, hash: &[u8; 32]) -> Result<Option<IndexEntry>> {
        let mut lo = 0u64;
        let mut hi = self.header.entry_count;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let e = self.entry_at(mid)?;
            match e.hash.cmp(hash) {
                std::cmp::Ordering::Less => lo = mid + 1,
                std::cmp::Ordering::Greater => hi = mid,
                std::cmp::Ordering::Equal => return Ok(Some(e)),
            }
        }
        Ok(None)
    }

    fn entry_at(&self, i: u64) -> Result<IndexEntry> {
        let off = self.header.index_off + i * ENTRY_LEN as u64;
        let s = off as usize;
        if s + ENTRY_LEN > self.mmap.len() {
            return Err(Error::Format("индекс обрезан".into()));
        }
        Ok(IndexEntry::decode(&self.mmap[s..s + ENTRY_LEN]))
    }

    /// Данные блока: распаковать и положить в кэш (последний блок).
    fn block_data(&self, off: u64) -> Result<Arc<Vec<u8>>> {
        {
            let guard = self.cache.lock().unwrap();
            if let Some((cached_off, data)) = guard.as_ref() {
                if *cached_off == off {
                    return Ok(Arc::clone(data));
                }
            }
        }
        let s = off as usize;
        if s + BLOCK_HEADER_LEN > self.mmap.len() {
            return Err(Error::Format("блок за пределами файла".into()));
        }
        let head = BlockHeader::decode(&self.mmap[s..])?;
        let data_off = s + BLOCK_HEADER_LEN;
        let data_end = data_off + head.comp_len as usize;
        if data_end > self.mmap.len() {
            return Err(Error::Format("блок обрезан".into()));
        }
        let data = &self.mmap[data_off..data_end];
        let raw = match head.codec {
            CODEC_RAW => data.to_vec(),
            CODEC_DEFLATE => codec::inflate(data, head.raw_len as usize)?,
            other => return Err(Error::Format(format!("неизвестный кодек блока: {other}"))),
        };
        let raw = Arc::new(raw);
        let mut guard = self.cache.lock().unwrap();
        *guard = Some((off, Arc::clone(&raw)));
        Ok(raw)
    }
}

/// Обход всех строк таблицы.
pub struct HitIter<'a> {
    view: &'a TableView,
    i: u64,
    total: u64,
}

impl Iterator for HitIter<'_> {
    type Item = Result<Hit>;

    fn next(&mut self) -> Option<Self::Item> {
        if self.i >= self.total {
            return None;
        }
        let i = self.i;
        self.i += 1;
        Some((|| {
            let e = self.view.entry_at(i)?;
            let hit = self.view.lookup_hash(&e.hash)?;
            Ok(hit.expect("запись есть в индексе"))
        })())
    }
}

fn unix_now() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Случайное число для идентификатора таблицы.
fn random_u64() -> u64 {
    if let Ok(mut f) = File::open("/dev/urandom") {
        let mut buf = [0u8; 8];
        if f.read_exact(&mut buf).is_ok() {
            return u64::from_le_bytes(buf);
        }
    }
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0);
    nanos ^ (std::process::id() as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15)
}
