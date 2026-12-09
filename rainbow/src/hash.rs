//! Хеширование значений и приведение их к каноническому виду.
//!
//! Хеш везде один и тот же — SHA-256 в виде hex-строки. Для пароля берутся
//! байты UTF-8 ровно как есть (совпадает с sha256() в приложении и в
//! sccore::crypto), для MAC — канонический вид «AA:BB:CC:DD:EE:FF» —
//! ровно как normalizeBssid() в приложении.

use sha2::{Digest, Sha256};

/// SHA-256 от произвольных байт.
pub fn sha256(data: &[u8]) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(data);
    h.finalize().into()
}

/// SHA-256 в hex.
pub fn sha256_hex(data: &[u8]) -> String {
    hex::encode(sha256(data))
}

/// Хеш пароля: байты UTF-8 без каких-либо преобразований.
pub fn hash_password(password: &str) -> [u8; 32] {
    sha256(password.as_bytes())
}

/// Привести MAC к каноническому виду «AA:BB:CC:DD:EE:FF».
///
/// Повторяет normalizeBssid() из приложения: оставляем только буквы и цифры,
/// верхний регистр, ровно 12 шестнадцатеричных знаков. Нулевой адрес и мусор
/// отбрасываем. Возвращает None, если это не MAC.
pub fn normalize_mac(raw: &str) -> Option<String> {
    let digits: String = raw
        .trim()
        .chars()
        .filter(|c| c.is_alphanumeric())
        .collect::<String>()
        .to_uppercase();
    if digits.len() != 12 || !digits.chars().all(|c| c.is_ascii_hexdigit()) {
        return None;
    }
    if digits == "000000000000" {
        return None;
    }
    let mut out = String::with_capacity(17);
    for (i, pair) in digits.as_bytes().chunks(2).enumerate() {
        if i > 0 {
            out.push(':');
        }
        out.push_str(std::str::from_utf8(pair).unwrap_or_default());
    }
    Some(out)
}

/// Хеш MAC-адреса (в каноническом виде).
pub fn hash_mac(raw: &str) -> Option<[u8; 32]> {
    normalize_mac(raw).map(|m| sha256(m.as_bytes()))
}

/// Похоже ли значение на готовый hex-хеш (64 шестнадцатеричные знака).
pub fn looks_like_hash(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit())
}

/// Разобрать hex-хеш в 32 байта.
pub fn parse_hash(s: &str) -> Option<[u8; 32]> {
    if !looks_like_hash(s) {
        return None;
    }
    let mut out = [0u8; 32];
    for (i, chunk) in s.as_bytes().chunks(2).enumerate() {
        out[i] = (hex_val(chunk[0])? << 4) | hex_val(chunk[1])?;
    }
    Some(out)
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}
