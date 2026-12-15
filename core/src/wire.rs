//! Форматы заявок и журнала, совместимые с приложением.

use crate::binfmt::{BinResult, Reader, Writer};
use crate::crypto;

pub mod tx {
    pub const REGISTER: u32 = 1;
    pub const PUBLISH: u32 = 2;
    pub const TICKET: u32 = 3;
    pub const CONFIRM: u32 = 4;
    pub const PURCHASE: u32 = 5;
    pub const REFUND: u32 = 6;
    pub const GRANT: u32 = 7;
    pub const ADMIN: u32 = 8;
    pub const ADMIN_KEYS: u32 = 9;
    pub const LIB_KEYS: u32 = 10;
    pub const NOTARY_NODES: u32 = 11;
    pub const USE: u32 = 12;
    pub const NEARBY: u32 = 13;
    pub const MEMBER_BUY: u32 = 14;
    pub const MEMBER_SET: u32 = 15;
    pub const REPORT: u32 = 16;
    pub const REPLACE: u32 = 17;
    pub const OCR_SERVED: u32 = 18;
}

pub const MAX_TX_BODY: usize = 128 * 1024;

#[derive(Clone)]
pub struct Transfer {
    pub from: Vec<u8>,
    pub to: Vec<u8>,
    pub amount: u64,
}

/// Сообщение, которое подписывает участник: "SCQ1" ‖ u8 type ‖ K32 actor ‖ bytes body.
pub fn actor_message(ty: u32, actor: &[u8], body: &[u8]) -> Vec<u8> {
    let mut w = Writer::new();
    w.fixed(b"SCQ1").u8(ty).fixed(actor).bytes(body);
    w.into_vec()
}

/// Разбор заявки нотариусу: u8 type ‖ K32 actor ‖ bytes body ‖ S64 sig ‖ bytes attachment.
pub struct TxRequest {
    pub ty: u32,
    pub actor: Vec<u8>,
    pub body: Vec<u8>,
    pub sig: Vec<u8>,
}

pub fn parse_tx_request(req: &[u8]) -> BinResult<TxRequest> {
    let mut r = Reader::new(req);
    let ty = r.u8()?;
    let actor = r.fixed(32)?;
    let body = r.bytes(MAX_TX_BODY)?;
    let sig = r.fixed(64)?;
    r.bytes(48 * 1024)?; // вложение (аттестация) — в доверительном режиме игнорируем
    r.done()?;
    Ok(TxRequest {
        ty,
        actor,
        body,
        sig,
    })
}

/// Запись журнала нотариуса (SCL1) — разобранные поля.
pub struct Entry {
    pub seq: u64,
    pub prev: Vec<u8>,
    pub ts: u64,
    /// Срок полномочий нотариуса, подписавшего запись (SCL1 — всегда 0, один нотариус).
    pub term: u64,
    pub ty: u32,
    pub actor: Vec<u8>,
    pub body: Vec<u8>,
    pub raw: Vec<u8>,
}

impl Entry {
    pub fn hash(&self) -> [u8; 32] {
        crypto::sha256(&self.raw)
    }
    /// Проверить подпись нотариуса записи ключом pub (подписано всё, кроме последних 64 байт).
    pub fn notary_valid(&self, pubkey: &[u8]) -> bool {
        self.raw.len() > 64
            && crypto::ed_verify(
                pubkey,
                &self.raw[..self.raw.len() - 64],
                &self.raw[self.raw.len() - 64..],
            )
    }
}

/// Разбор записи журнала. SCL1 — один нотариус (term 0); SCL2 — с номером срока (сменяемый нотариус).
pub fn parse_entry(raw: &[u8]) -> BinResult<Entry> {
    let mut r = Reader::new(raw);
    let magic = r.fixed(4)?;
    let v2 = &magic == b"SCL2";
    if !v2 && &magic != b"SCL1" {
        return Err(crate::binfmt::BinError("bad ledger magic".into()));
    }
    let seq = r.u64()?;
    let prev = r.fixed(32)?;
    let ts = r.u64()?;
    let term = if v2 { r.u64()? } else { 0 };
    let ty = r.u8()?;
    let actor = r.fixed(32)?;
    let body = r.bytes(MAX_TX_BODY)?;
    let _actor_sig = r.fixed(64)?;
    let n = r.uv()?;
    if n > 16 {
        return Err(crate::binfmt::BinError("too many transfers".into()));
    }
    for _ in 0..n {
        r.fixed(32)?;
        r.fixed(32)?;
        r.u32()?;
    }
    let _notary_sig = r.fixed(64)?;
    r.done()?;
    Ok(Entry {
        seq,
        prev,
        ts,
        term,
        ty,
        actor,
        body,
        raw: raw.to_vec(),
    })
}

/// Сборка и подпись записи журнала (SCL2) ключом нотариуса текущего срока.
#[allow(clippy::too_many_arguments)]
pub fn build_entry(
    seed: &[u8; 32],
    seq: u64,
    prev: &[u8],
    ts: u64,
    term: u64,
    ty: u32,
    actor: &[u8],
    body: &[u8],
    actor_sig: &[u8],
    transfers: &[Transfer],
) -> Vec<u8> {
    let mut w = Writer::new();
    w.fixed(b"SCL2")
        .u64(seq)
        .fixed(prev)
        .u64(ts)
        .u64(term)
        .u8(ty)
        .fixed(actor)
        .bytes(body)
        .fixed(actor_sig)
        .uv(transfers.len() as u64);
    for t in transfers {
        w.fixed(&t.from).fixed(&t.to).u32(t.amount);
    }
    let unsigned = w.to_vec();
    let sig = crypto::ed_sign(seed, &unsigned);
    let mut raw = unsigned;
    raw.extend_from_slice(&sig);
    raw
}
