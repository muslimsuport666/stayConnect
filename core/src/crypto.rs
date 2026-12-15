//! Крипто для Phase 1: Ed25519 (подпись нотариуса, проверка подписи участника) и SHA-256.
//! Совместимо с Tink (приложение) и crypto/ed25519 (сервер): стандартный RFC 8032.

use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use sha2::{Digest, Sha256};

pub fn sha256(data: &[u8]) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(data);
    h.finalize().into()
}

/// Проверяет, что байты образуют допустимый ненулевой публичный ключ Ed25519.
pub fn ed_pub_valid(pubk: &[u8]) -> bool {
    let pk: [u8; 32] = match pubk.try_into() {
        Ok(v) => v,
        Err(_) => return false,
    };
    match VerifyingKey::from_bytes(&pk) {
        Ok(vk) => !vk.is_weak(),
        Err(_) => false,
    }
}

/// Проверка подписи Ed25519: pubk(32) над msg подписью sig(64).
pub fn ed_verify(pubk: &[u8], msg: &[u8], sig: &[u8]) -> bool {
    if !ed_pub_valid(pubk) {
        return false;
    }
    let pk: [u8; 32] = match pubk.try_into() {
        Ok(v) => v,
        Err(_) => return false,
    };
    let sg: [u8; 64] = match sig.try_into() {
        Ok(v) => v,
        Err(_) => return false,
    };
    let vk = match VerifyingKey::from_bytes(&pk) {
        Ok(v) => v,
        Err(_) => return false,
    };
    vk.verify_strict(msg, &Signature::from_bytes(&sg)).is_ok()
}

/// Check whether bytes encode a valid Ed25519 public key.
pub fn ed_pub_valid(pubk: &[u8]) -> bool {
    let pk: [u8; 32] = match pubk.try_into() {
        Ok(v) => v,
        Err(_) => return false,
    };
    VerifyingKey::from_bytes(&pk).is_ok()
}

/// Подпись сообщения ключом нотариуса (seed 32 байта). Возвращает 64 байта.
pub fn ed_sign(seed: &[u8; 32], msg: &[u8]) -> [u8; 64] {
    SigningKey::from_bytes(seed).sign(msg).to_bytes()
}

/// Публичный ключ из seed (32 байта).
pub fn ed_pub(seed: &[u8; 32]) -> [u8; 32] {
    SigningKey::from_bytes(seed).verifying_key().to_bytes()
}

/// 16 случайных байт (для одноразового challenge).
pub fn rand16() -> [u8; 16] {
    let mut b = [0u8; 16];
    let _ = getrandom::getrandom(&mut b);
    b
}
