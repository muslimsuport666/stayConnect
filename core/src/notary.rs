//! Движок нотариуса: журнал баллов, правила экономики, replay.
//! Общая реализация правил нотариуса, используемая сервером и JNI-ядром приложения.
//! Хранилище снаружи (в приложении — Room): load() получает записи, submit() возвращает новую.

use std::collections::{HashMap, HashSet};

use crate::binfmt::{to_hex, BinError, Reader};
use crate::crypto;
use crate::wire::{self, tx, Transfer};

// --- значения по умолчанию нотариуса ---
const STARTER: u32 = 10;
const PUBLISH_REWARD: u32 = 10;
const CONFIRM_REWARD: u32 = 2;
const MAX_PRICE: u32 = 20;
const TICKET_TTL_MS: i64 = 3_600_000;
const REFUND_WINDOW_MS: i64 = 24 * 3_600_000;
const REFUND_LIMIT: usize = 3;
const TICKETS_PER_DAY: i32 = 20;
const ACCESS_PER_DAY: i32 = 100;
const USE_REWARD: u32 = 10;
const USE_REWARDS_PER_DAY: i32 = 100;
const MEMBER_PRICE: u32 = 100;
const REPORTS_TO_STALE: usize = 2;
const FIXED_PRICE: u32 = 0; // 0: публикатор задаёт цену (10 с согласием, 1 без)
const OCR_REWARD: u32 = 1;
const OCR_REWARDS_PER_DAY: i32 = 50;
const OPEN_PASSWORDS: bool = false;
const MAX_GRANT: u32 = 1_000_000;

// состояния записи рынка
const UNVERIFIED: u8 = 0;
const TICKETED: u8 = 1;
const CONFIRMED: u8 = 2;
const FAILED: u8 = 3;
const STALE: u8 = 4;
const REPLACED: u8 = 5;

#[derive(Debug)]
pub struct Reject {
    pub code: u16,
    pub msg: String,
}

fn reject(code: u16, msg: &str) -> Reject {
    Reject {
        code,
        msg: msg.to_string(),
    }
}

impl From<BinError> for Reject {
    fn from(_: BinError) -> Self {
        reject(400, "malformed body")
    }
}

#[derive(Default)]
struct Acct {
    balance: i64,
    device: String,
    #[allow(dead_code)]
    box_: String,
    #[allow(dead_code)]
    sec_level: u32,
    disabled: bool,
    #[allow(dead_code)]
    registered: i64,
    ticket_day: String,
    tickets: i32,
    access_day: String,
    accesses: i32,
    reward_day: String,
    rewards: i32,
    ocr_day: String,
    ocrs: i32,
    member: bool,
    bought: bool,
}

struct Mkt {
    publisher: String,
    #[allow(dead_code)]
    cid: String,
    version: u64,
    price: u32,
    state: u8,
    ticket_seq: u64,
    ticket_holder: String,
    ticket_exp: i64,
    refund_devices: Vec<String>,
    reports: Vec<String>,
    replaced_by: String,
    replaces: String,
    used_by: Vec<String>,
}

struct Purch {
    buyer: String,
    publisher: String,
    record_id: String,
    price: u32,
    ts: i64,
    refunded: bool,
    access: bool,
    used: bool,
}

struct GroupSt {
    sign: String,
    box_key: [u8; 32],
    epoch: u32,
    commitments: Vec<[u8; 32]>,
    lib_epoch: u32,
}

pub struct Engine {
    seed: [u8; 32],
    pub pubkey: [u8; 32],
    pub notary_hex: String,
    writable: bool,
    server_urls: Vec<String>,
    admin_key_hex: String,
    accounts: HashMap<String, Acct>,
    devices: HashMap<String, String>,
    market: HashMap<String, Mkt>,
    purchases: HashMap<u64, Purch>,
    purchase_idx: HashMap<String, u64>,
    nonces: HashSet<String>,
    group: Option<GroupSt>,
    admins: HashSet<String>, // распределённый список админов (из записей ADMIN в журнале)
    head: [u8; 32],
    last_seq: u64,
    ledger: Vec<Vec<u8>>, // по индексу seq-1: для идемпотентной покупки
    cur_transfers: Vec<Transfer>,
    current_term: u64,                     // текущий срок полномочий нотариуса
    term_notaries: HashMap<u64, [u8; 32]>, // срок -> кто нотариус (из выборов)
}

fn zero32() -> [u8; 32] {
    [0u8; 32]
}

// civil date из числа дней от эпохи (алгоритм Хинанта), UTC.
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = (if mp < 10 { mp + 3 } else { mp - 9 }) as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

fn day(now: i64) -> String {
    let days = now.div_euclid(86_400_000);
    let (y, m, d) = civil_from_days(days);
    format!("{:04}-{:02}-{:02}", y, m, d)
}

impl Engine {
    pub fn new(seed: [u8; 32], admin_key_hex: String) -> Self {
        let pubkey = crypto::ed_pub(&seed);
        // Стартовый (bootstrap) админ сети — в распределённом списке с нулевого журнала.
        let mut admins = HashSet::new();
        if !admin_key_hex.is_empty() {
            admins.insert(admin_key_hex.clone());
        }
        Engine {
            seed,
            pubkey,
            notary_hex: to_hex(&pubkey),
            writable: true,
            server_urls: Vec::new(),
            admin_key_hex,
            accounts: HashMap::new(),
            devices: HashMap::new(),
            market: HashMap::new(),
            purchases: HashMap::new(),
            purchase_idx: HashMap::new(),
            nonces: HashSet::new(),
            group: None,
            admins,
            head: zero32(),
            last_seq: 0,
            ledger: Vec::new(),
            cur_transfers: Vec::new(),
            current_term: 0,
            term_notaries: HashMap::from([(0u64, pubkey)]),
        }
    }

    pub fn new_replica(notary_pubkey: [u8; 32], admin_key_hex: String) -> Self {
        let mut engine = Self::new([0; 32], admin_key_hex);
        engine.pubkey = notary_pubkey;
        engine.notary_hex = to_hex(&notary_pubkey);
        engine.term_notaries.insert(0, notary_pubkey);
        engine.writable = false;
        engine
    }

    pub fn set_server_urls(&mut self, urls: Vec<String>) {
        self.server_urls = urls;
    }

    /// Текущий срок полномочий.
    pub fn current_term(&self) -> u64 {
        self.current_term
    }

    /// Записать, кто нотариус в данном сроке (из итога выборов). Нужно до load() для чужих сроков.
    pub fn set_term_notary(&mut self, term: u64, notary_pub: [u8; 32]) {
        self.term_notaries.insert(term, notary_pub);
    }

    /// Назначить текущий срок (после применения итога выборов). Писать может лишь нотариус этого срока.
    pub fn set_current_term(&mut self, term: u64) {
        self.current_term = term;
    }

    /// Я ли нотариус текущего срока (имею право писать в журнал).
    pub fn is_current_notary(&self) -> bool {
        self.term_notaries.get(&self.current_term) == Some(&self.pubkey)
    }

    pub fn last_seq(&self) -> u64 {
        self.last_seq
    }

    /// Сырьё записи журнала по её seq (1-based), если есть.
    pub fn entry(&self, seq: u64) -> Option<Vec<u8>> {
        if seq == 0 {
            return None;
        }
        self.ledger
            .get((seq - 1) as usize)
            .filter(|e| !e.is_empty())
            .cloned()
    }

    /// Баланс ключа (hex) по текущему состоянию журнала.
    pub fn balance(&self, hex: &str) -> i64 {
        self.accounts.get(hex).map(|a| a.balance).unwrap_or(0)
    }

    /// Восстановить состояние из уже накопленного журнала (записи в порядке seq).
    pub fn load(&mut self, rows: &[Vec<u8>]) {
        for raw in rows {
            let e = match wire::parse_entry(raw) {
                Ok(e) => e,
                Err(_) => continue,
            };
            // Запись действительна, только если подписана нотариусом СВОЕГО срока (иначе отбрасываем).
            match self.term_notaries.get(&e.term) {
                Some(np) if e.notary_valid(np) => {}
                _ => continue,
            }
            self.cur_transfers.clear();
            let actor_hex = to_hex(&e.actor);
            // seq, которую займёт эта запись при replay — её собственная.
            let _ = self.apply_tx(e.ty, &actor_hex, &e.body, e.ts as i64, e.seq);
            self.head = e.hash();
            self.last_seq = e.seq;
            if self.ledger.len() < e.seq as usize {
                self.ledger.resize(e.seq as usize, Vec::new());
            }
            self.ledger[(e.seq - 1) as usize] = raw.clone();
        }
    }

    /// Приём заявки: вернуть подписанную запись журнала.
    pub fn submit(&mut self, req: &[u8]) -> Result<Vec<u8>, Reject> {
        if !self.writable {
            return Err(reject(503, "read-only ledger replica"));
        }
        let r = wire::parse_tx_request(req)?;
        let msg = wire::actor_message(r.ty, &r.actor, &r.body);
        if !crypto::ed_verify(&r.actor, &msg, &r.sig) {
            return Err(reject(401, "bad actor signature"));
        }
        if !self.is_current_notary() {
            return Err(reject(403, "this node is not the current notary"));
        }
        self.cur_transfers.clear();
        let now = now_millis();
        let actor_hex = to_hex(&r.actor);
        let seq = self.last_seq + 1;
        if let Some(idem) = self.apply_tx(r.ty, &actor_hex, &r.body, now, seq)? {
            return Ok(idem);
        }
        let raw = wire::build_entry(
            &self.seed,
            seq,
            &self.head,
            now as u64,
            self.current_term,
            r.ty,
            &r.actor,
            &r.body,
            &r.sig,
            &self.cur_transfers,
        );
        self.head = crypto::sha256(&raw);
        self.last_seq = seq;
        if self.ledger.len() < seq as usize {
            self.ledger.resize(seq as usize, Vec::new());
        }
        self.ledger[(seq - 1) as usize] = raw.clone();
        Ok(raw)
    }

    /// Append one primary-signed journal entry to a read-only replica.
    pub fn append_replica_entry(&mut self, raw: &[u8]) -> Result<(), Reject> {
        let entry = wire::parse_entry(raw).map_err(|_| reject(400, "malformed ledger entry"))?;
        if entry.seq <= self.last_seq {
            return match self.entry(entry.seq) {
                Some(existing) if existing == raw => Ok(()),
                _ => Err(reject(409, "conflicting ledger entry")),
            };
        }
        if entry.seq != self.last_seq + 1 || entry.prev.as_slice() != self.head {
            return Err(reject(409, "ledger sequence or previous hash mismatch"));
        }
        let Some(notary) = self.term_notaries.get(&entry.term) else {
            return Err(reject(401, "unknown ledger signing key"));
        };
        if !entry.notary_valid(notary) {
            return Err(reject(401, "invalid ledger signature"));
        }
        self.cur_transfers.clear();
        let actor_hex = to_hex(&entry.actor);
        self.apply_tx(
            entry.ty,
            &actor_hex,
            &entry.body,
            entry.ts as i64,
            entry.seq,
        )?;
        self.head = entry.hash();
        self.last_seq = entry.seq;
        self.ledger.push(raw.to_vec());
        Ok(())
    }

    /// /n/v1/info — байты как у сервера (handleInfo).
    pub fn info(&self) -> Vec<u8> {
        let mut w = crate::binfmt::Writer::new();
        w.fixed(&self.pubkey)
            .u32(STARTER as u64)
            .u32(PUBLISH_REWARD as u64)
            .u32(CONFIRM_REWARD as u64)
            .u32(MAX_PRICE as u64)
            .u32((TICKET_TTL_MS / 1000) as u64)
            .u32((REFUND_WINDOW_MS / 1000) as u64)
            .u8(REFUND_LIMIT as u32)
            .uv(self.server_urls.len() as u64);
        for url in &self.server_urls {
            w.bytes(url.as_bytes());
        }
        let admins: Vec<String> = if self.group.is_none() {
            self.admins_sorted()
        } else {
            vec![]
        };
        w.uv(admins.len() as u64);
        for a in &admins {
            w.fixed(&crate::binfmt::from_hex(a));
        }
        w.into_vec()
    }

    /// /n/v1/challenge — одноразовый nonce (доверительный режим), формат bytes(len+data).
    pub fn challenge(&self) -> Vec<u8> {
        let mut b = Vec::with_capacity(24);
        b.extend_from_slice(&crypto::rand16());
        let ms = now_millis() as u64;
        for i in (0..8).rev() {
            b.push((ms >> (8 * i)) as u8);
        }
        let mut w = crate::binfmt::Writer::new();
        w.bytes(&b);
        w.into_vec()
    }

    fn account_exists(&self, hex: &str) -> bool {
        self.accounts.contains_key(hex)
    }

    /// Админ ли ключ: стартовый админ сети либо внесён записью ADMIN в журнал.
    pub fn is_admin(&self, hex: &str) -> bool {
        !hex.is_empty() && self.admins.contains(hex)
    }

    /// Распределённый список админов (hex), по возрастанию — для info/UI.
    pub fn admins_sorted(&self) -> Vec<String> {
        let mut v: Vec<String> = self.admins.iter().cloned().collect();
        v.sort();
        v
    }

    /// Проверка активного участника (зарегистрирован, не отключён). Возвращает device.
    fn active_actor_device(&self, actor_hex: &str) -> Result<String, Reject> {
        match self.accounts.get(actor_hex) {
            None => Err(reject(403, "not registered")),
            Some(a) if a.disabled => Err(reject(
                403,
                "this key was replaced by a newer one on the same device",
            )),
            Some(a) => Ok(a.device.clone()),
        }
    }

    fn use_nonce(&mut self, actor_hex: &str, nonce: &[u8]) -> Result<(), Reject> {
        if nonce.len() < 8 {
            return Err(reject(400, "nonce too short"));
        }
        let key = format!("{}:{}", actor_hex, to_hex(nonce));
        if !self.nonces.insert(key) {
            return Err(reject(409, "duplicate transaction"));
        }
        Ok(())
    }

    fn move_pts(&mut self, from: &[u8], to: &[u8], amount: u32) -> Result<(), Reject> {
        if amount == 0 {
            return Ok(());
        }
        if from.iter().any(|&b| b != 0) {
            let fh = to_hex(from);
            let a = self
                .accounts
                .get_mut(&fh)
                .ok_or_else(|| reject(400, "unknown account"))?;
            a.balance -= amount as i64;
        }
        let th = to_hex(to);
        let b = self
            .accounts
            .get_mut(&th)
            .ok_or_else(|| reject(400, "unknown account"))?;
        b.balance += amount as i64;
        self.cur_transfers.push(Transfer {
            from: from.to_vec(),
            to: to.to_vec(),
            amount: amount as u64,
        });
        Ok(())
    }

    fn apply_admin_keys(&mut self, actor_hex: &str, body: &[u8]) -> Result<(), Reject> {
        let mut r = Reader::new(body);
        let epoch = u32::try_from(r.u32()?).map_err(|_| reject(400, "bad admin epoch"))?;
        let sign: [u8; 32] = r
            .fixed(32)?
            .try_into()
            .map_err(|_| reject(400, "bad admin signing key"))?;
        let box_key: [u8; 32] = r
            .fixed(32)?
            .try_into()
            .map_err(|_| reject(400, "bad admin encryption key"))?;
        let envelope_count = r.uv()?;
        if envelope_count > 256 {
            return Err(reject(400, "too many admin key envelopes"));
        }
        for _ in 0..envelope_count {
            if r.bytes(4096)?.is_empty() {
                return Err(reject(400, "empty admin key envelope"));
            }
        }
        let vault = r.bytes(64 * 1024)?;
        let nonce = r.bytes(64)?;
        let proof = r.bytes(96)?;
        let commitment_count = r.uv()?;
        if commitment_count == 0 || commitment_count > 256 {
            return Err(reject(400, "invalid admin commitment count"));
        }
        let mut commitments = Vec::with_capacity(commitment_count as usize);
        for _ in 0..commitment_count {
            commitments.push(
                r.fixed(32)?
                    .try_into()
                    .map_err(|_| reject(400, "bad admin commitment"))?,
            );
        }
        let leave = r.bytes(128)?;
        r.done()?;

        if epoch == 0
            || sign == [0; 32]
            || box_key == [0; 32]
            || vault.is_empty()
            || envelope_count as usize != commitments.len()
            || !crypto::ed_pub_valid(&sign)
        {
            return Err(reject(400, "invalid admin key set"));
        }
        let unique: HashSet<[u8; 32]> = commitments.iter().copied().collect();
        if unique.len() != commitments.len() || commitments.iter().any(|key| *key == [0; 32]) {
            return Err(reject(400, "duplicate or empty admin commitment"));
        }

        let sign_hex = to_hex(&sign);
        let lib_epoch = match &self.group {
            None => {
                if epoch != 1 || actor_hex != sign_hex || !leave.is_empty() || proof.len() != 96 {
                    return Err(reject(409, "invalid initial admin group"));
                }
                let bootstrap_admin = &proof[..32];
                let bootstrap_hex = to_hex(bootstrap_admin);
                if !self.is_admin(&bootstrap_hex) {
                    return Err(reject(
                        403,
                        "admin group must be created by a bootstrap administrator",
                    ));
                }
                self.active_actor_device(&bootstrap_hex)?;
                let mut message = b"SCGEN1".to_vec();
                message.extend_from_slice(&sign);
                message.extend_from_slice(&box_key);
                if !crypto::ed_verify(bootstrap_admin, &message, &proof[32..]) {
                    return Err(reject(401, "invalid admin group creation proof"));
                }
                0
            }
            Some(current) => {
                if actor_hex != current.sign {
                    return Err(reject(
                        403,
                        "admin group update must be signed by the current group",
                    ));
                }
                if epoch != current.epoch.saturating_add(1)
                    || sign_hex == current.sign
                    || box_key == current.box_key
                    || !proof.is_empty()
                {
                    return Err(reject(409, "invalid admin group rotation"));
                }

                let removed: Vec<[u8; 32]> = current
                    .commitments
                    .iter()
                    .filter(|old| !unique.contains(*old))
                    .copied()
                    .collect();
                if removed.len() > 1 {
                    return Err(reject(403, "an admin may only remove themselves"));
                }
                if leave.is_empty() {
                    if !removed.is_empty() {
                        return Err(reject(403, "admin removal requires a signed leave proof"));
                    }
                } else {
                    if leave.len() != 128 || removed.len() != 1 {
                        return Err(reject(400, "invalid admin leave proof"));
                    }
                    let member = &leave[..32];
                    let secret = &leave[32..64];
                    let signature = &leave[64..];
                    let mut commitment = b"SCADMC1".to_vec();
                    commitment.extend_from_slice(member);
                    commitment.extend_from_slice(secret);
                    if crypto::sha256(&commitment) != removed[0] {
                        return Err(reject(403, "leave proof does not match removed admin"));
                    }
                    let mut message = b"SCLEAVE1".to_vec();
                    message.extend_from_slice(&epoch.to_be_bytes());
                    if !crypto::ed_verify(member, &message, signature) {
                        return Err(reject(401, "invalid admin leave signature"));
                    }
                }
                current.lib_epoch
            }
        };

        self.use_nonce(actor_hex, &nonce)?;
        self.group = Some(GroupSt {
            sign: sign_hex,
            box_key,
            epoch,
            commitments,
            lib_epoch,
        });
        Ok(())
    }

    fn apply_lib_keys(&mut self, actor_hex: &str, body: &[u8]) -> Result<(), Reject> {
        let mut r = Reader::new(body);
        let epoch = u32::try_from(r.u32()?).map_err(|_| reject(400, "bad library key epoch"))?;
        let box_key: [u8; 32] = r
            .fixed(32)?
            .try_into()
            .map_err(|_| reject(400, "bad library encryption key"))?;
        let envelope_count = r.uv()?;
        if envelope_count > 4096 {
            return Err(reject(400, "too many library key envelopes"));
        }
        for _ in 0..envelope_count {
            if r.bytes(4096)?.is_empty() {
                return Err(reject(400, "empty library key envelope"));
            }
        }
        if r.bytes(256 * 1024)?.is_empty() {
            return Err(reject(400, "empty library key vault"));
        }
        let nonce = r.bytes(64)?;
        r.done()?;
        if epoch == 0 || box_key == [0; 32] {
            return Err(reject(400, "invalid library key set"));
        }

        let Some(group) = self.group.as_ref() else {
            return Err(reject(403, "admin group must be initialized first"));
        };
        if actor_hex != group.sign {
            return Err(reject(
                403,
                "library key update must be signed by the admin group",
            ));
        }
        if epoch != group.lib_epoch.saturating_add(1) {
            return Err(reject(409, "library key epoch must increase by one"));
        }
        self.use_nonce(actor_hex, &nonce)?;
        self.group
            .as_mut()
            .ok_or_else(|| reject(409, "admin group disappeared"))?
            .lib_epoch = epoch;
        Ok(())
    }

    fn apply_notary_nodes(&mut self, actor_hex: &str, body: &[u8]) -> Result<(), Reject> {
        let Some(group) = self.group.as_ref() else {
            return Err(reject(403, "admin group must be initialized first"));
        };
        if actor_hex != group.sign {
            return Err(reject(
                403,
                "notary nodes must be changed by the admin group",
            ));
        }

        let mut r = Reader::new(body);
        let count = r.uv()?;
        if count == 0 || count > 15 {
            return Err(reject(400, "invalid notary node count"));
        }
        let mut ids = HashSet::new();
        let mut signers = HashSet::new();
        for _ in 0..count {
            let id = String::from_utf8(r.bytes(64)?)
                .map_err(|_| reject(400, "invalid notary node id"))?;
            let http = String::from_utf8(r.bytes(256)?)
                .map_err(|_| reject(400, "invalid notary HTTP address"))?;
            let raft = String::from_utf8(r.bytes(256)?)
                .map_err(|_| reject(400, "invalid notary Raft address"))?;
            let sign = r.fixed(32)?;
            if id.is_empty()
                || http.is_empty()
                || raft.is_empty()
                || !crypto::ed_pub_valid(&sign)
                || !ids.insert(id)
                || !signers.insert(to_hex(&sign))
            {
                return Err(reject(400, "invalid or duplicate notary node"));
            }
        }
        let nonce = r.bytes(64)?;
        r.done()?;
        self.use_nonce(actor_hex, &nonce)?;
        Ok(())
    }

    /// Правила. Возвращает Some(raw) при повторной PURCHASE (идемпотентно), иначе None.
    fn apply_tx(
        &mut self,
        ty: u32,
        actor_hex: &str,
        body: &[u8],
        now: i64,
        seq: u64,
    ) -> Result<Option<Vec<u8>>, Reject> {
        let actor_bytes = crate::binfmt::from_hex(actor_hex);
        match ty {
            tx::REGISTER => {
                let mut r = Reader::new(body);
                let box_ = r.fixed(32)?;
                let device_hash = r.fixed(32)?;
                let sec_level = r.u8()?;
                let nonce = r.bytes(64)?;
                self.use_nonce(actor_hex, &nonce)?;
                if self.account_exists(actor_hex) {
                    return Err(reject(409, "already registered"));
                }
                let dev_hex = to_hex(&device_hash);
                self.accounts.insert(
                    actor_hex.to_string(),
                    Acct {
                        box_: to_hex(&box_),
                        sec_level,
                        registered: now,
                        ..Default::default()
                    },
                );
                if let Some(old) = self.devices.get(&dev_hex).cloned() {
                    let bal = self.accounts.get(&old).map(|a| a.balance).unwrap_or(0);
                    if bal > 0 {
                        let amt = bal.min(0xffff_ffff) as u32;
                        self.move_pts(&crate::binfmt::from_hex(&old), &actor_bytes, amt)?;
                    }
                    if let Some(oa) = self.accounts.get_mut(&old) {
                        oa.disabled = true;
                    }
                } else {
                    self.move_pts(&zero32(), &actor_bytes, STARTER)?;
                }
                self.devices.insert(dev_hex, actor_hex.to_string());
            }

            tx::PUBLISH => {
                let mut r = Reader::new(body);
                let record_id = to_hex(&r.fixed(16)?);
                let cid = to_hex(&r.fixed(32)?);
                let version = r.u64()?;
                let price = r.u32()? as u32;
                let nonce = r.bytes(64)?;
                self.use_nonce(actor_hex, &nonce)?;
                self.active_actor_device(actor_hex)?;
                if price == 0 || price > MAX_PRICE {
                    return Err(reject(400, "price out of range"));
                }
                if FIXED_PRICE > 0 && price != FIXED_PRICE {
                    return Err(reject(400, "the price is fixed"));
                }
                match self.market.get_mut(&record_id) {
                    Some(m) => {
                        if m.publisher != actor_hex {
                            return Err(reject(403, "record belongs to another publisher"));
                        }
                        if version <= m.version {
                            return Err(reject(409, "version must increase"));
                        }
                        if m.state == FAILED || m.state == STALE || m.state == REPLACED {
                            m.state = UNVERIFIED;
                            m.refund_devices.clear();
                            m.ticket_holder.clear();
                            m.ticket_exp = 0;
                            m.replaced_by.clear();
                        }
                        m.reports.clear();
                        m.cid = cid;
                        m.version = version;
                        m.price = price;
                    }
                    None => {
                        self.market.insert(
                            record_id.clone(),
                            Mkt {
                                publisher: actor_hex.to_string(),
                                cid,
                                version,
                                price,
                                state: UNVERIFIED,
                                ticket_seq: 0,
                                ticket_holder: String::new(),
                                ticket_exp: 0,
                                refund_devices: Vec::new(),
                                reports: Vec::new(),
                                replaced_by: String::new(),
                                replaces: String::new(),
                                used_by: Vec::new(),
                            },
                        );
                    }
                }
            }

            tx::TICKET | tx::PURCHASE => {
                let mut r = Reader::new(body);
                let record_id = to_hex(&r.fixed(16)?);
                r.fixed(32)?; // buyerBox
                let publisher = to_hex(&r.fixed(32)?);
                let nonce = r.bytes(64)?;
                self.use_nonce(actor_hex, &nonce)?;
                let dev = self.active_actor_device(actor_hex)?;
                let member = self
                    .accounts
                    .get(actor_hex)
                    .map(|a| a.member)
                    .unwrap_or(false);
                if !member && !OPEN_PASSWORDS {
                    return Err(reject(403, "password is available only with full access"));
                }
                let (mpublisher, mstate, mticket_exp, mprice) = match self.market.get(&record_id) {
                    None => return Err(reject(404, "record is not published")),
                    Some(m) => (m.publisher.clone(), m.state, m.ticket_exp, m.price),
                };
                if mpublisher != publisher {
                    return Err(reject(400, "wrong publisher in request"));
                }
                if mpublisher == actor_hex {
                    return Err(reject(403, "this is your own record"));
                }
                if let Some(p) = self.accounts.get(&publisher) {
                    if p.device == dev {
                        return Err(reject(403, "publisher and buyer are the same device"));
                    }
                }
                if ty == tx::TICKET {
                    if !(mstate == UNVERIFIED || (mstate == TICKETED && now > mticket_exp)) {
                        return Err(reject(409, "record is not waiting for verification"));
                    }
                    let d = day(now);
                    {
                        let a = self.accounts.get_mut(actor_hex).unwrap();
                        if a.ticket_day != d {
                            a.ticket_day = d;
                            a.tickets = 0;
                        }
                        if a.tickets >= TICKETS_PER_DAY {
                            return Err(reject(429, "daily verification limit reached"));
                        }
                        a.tickets += 1;
                    }
                    let m = self.market.get_mut(&record_id).unwrap();
                    m.state = TICKETED;
                    m.ticket_holder = actor_hex.to_string();
                    m.ticket_exp = now + TICKET_TTL_MS;
                    m.ticket_seq = seq;
                } else {
                    if mstate != CONFIRMED {
                        return Err(reject(409, "record is not confirmed yet"));
                    }
                    let idx_key = format!("{}{}", record_id, actor_hex);
                    if let Some(&s) = self.purchase_idx.get(&idx_key) {
                        return Ok(Some(self.ledger[(s - 1) as usize].clone()));
                    }
                    let bal = self.accounts.get(actor_hex).map(|a| a.balance).unwrap_or(0);
                    if bal < mprice as i64 {
                        return Err(reject(402, "not enough points"));
                    }
                    self.move_pts(&actor_bytes, &crate::binfmt::from_hex(&publisher), mprice)?;
                    self.purchases.insert(
                        seq,
                        Purch {
                            buyer: actor_hex.to_string(),
                            publisher: mpublisher,
                            record_id,
                            price: mprice,
                            ts: now,
                            refunded: false,
                            access: false,
                            used: false,
                        },
                    );
                    self.purchase_idx.insert(idx_key, seq);
                }
            }

            tx::CONFIRM => {
                let mut r = Reader::new(body);
                let record_id = to_hex(&r.fixed(16)?);
                let ticket_seq = r.u64()?;
                let ok = r.u8()? == 1;
                let nonce = r.bytes(64)?;
                self.use_nonce(actor_hex, &nonce)?;
                self.active_actor_device(actor_hex)?;
                let (mstate, holder, mtseq, mexp, mpublisher, mreplaces) =
                    match self.market.get(&record_id) {
                        None => return Err(reject(409, "no active verification ticket")),
                        Some(m) => (
                            m.state,
                            m.ticket_holder.clone(),
                            m.ticket_seq,
                            m.ticket_exp,
                            m.publisher.clone(),
                            m.replaces.clone(),
                        ),
                    };
                if mstate != TICKETED || holder != actor_hex || mtseq != ticket_seq {
                    return Err(reject(409, "no active verification ticket"));
                }
                if now > mexp + 30 * 60_000 {
                    return Err(reject(410, "verification ticket expired"));
                }
                if ok {
                    self.market.get_mut(&record_id).unwrap().state = CONFIRMED;
                    if !mreplaces.is_empty() {
                        if let Some(old) = self.market.get_mut(&mreplaces) {
                            if old.replaced_by == record_id && old.state != REPLACED {
                                old.state = REPLACED;
                            }
                        }
                    }
                    self.move_pts(
                        &zero32(),
                        &crate::binfmt::from_hex(&mpublisher),
                        PUBLISH_REWARD,
                    )?;
                    self.move_pts(&zero32(), &actor_bytes, CONFIRM_REWARD)?;
                } else {
                    self.market.get_mut(&record_id).unwrap().state = FAILED;
                }
            }

            tx::GRANT => {
                let mut r = Reader::new(body);
                let to = r.fixed(32)?;
                let amount = r.u32()? as u32;
                r.bytes(200)?; // memo (строка, нам не нужна)
                let nonce = r.bytes(64)?;
                self.use_nonce(actor_hex, &nonce)?;
                match &self.group {
                    Some(g) => {
                        if g.sign != actor_hex {
                            return Err(reject(403, "only the admin group key can grant points"));
                        }
                    }
                    None => {
                        if !self.is_admin(actor_hex) {
                            return Err(reject(403, "only an administrator can grant points"));
                        }
                    }
                }
                if amount == 0 || amount > MAX_GRANT {
                    return Err(reject(400, "amount out of range"));
                }
                let th = to_hex(&to);
                match self.accounts.get(&th) {
                    None => return Err(reject(404, "recipient is not registered")),
                    Some(a) if a.disabled => {
                        return Err(reject(
                            409,
                            "recipient key was replaced by a newer one on the same device",
                        ))
                    }
                    _ => {}
                }
                self.move_pts(&zero32(), &to, amount)?;
            }

            tx::ADMIN => {
                let mut r = Reader::new(body);
                let target = r.fixed(32)?;
                let op = r.u8()?;
                r.bytes(200)?; // заметка (строка) — не нужна
                let nonce = r.bytes(64)?;
                if op > 1 {
                    return Err(reject(400, "bad admin op"));
                }
                self.use_nonce(actor_hex, &nonce)?;
                let target_hex = to_hex(&target);
                if op == 1 {
                    // Добавить админа может только действующий админ.
                    if !self.is_admin(actor_hex) {
                        return Err(reject(403, "only an administrator can add administrators"));
                    }
                    match self.accounts.get(&target_hex) {
                        Some(a) if a.disabled => {
                            return Err(reject(
                                409,
                                "this key was replaced by a newer one on the same device",
                            ))
                        }
                        Some(_) => {}
                        None => {
                            return Err(reject(
                                404,
                                "only a registered participant can become an administrator",
                            ))
                        }
                    }
                    if self.is_admin(&target_hex) {
                        return Err(reject(409, "already an administrator"));
                    }
                    self.admins.insert(target_hex);
                } else {
                    // Снять из админов можно только самого себя.
                    if target_hex != actor_hex {
                        return Err(reject(
                            403,
                            "you can remove only yourself from administrators",
                        ));
                    }
                    if target_hex == self.admin_key_hex {
                        return Err(reject(409, "the bootstrap administrator cannot step down"));
                    }
                    if !self.admins.remove(&target_hex) {
                        return Err(reject(404, "not an administrator"));
                    }
                }
            }

            tx::ADMIN_KEYS => self.apply_admin_keys(actor_hex, body)?,
            tx::LIB_KEYS => self.apply_lib_keys(actor_hex, body)?,
            tx::NOTARY_NODES => self.apply_notary_nodes(actor_hex, body)?,

            tx::REFUND => {
                let mut r = Reader::new(body);
                let purchase_seq = r.u64()?;
                let nonce = r.bytes(64)?;
                self.use_nonce(actor_hex, &nonce)?;
                let dev = self.active_actor_device(actor_hex)?;
                let (buyer, publisher, record_id, price, pts, refunded, access) =
                    match self.purchases.get(&purchase_seq) {
                        None => return Err(reject(404, "purchase not found")),
                        Some(p) => (
                            p.buyer.clone(),
                            p.publisher.clone(),
                            p.record_id.clone(),
                            p.price,
                            p.ts,
                            p.refunded,
                            p.access,
                        ),
                    };
                if buyer != actor_hex {
                    return Err(reject(404, "purchase not found"));
                }
                if refunded {
                    return Err(reject(409, "already refunded"));
                }
                if access {
                    return Err(reject(400, "free access has nothing to refund"));
                }
                if now - pts > REFUND_WINDOW_MS {
                    return Err(reject(410, "refund window is over"));
                }
                self.move_pts(&crate::binfmt::from_hex(&publisher), &actor_bytes, price)?;
                self.purchases.get_mut(&purchase_seq).unwrap().refunded = true;
                if let Some(m) = self.market.get_mut(&record_id) {
                    if !m.refund_devices.contains(&dev) {
                        m.refund_devices.push(dev);
                    }
                    if m.refund_devices.len() >= REFUND_LIMIT {
                        m.state = STALE;
                    }
                }
            }

            tx::NEARBY | tx::USE => self.apply_nearby(ty, actor_hex, body, now, seq)?,
            tx::REPORT | tx::REPLACE => self.apply_report(ty, actor_hex, body)?,
            tx::OCR_SERVED => self.apply_ocr(actor_hex, body, now)?,
            tx::MEMBER_BUY => self.apply_member_buy(actor_hex, body, &actor_bytes)?,
            tx::MEMBER_SET => self.apply_member_set(actor_hex, body)?,
            _ => return Err(reject(400, "unknown transaction type")),
        }
        Ok(None)
    }

    fn apply_nearby(
        &mut self,
        ty: u32,
        actor_hex: &str,
        body: &[u8],
        now: i64,
        seq: u64,
    ) -> Result<(), Reject> {
        let d = day(now);
        if ty == tx::NEARBY {
            let mut r = Reader::new(body);
            let record_id = to_hex(&r.fixed(16)?);
            r.fixed(32)?;
            let publisher = to_hex(&r.fixed(32)?);
            let nonce = r.bytes(64)?;
            self.use_nonce(actor_hex, &nonce)?;
            let dev = self.active_actor_device(actor_hex)?;
            let member = self
                .accounts
                .get(actor_hex)
                .map(|a| a.member)
                .unwrap_or(false);
            if !member && !OPEN_PASSWORDS {
                return Err(reject(403, "password is available only with full access"));
            }
            let (mpublisher, mstate) = match self.market.get(&record_id) {
                None => return Err(reject(404, "record is not published")),
                Some(m) => (m.publisher.clone(), m.state),
            };
            if mpublisher != publisher {
                return Err(reject(400, "wrong publisher in request"));
            }
            if mstate == FAILED || mstate == STALE || mstate == REPLACED {
                return Err(reject(409, "record does not work"));
            }
            if mpublisher == actor_hex {
                return Err(reject(403, "this is your own record"));
            }
            if let Some(p) = self.accounts.get(&publisher) {
                if p.device == dev {
                    return Err(reject(403, "publisher and user are the same device"));
                }
            }
            {
                let a = self.accounts.get_mut(actor_hex).unwrap();
                if a.access_day != d {
                    a.access_day = d;
                    a.accesses = 0;
                }
                let mut limit = if ACCESS_PER_DAY <= 0 {
                    100
                } else {
                    ACCESS_PER_DAY
                };
                if a.member {
                    limit *= 5;
                }
                if a.accesses >= limit {
                    return Err(reject(429, "daily limit of nearby networks reached"));
                }
                a.accesses += 1;
            }
            self.purchases.insert(
                seq,
                Purch {
                    buyer: actor_hex.to_string(),
                    publisher: mpublisher,
                    record_id,
                    price: 0,
                    ts: now,
                    refunded: false,
                    access: true,
                    used: false,
                },
            );
        } else {
            let mut r = Reader::new(body);
            let seq_ref = r.u64()?;
            let nonce = r.bytes(64)?;
            self.use_nonce(actor_hex, &nonce)?;
            let dev = self.active_actor_device(actor_hex)?;
            let (buyer, access, used, pts, publisher, record_id) =
                match self.purchases.get(&seq_ref) {
                    None => return Err(reject(404, "access not found")),
                    Some(p) => (
                        p.buyer.clone(),
                        p.access,
                        p.used,
                        p.ts,
                        p.publisher.clone(),
                        p.record_id.clone(),
                    ),
                };
            if !access || buyer != actor_hex {
                return Err(reject(404, "access not found"));
            }
            if used {
                return Err(reject(409, "already rewarded"));
            }
            if now - pts > 24 * 3_600_000 {
                return Err(reject(410, "access is too old"));
            }
            self.purchases.get_mut(&seq_ref).unwrap().used = true;
            if let Some(m) = self.market.get_mut(&record_id) {
                if m.used_by.contains(&dev) {
                    return Ok(());
                }
                m.used_by.push(dev);
            }
            // автору — за нового пользователя записи
            let mut pub_key = publisher.clone();
            let (mut disabled, mut pub_device) = match self.accounts.get(&pub_key) {
                None => return Ok(()),
                Some(p) => (p.disabled, p.device.clone()),
            };
            if disabled {
                let cur = match self.devices.get(&pub_device) {
                    None => return Ok(()),
                    Some(c) => c.clone(),
                };
                pub_key = cur;
                match self.accounts.get(&pub_key) {
                    None => return Ok(()),
                    Some(p) => {
                        disabled = p.disabled;
                        pub_device = p.device.clone();
                    }
                }
                let _ = pub_device;
                if disabled {
                    return Ok(());
                }
            }
            {
                let p = self.accounts.get_mut(&pub_key).unwrap();
                if p.reward_day != d {
                    p.reward_day = d.clone();
                    p.rewards = 0;
                }
                let limit = if USE_REWARDS_PER_DAY <= 0 {
                    100
                } else {
                    USE_REWARDS_PER_DAY
                };
                if p.rewards >= limit {
                    return Ok(());
                }
                p.rewards += 1;
            }
            let reward = if USE_REWARD == 0 { 1 } else { USE_REWARD };
            self.move_pts(&zero32(), &crate::binfmt::from_hex(&pub_key), reward)?;
        }
        Ok(())
    }

    fn apply_report(&mut self, ty: u32, actor_hex: &str, body: &[u8]) -> Result<(), Reject> {
        let mut r = Reader::new(body);
        let old_id = to_hex(&r.fixed(16)?);
        let new_id = if ty == tx::REPLACE {
            to_hex(&r.fixed(16)?)
        } else {
            String::new()
        };
        let nonce = r.bytes(64)?;
        self.use_nonce(actor_hex, &nonce)?;
        let dev = self.active_actor_device(actor_hex)?;
        let (ostate, opublisher, oreported) = match self.market.get(&old_id) {
            None => return Err(reject(404, "record is not published")),
            Some(m) => (m.state, m.publisher.clone(), m.reports.contains(&dev)),
        };
        if ostate == REPLACED {
            return Err(reject(409, "record is already replaced"));
        }
        if opublisher == actor_hex {
            return Err(reject(403, "this is your own record: update it instead"));
        }
        if ty == tx::REPORT {
            let member = self
                .accounts
                .get(actor_hex)
                .map(|a| a.member)
                .unwrap_or(false);
            if !member && !OPEN_PASSWORDS {
                return Err(reject(403, "password is available only with full access"));
            }
            if let Some(p) = self.accounts.get(&opublisher) {
                if p.device == dev {
                    return Err(reject(403, "publisher and reporter are the same device"));
                }
            }
            if oreported {
                return Err(reject(409, "already reported from this device"));
            }
            let m = self.market.get_mut(&old_id).unwrap();
            m.reports.push(dev);
            let limit = if REPORTS_TO_STALE == 0 {
                2
            } else {
                REPORTS_TO_STALE
            };
            if m.reports.len() >= limit && m.state != FAILED {
                m.state = STALE;
            }
        } else {
            let npublisher = self.market.get(&new_id).map(|m| m.publisher.clone());
            if npublisher.as_deref() != Some(actor_hex) {
                return Err(reject(403, "the new record must be published by you"));
            }
            if !(ostate == FAILED || ostate == STALE || oreported) {
                return Err(reject(
                    403,
                    "report that the old password does not work first",
                ));
            }
            self.market.get_mut(&new_id).unwrap().replaces = old_id.clone();
            let m = self.market.get_mut(&old_id).unwrap();
            m.replaced_by = new_id;
            if m.state == FAILED || m.state == STALE {
                m.state = REPLACED;
            }
        }
        Ok(())
    }

    fn apply_ocr(&mut self, actor_hex: &str, body: &[u8], now: i64) -> Result<(), Reject> {
        let mut r = Reader::new(body);
        let node = to_hex(&r.fixed(32)?);
        let img = r.fixed(32)?;
        let nonce = r.bytes(64)?;
        self.use_nonce(actor_hex, &nonce)?;
        let dev = self.active_actor_device(actor_hex)?;
        let (ndisabled, ndevice) = match self.accounts.get(&node) {
            None => {
                return Err(reject(
                    403,
                    "the node must be another confirmed participant",
                ))
            }
            Some(n) => (n.disabled, n.device.clone()),
        };
        if ndisabled || node == actor_hex || ndevice == dev {
            return Err(reject(
                403,
                "the node must be another confirmed participant",
            ));
        }
        let once = format!("{}:ocr{}{}", node, actor_hex, to_hex(&img));
        if !self.nonces.insert(once) {
            return Err(reject(409, "this photo is already paid"));
        }
        let d = day(now);
        {
            let a = self.accounts.get_mut(actor_hex).unwrap();
            if a.ocr_day != d {
                a.ocr_day = d;
                a.ocrs = 0;
            }
            let limit = if OCR_REWARDS_PER_DAY <= 0 {
                50
            } else {
                OCR_REWARDS_PER_DAY
            };
            if a.ocrs >= limit {
                return Err(reject(429, "daily limit of paid recognitions reached"));
            }
            a.ocrs += 1;
        }
        let reward = if OCR_REWARD == 0 { 1 } else { OCR_REWARD };
        self.move_pts(&zero32(), &crate::binfmt::from_hex(&node), reward)?;
        Ok(())
    }

    fn apply_member_buy(
        &mut self,
        actor_hex: &str,
        body: &[u8],
        actor_bytes: &[u8],
    ) -> Result<(), Reject> {
        let mut r = Reader::new(body);
        let nonce = r.bytes(64)?;
        let target = if r.has_more() {
            to_hex(&r.fixed(32)?)
        } else {
            actor_hex.to_string()
        };
        self.use_nonce(actor_hex, &nonce)?;
        let bal = {
            self.active_actor_device(actor_hex)?;
            self.accounts.get(actor_hex).map(|a| a.balance).unwrap_or(0)
        };
        let target_member = if target == actor_hex {
            self.accounts
                .get(actor_hex)
                .map(|a| a.member)
                .unwrap_or(false)
        } else {
            match self.accounts.get(&target) {
                Some(d) if !d.disabled => d.member,
                _ => return Err(reject(404, "recipient is not an active participant")),
            }
        };
        if target_member {
            return Err(reject(409, "already has full access"));
        }
        let price = if MEMBER_PRICE == 0 { 100 } else { MEMBER_PRICE };
        if bal < price as i64 {
            return Err(reject(402, "not enough points"));
        }
        // баллы сгорают: перевод на нулевой ключ (счёта у него нет)
        self.accounts.get_mut(actor_hex).unwrap().balance -= price as i64;
        self.cur_transfers.push(Transfer {
            from: actor_bytes.to_vec(),
            to: zero32().to_vec(),
            amount: price as u64,
        });
        let dst = self.accounts.get_mut(&target).unwrap();
        dst.member = true;
        dst.bought = true;
        Ok(())
    }

    fn apply_member_set(&mut self, actor_hex: &str, body: &[u8]) -> Result<(), Reject> {
        let is_group = self
            .group
            .as_ref()
            .map(|g| g.sign == actor_hex)
            .unwrap_or(false);
        if !is_group && actor_hex != self.admin_key_hex {
            return Err(reject(403, "must be signed by the admin key"));
        }
        let mut r = Reader::new(body);
        let target = to_hex(&r.fixed(32)?);
        let on = r.u8()? == 1;
        let nonce = r.bytes(64)?;
        self.use_nonce(actor_hex, &nonce)?;
        let bought = match self.accounts.get(&target) {
            Some(a) if !a.disabled => a.bought,
            _ => return Err(reject(404, "participant not found")),
        };
        if !on && bought {
            return Err(reject(403, "purchased access cannot be taken away"));
        }
        self.accounts.get_mut(&target).unwrap().member = on;
        Ok(())
    }
}

fn now_millis() -> i64 {
    use std::time::{SystemTime, UNIX_EPOCH};
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}
