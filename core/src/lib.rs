//! stayConnect shared core — Phase 1: форматы, крипто, движок нотариуса.
//! Используется приложением (через JNI) и сервером. Консенсус/выборы — следующая фаза.

pub mod binfmt;
pub mod consensus;
pub mod crypto;
pub mod notary;
pub mod wire;
pub mod ygg;

#[cfg(feature = "android")]
mod jni_api;

pub use notary::{Engine, Reject};
