//! Сжатие блоков значений: deflate и CRC32.

use std::io::{Read, Write};

use flate2::read::DeflateDecoder;
use flate2::write::DeflateEncoder;
use flate2::Compression;

use crate::{Error, Result};

/// Сжать данные (deflate, максимальный уровень — таблица едет по сети).
pub fn deflate(data: &[u8]) -> Vec<u8> {
    let mut enc = DeflateEncoder::new(Vec::with_capacity(data.len() / 2 + 64), Compression::best());
    if enc.write_all(data).is_err() {
        return Vec::new();
    }
    enc.finish().unwrap_or_default()
}

/// Распаковать данные, ожидая raw_len байт на выходе.
pub fn inflate(data: &[u8], raw_len: usize) -> Result<Vec<u8>> {
    let mut out = Vec::with_capacity(raw_len);
    DeflateDecoder::new(data).read_to_end(&mut out)?;
    if out.len() != raw_len {
        return Err(Error::Format(format!(
            "блок распаковался не полностью: ожидали {raw_len}, получили {}",
            out.len()
        )));
    }
    Ok(out)
}

/// CRC32 данных.
pub fn crc32(data: &[u8]) -> u32 {
    crc32fast::hash(data)
}
