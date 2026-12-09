//! Строка данных таблицы: MAC, название, пароль и кто отправил.
//!
//! Формат строки (байты подряд):
//!
//! ```text
//! u8   флаги: бит 0 — в строке есть MAC
//! [6]  MAC-адрес (если бит 0 установлен)
//! uv   длина названия ‖ байты названия
//! uv   длина пароля  ‖ байты пароля
//! [32] публичный ключ отправителя (кто прислал строку)
//! ```
//!
//! Пакет строк: «SCTB1» ‖ uv число строк ‖ строки.
//!
//! Формат один и тот же в Rust, Kotlin и Go — на этом держатся транзакции
//! журнала с готовыми строками.

use crate::hash::{normalize_mac, sha256};
use crate::{Error, Result};

/// Флаг: в строке есть MAC-адрес.
pub const FLAG_HAS_MAC: u8 = 1;
/// Магический префикс пакета строк.
pub const BATCH_MAGIC: &[u8; 5] = b"SCTB1";
/// Максимальная длина названия сети.
pub const MAX_SSID: usize = 255;
/// Максимальная длина пароля.
pub const MAX_PASSWORD: usize = 255;
/// Максимум строк в одном пакете.
pub const MAX_BATCH: usize = 4096;

/// Строка таблицы: MAC, название, пароль и кто отправил.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Row {
    /// MAC-адрес точки доступа; может отсутствовать.
    pub mac: Option<[u8; 6]>,
    /// Название сети.
    pub ssid: String,
    /// Пароль сети.
    pub password: String,
    /// Публичный ключ отправителя (32 байта): кто прислал строку.
    pub author: [u8; 32],
}

impl Row {
    /// Новая строка.
    pub fn new(mac: Option<[u8; 6]>, ssid: &str, password: &str, author: [u8; 32]) -> Row {
        Row {
            mac,
            ssid: ssid.to_string(),
            password: password.to_string(),
            author,
        }
    }

    /// Разобрать MAC из строки «AA:BB:CC:DD:EE:FF» или близкой.
    pub fn parse_mac(raw: &str) -> Option<[u8; 6]> {
        let canon = normalize_mac(raw)?;
        let mut out = [0u8; 6];
        let hex = canon.as_bytes();
        let mut i = 0;
        while i < 6 {
            let hi = hex_val(hex[i * 3])?;
            let lo = hex_val(hex[i * 3 + 1])?;
            out[i] = (hi << 4) | lo;
            i += 1;
        }
        Some(out)
    }

    /// MAC в виде «AA:BB:CC:DD:EE:FF».
    pub fn mac_hex(&self) -> Option<String> {
        self.mac.map(|m| {
            let mut s = String::with_capacity(17);
            for (i, b) in m.iter().enumerate() {
                if i > 0 {
                    s.push(':');
                }
                s.push_str(&format!("{b:02X}"));
            }
            s
        })
    }

    /// Отправитель в hex.
    pub fn author_hex(&self) -> String {
        hex_of(&self.author)
    }

    /// Ключ поиска по MAC (SHA-256 от канонического вида).
    pub fn mac_key(&self) -> Option<[u8; 32]> {
        self.mac_hex().map(|m| sha256(m.as_bytes()))
    }

    /// Ключ поиска по паролю (SHA-256 от байтов пароля).
    pub fn password_key(&self) -> Option<[u8; 32]> {
        if self.password.is_empty() {
            None
        } else {
            Some(sha256(self.password.as_bytes()))
        }
    }

    /// Все ключи строки: по MAC и по паролю.
    pub fn keys(&self) -> Vec<[u8; 32]> {
        let mut out = Vec::with_capacity(2);
        if let Some(k) = self.mac_key() {
            out.push(k);
        }
        if let Some(k) = self.password_key() {
            out.push(k);
        }
        out
    }

    /// Собрать строку в байты.
    pub fn encode(&self) -> Result<Vec<u8>> {
        if self.ssid.len() > MAX_SSID {
            return Err(Error::Invalid(format!(
                "название слишком длинное: {} байт",
                self.ssid.len()
            )));
        }
        if self.password.len() > MAX_PASSWORD {
            return Err(Error::Invalid(format!(
                "пароль слишком длинный: {} байт",
                self.password.len()
            )));
        }
        let mut out = Vec::with_capacity(48 + self.ssid.len() + self.password.len());
        if self.mac.is_some() {
            out.push(FLAG_HAS_MAC);
            out.extend_from_slice(self.mac.as_ref().unwrap());
        } else {
            out.push(0);
        }
        put_uv(&mut out, self.ssid.len() as u64);
        out.extend_from_slice(self.ssid.as_bytes());
        put_uv(&mut out, self.password.len() as u64);
        out.extend_from_slice(self.password.as_bytes());
        out.extend_from_slice(&self.author);
        Ok(out)
    }

    /// Разобрать строку из байтов (всё содержимое).
    pub fn decode(b: &[u8]) -> Result<Row> {
        let (row, used) = Row::decode_at(b, 0)?;
        if used != b.len() {
            return Err(Error::Format("лишние байты после строки".into()));
        }
        Ok(row)
    }

    /// Разобрать строку, начиная с позиции: вернуть строку и число занятых байт.
    pub fn decode_at(b: &[u8], pos: usize) -> Result<(Row, usize)> {
        let mut c = Cur::new(b, pos);
        let flags = c.u8()?;
        let mac = if flags & FLAG_HAS_MAC != 0 {
            let m = c.fixed(6)?;
            let mut out = [0u8; 6];
            out.copy_from_slice(m);
            Some(out)
        } else {
            None
        };
        let ssid = String::from_utf8(c.bytes(MAX_SSID)?.to_vec())
            .map_err(|_| Error::Format("название не в UTF-8".into()))?;
        let password = String::from_utf8(c.bytes(MAX_PASSWORD)?.to_vec())
            .map_err(|_| Error::Format("пароль не в UTF-8".into()))?;
        let author = c.fixed(32)?;
        let mut a = [0u8; 32];
        a.copy_from_slice(author);
        Ok((
            Row {
                mac,
                ssid,
                password,
                author: a,
            },
            c.pos - pos,
        ))
    }
}

/// Собрать пакет строк.
pub fn encode_batch(rows: &[Row]) -> Result<Vec<u8>> {
    let mut out = Vec::with_capacity(BATCH_MAGIC.len() + 4);
    out.extend_from_slice(BATCH_MAGIC);
    put_uv(&mut out, rows.len() as u64);
    for r in rows {
        out.extend_from_slice(&r.encode()?);
    }
    Ok(out)
}

/// Разобрать пакет строк.
pub fn decode_batch(b: &[u8]) -> Result<Vec<Row>> {
    let mut c = Cur::new(b, 0);
    let magic = c.fixed(BATCH_MAGIC.len())?;
    if magic != BATCH_MAGIC {
        return Err(Error::Format("плохая подпись пакета строк".into()));
    }
    let n = c.uv()? as usize;
    if n > MAX_BATCH {
        return Err(Error::Format(format!("в пакете слишком много строк: {n}")));
    }
    let mut rows = Vec::with_capacity(n);
    for _ in 0..n {
        let (row, used) = Row::decode_at(b, c.pos)?;
        c.pos += used;
        rows.push(row);
    }
    if c.pos != b.len() {
        return Err(Error::Format("лишние байты в пакете строк".into()));
    }
    Ok(rows)
}

fn put_uv(out: &mut Vec<u8>, mut v: u64) {
    while v & !0x7f != 0 {
        out.push(((v & 0x7f) | 0x80) as u8);
        v >>= 7;
    }
    out.push(v as u8);
}

fn hex_of(b: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(b.len() * 2);
    for &x in b {
        s.push(HEX[(x >> 4) as usize] as char);
        s.push(HEX[(x & 0xf) as usize] as char);
    }
    s
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Чтение из байтов с проверкой границ.
struct Cur<'a> {
    b: &'a [u8],
    pos: usize,
}

impl<'a> Cur<'a> {
    fn new(b: &'a [u8], pos: usize) -> Cur<'a> {
        Cur { b, pos }
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8]> {
        if self.pos + n > self.b.len() {
            return Err(Error::Format("данные обрезаны".into()));
        }
        let s = &self.b[self.pos..self.pos + n];
        self.pos += n;
        Ok(s)
    }

    fn u8(&mut self) -> Result<u8> {
        Ok(self.take(1)?[0])
    }

    fn uv(&mut self) -> Result<u64> {
        let mut result = 0u64;
        let mut shift = 0u32;
        loop {
            let x = self.u8()?;
            result |= ((x & 0x7f) as u64) << shift;
            if x & 0x80 == 0 {
                return Ok(result);
            }
            shift += 7;
            if shift > 63 {
                return Err(Error::Format("слишком длинное число".into()));
            }
        }
    }

    fn fixed(&mut self, n: usize) -> Result<&'a [u8]> {
        self.take(n)
    }

    fn bytes(&mut self, limit: usize) -> Result<&'a [u8]> {
        let n = self.uv()? as usize;
        if n > limit {
            return Err(Error::Format(format!("поле длиннее допустимого: {n}")));
        }
        self.take(n)
    }
}
