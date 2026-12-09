//! Разметка файла таблицы: заголовок, запись индекса, заголовок блока.

use crate::{Error, Result};

/// Магическая подпись файла таблицы.
pub const MAGIC: [u8; 8] = *b"SCRBTB01";
/// Версия формата.
pub const VERSION: u32 = 2;
/// Размер заголовка файла.
pub const HEADER_LEN: usize = 128;
/// Размер одной записи индекса.
pub const ENTRY_LEN: usize = 48;
/// Размер заголовка блока значений.
pub const BLOCK_HEADER_LEN: usize = 16;
/// Сколько сырых байт собираем в один блок перед сжатием.
pub const DEFAULT_BLOCK_SIZE: u32 = 64 * 1024;
/// Начальная ёмкость индекса в файле.
pub const DEFAULT_INDEX_CAP: u64 = 64 * 1024;

/// Блок хранится без сжатия.
pub const CODEC_RAW: u32 = 0;
/// Блок хранится в deflate.
pub const CODEC_DEFLATE: u32 = 1;

/// Запись с паролем.
pub const KIND_PASSWORD: u8 = 0;
/// Запись с MAC-адресом.
pub const KIND_MAC: u8 = 1;

/// Что лежит в записи таблицы.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    /// Пароль сети.
    Password,
    /// MAC-адрес (BSSID).
    Mac,
}

impl Kind {
    /// Код вида записи, который пишется в блоб.
    pub fn as_u8(self) -> u8 {
        match self {
            Kind::Password => KIND_PASSWORD,
            Kind::Mac => KIND_MAC,
        }
    }

    /// Разобрать код вида записи.
    pub fn from_u8(v: u8) -> Result<Kind> {
        match v {
            KIND_PASSWORD => Ok(Kind::Password),
            KIND_MAC => Ok(Kind::Mac),
            other => Err(Error::Format(format!("неизвестный вид записи: {other}"))),
        }
    }

    /// Название вида для вывода.
    pub fn label(self) -> &'static str {
        match self {
            Kind::Password => "пароль",
            Kind::Mac => "MAC",
        }
    }

    /// Разобрать название вида из командной строки.
    pub fn parse(s: &str) -> Option<Kind> {
        match s.trim().to_lowercase().as_str() {
            "pw" | "pass" | "password" | "пароль" => Some(Kind::Password),
            "mac" | "macs" | "mac-адрес" | "macадрес" => Some(Kind::Mac),
            _ => None,
        }
    }
}

/// Сводка по таблице.
#[derive(Clone, Copy, Debug, Default)]
pub struct Stats {
    /// Всего записей в индексе (ключей поиска).
    pub entries: u64,
    /// Сколько строк данных хранится.
    pub rows: u64,
    /// Записей с паролями.
    pub passwords: u32,
    /// Записей с MAC-адресами.
    pub macs: u32,
    /// Сколько байт занимают сами значения без сжатия.
    pub raw_bytes: u64,
    /// Сколько байт занимают значения после сжатия.
    pub comp_bytes: u64,
    /// Размер блоба вместе с заголовками блоков.
    pub blob_bytes: u64,
    /// Размер индекса.
    pub index_bytes: u64,
    /// Размер файла на диске.
    pub file_bytes: u64,
}

impl Stats {
    /// Во сколько раз сжались значения (0 — сжатия не было).
    pub fn ratio(&self) -> f64 {
        if self.raw_bytes == 0 {
            0.0
        } else {
            self.comp_bytes as f64 / self.raw_bytes as f64
        }
    }
}

/// Заголовок файла таблицы.
#[derive(Clone, Copy, Debug)]
pub struct Header {
    /// Версия формата.
    pub version: u32,
    /// Флаги (пока не используются).
    pub flags: u32,
    /// Алгоритм хеша: 1 — SHA-256.
    pub hash_algo: u32,
    /// Сколько сырых байт в блоке.
    pub block_size: u32,
    /// Случайный идентификатор таблицы.
    pub table_id: u64,
    /// Сколько записей в индексе.
    pub entry_count: u64,
    /// Размер блоба.
    pub blob_len: u64,
    /// Смещение индекса в файле.
    pub index_off: u64,
    /// Размер индекса в байтах.
    pub index_len: u64,
    /// Место, зарезервированное под индекс в файле.
    pub index_cap: u64,
    /// Сколько байт значений до сжатия.
    pub raw_bytes: u64,
    /// Сколько байт значений после сжатия.
    pub comp_bytes: u64,
    /// Записей с паролями.
    pub pw_count: u32,
    /// Записей с MAC-адресами.
    pub mac_count: u32,
    /// CRC32 индекса.
    pub index_crc: u32,
    /// Сколько строк данных лежит в таблице.
    pub row_count: u32,
    /// Когда таблица создана (unix-секунды).
    pub created_unix: u64,
    /// Когда таблица обновлена (unix-секунды).
    pub updated_unix: u64,
}

impl Header {
    /// Заголовок новой пустой таблицы.
    pub fn empty(table_id: u64, now: u64) -> Header {
        Header {
            version: VERSION,
            flags: 0,
            hash_algo: 1,
            block_size: DEFAULT_BLOCK_SIZE,
            table_id,
            entry_count: 0,
            blob_len: 0,
            index_off: HEADER_LEN as u64,
            index_len: 0,
            index_cap: DEFAULT_INDEX_CAP,
            raw_bytes: 0,
            comp_bytes: 0,
            pw_count: 0,
            mac_count: 0,
            index_crc: 0,
            row_count: 0,
            created_unix: now,
            updated_unix: now,
        }
    }

    /// Разобрать заголовок из 128 байт.
    pub fn decode(buf: &[u8]) -> Result<Header> {
        if buf.len() < HEADER_LEN {
            return Err(Error::Format("файл короче заголовка".into()));
        }
        if buf[0..8] != MAGIC {
            return Err(Error::Format("это не файл радужной таблицы stayConnect".into()));
        }
        let version = ru32(buf, 8);
        if version != VERSION {
            return Err(Error::Format(format!(
                "версия формата {version} не поддерживается (ждали {VERSION})"
            )));
        }
        Ok(Header {
            version,
            flags: ru32(buf, 12),
            hash_algo: ru32(buf, 16),
            block_size: ru32(buf, 20),
            table_id: ru64(buf, 24),
            entry_count: ru64(buf, 32),
            blob_len: ru64(buf, 40),
            index_off: ru64(buf, 48),
            index_len: ru64(buf, 56),
            index_cap: ru64(buf, 64),
            raw_bytes: ru64(buf, 72),
            comp_bytes: ru64(buf, 80),
            pw_count: ru32(buf, 88),
            mac_count: ru32(buf, 92),
            index_crc: ru32(buf, 96),
            row_count: ru32(buf, 100),
            created_unix: ru64(buf, 104),
            updated_unix: ru64(buf, 112),
        })
    }

    /// Собрать заголовок в 128 байт.
    pub fn encode(&self) -> [u8; HEADER_LEN] {
        let mut b = [0u8; HEADER_LEN];
        b[0..8].copy_from_slice(&MAGIC);
        wu32(&mut b, 8, self.version);
        wu32(&mut b, 12, self.flags);
        wu32(&mut b, 16, self.hash_algo);
        wu32(&mut b, 20, self.block_size);
        wu64(&mut b, 24, self.table_id);
        wu64(&mut b, 32, self.entry_count);
        wu64(&mut b, 40, self.blob_len);
        wu64(&mut b, 48, self.index_off);
        wu64(&mut b, 56, self.index_len);
        wu64(&mut b, 64, self.index_cap);
        wu64(&mut b, 72, self.raw_bytes);
        wu64(&mut b, 80, self.comp_bytes);
        wu32(&mut b, 88, self.pw_count);
        wu32(&mut b, 92, self.mac_count);
        wu32(&mut b, 96, self.index_crc);
        wu32(&mut b, 100, self.row_count);
        wu64(&mut b, 104, self.created_unix);
        wu64(&mut b, 112, self.updated_unix);
        b
    }
}

/// Запись индекса: где лежит значение и какой у него хеш.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct IndexEntry {
    /// SHA-256 значения.
    pub hash: [u8; 32],
    /// Смещение блока в файле.
    pub block_off: u64,
    /// Смещение значения внутри блока (с байта вида записи).
    pub in_off: u32,
    /// Длина значения вместе с байтом вида.
    pub len: u32,
}

impl IndexEntry {
    /// Разобрать запись индекса из 48 байт.
    pub fn decode(buf: &[u8]) -> IndexEntry {
        let mut hash = [0u8; 32];
        hash.copy_from_slice(&buf[0..32]);
        IndexEntry {
            hash,
            block_off: ru64(buf, 32),
            in_off: ru32(buf, 40),
            len: ru32(buf, 44),
        }
    }

    /// Собрать запись индекса в 48 байт.
    pub fn encode(&self) -> [u8; ENTRY_LEN] {
        let mut b = [0u8; ENTRY_LEN];
        b[0..32].copy_from_slice(&self.hash);
        wu64(&mut b, 32, self.block_off);
        wu32(&mut b, 40, self.in_off);
        wu32(&mut b, 44, self.len);
        b
    }
}

/// Заголовок блока значений.
#[derive(Clone, Copy, Debug)]
pub struct BlockHeader {
    /// Длина данных до сжатия.
    pub raw_len: u32,
    /// Длина данных в файле.
    pub comp_len: u32,
    /// Кодек: 0 — как есть, 1 — deflate.
    pub codec: u32,
    /// CRC32 данных до сжатия.
    pub crc: u32,
}

impl BlockHeader {
    /// Разобрать заголовок блока из 16 байт.
    pub fn decode(buf: &[u8]) -> Result<BlockHeader> {
        if buf.len() < BLOCK_HEADER_LEN {
            return Err(Error::Format("обрезан заголовок блока".into()));
        }
        Ok(BlockHeader {
            raw_len: ru32(buf, 0),
            comp_len: ru32(buf, 4),
            codec: ru32(buf, 8),
            crc: ru32(buf, 12),
        })
    }

    /// Собрать заголовок блока в 16 байт.
    pub fn encode(&self) -> [u8; BLOCK_HEADER_LEN] {
        let mut b = [0u8; BLOCK_HEADER_LEN];
        wu32(&mut b, 0, self.raw_len);
        wu32(&mut b, 4, self.comp_len);
        wu32(&mut b, 8, self.codec);
        wu32(&mut b, 12, self.crc);
        b
    }
}

fn ru32(b: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

fn ru64(b: &[u8], off: usize) -> u64 {
    let mut v = [0u8; 8];
    v.copy_from_slice(&b[off..off + 8]);
    u64::from_le_bytes(v)
}

fn wu32(b: &mut [u8], off: usize, v: u32) {
    b[off..off + 4].copy_from_slice(&v.to_le_bytes());
}

fn wu64(b: &mut [u8], off: usize, v: u64) {
    b[off..off + 8].copy_from_slice(&v.to_le_bytes());
}
