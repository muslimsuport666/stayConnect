//! Радужная таблица stayConnect: единое хранилище «хеш -> значение».
//!
//! Одна таблица хранит два вида записей:
//!   * пароль — SHA-256 от пароля в байтах UTF-8, как есть;
//!   * MAC    — SHA-256 от канонического вида «AA:BB:CC:DD:EE:FF».
//!
//! Повторов нет: значение попадает в таблицу ровно один раз, второй раз
//! такой же хеш просто игнорируется. Таблица пополняется по мере добавления
//! новых сетей (команды add и watch), поэтому новые записи дописываются в
//! конец, а индекс пересобирается.
//!
//! Файл устроен так:
//!
//! ```text
//! [заголовок 128 Б][индекс N x 48 Б][блоб значений]
//! ```
//!
//! Индекс отсортирован по хешу, поэтому поиск идёт бинарным поиском и не
//! читает блоб целиком. Значения лежат в блоках по 64 КиБ, каждый блок
//! сжимается deflate и хранит CRC32 — битые данные видно на проверке.
//!
//! Формат рассчитан на раздачу: shard режет таблицу на части по хешу,
//! manifest описывает части (размер, SHA-256 файла), merge собирает обратно.

pub mod codec;
pub mod format;
pub mod hash;
pub mod import;
pub mod row;
pub mod shard;
pub mod sync;
pub mod table;

pub use format::{Kind, Stats};
pub use row::Row;
pub use hash::{hash_mac, hash_password, normalize_mac, sha256, sha256_hex};
pub use table::{AddOutcome, Hit, Table, TableView};

/// Результат операции с таблицей.
pub type Result<T> = std::result::Result<T, Error>;

/// Ошибки таблицы: ввод-вывод, битый формат, неверные данные.
#[derive(Debug)]
pub enum Error {
    /// Ошибка файловой системы.
    Io(std::io::Error),
    /// Файл не в том формате или повреждён.
    Format(String),
    /// Данные не прошли проверку (плохой MAC, не та таблица в базе).
    Invalid(String),
    /// Ошибка чтения sqlite-базы.
    Sqlite(rusqlite::Error),
    /// Ошибка разбора JSON-манифеста.
    Json(serde_json::Error),
}

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Error::Io(e) => write!(f, "io: {e}"),
            Error::Format(m) => write!(f, "формат: {m}"),
            Error::Invalid(m) => write!(f, "данные: {m}"),
            Error::Sqlite(e) => write!(f, "sqlite: {e}"),
            Error::Json(e) => write!(f, "json: {e}"),
        }
    }
}

impl std::error::Error for Error {}

impl From<std::io::Error> for Error {
    fn from(e: std::io::Error) -> Self {
        Error::Io(e)
    }
}

impl From<rusqlite::Error> for Error {
    fn from(e: rusqlite::Error) -> Self {
        Error::Sqlite(e)
    }
}

impl From<serde_json::Error> for Error {
    fn from(e: serde_json::Error) -> Self {
        Error::Json(e)
    }
}
