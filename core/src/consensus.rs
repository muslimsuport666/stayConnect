//! Выборы нотариуса (одна общая сеть, роль кочует по узлам).
//!
//! Правила (из задания):
//!  - нотариуса выбирают голосованием другие узлы;
//!  - если нотариус молчит > 10 с — новые выборы;
//!  - нотариус обязательно переизбирается раз в сутки;
//!  - вернувшийся смещённый нотариус теряет ключ (его терм устарел), его записи в расколе отбрасываются.
//!
//! Решения дизайна (детерминированность, чтобы все узлы согласились без лидера):
//!  - кандидат на новый терм — узел с наименьшим sha256(pubkey ‖ term) среди ЖИВЫХ: все считают одинаково,
//!    роль честно ротируется каждый терм;
//!  - кворум — большинство известных узлов (live/2+1); один узел выбирает сам себя;
//!  - каждые выборы увеличивают term; побеждает больший term, поэтому записи старого нотариуса отбрасываются;
//!  - голос и итог выборов подписаны ключами узлов — любой проверит выборы по самой записи Elect.
//!
//! Этот модуль — чистая машина состояний (тестируется симуляцией нескольких узлов). Обмен голосами по сети
//! и привязка к журналу (отклонять submit не от текущего нотариуса) — следующий шаг интеграции.

use std::collections::BTreeMap;

use crate::binfmt::{Reader, Writer};
use crate::crypto;

pub const SILENCE_MS: i64 = 10_000;
const ELECTION_COOLDOWN_MS: i64 = 15_000; // не перевыбирать чаще, чтобы не штормить
const MIN_UPTIME_MS: i64 = 60_000;     // нотариусом может стать только узел с таким аптаймом подряд
const MEMBER_WINDOW_MS: i64 = 30_000; // узел считается живым, если был виден не позже этого

fn day_index(now: i64) -> i64 {
    now.div_euclid(86_400_000)
}

/// Канон, который подписывает голосующий: "SCEV1" ‖ u64 term ‖ K32 candidate.
/// Не зависит от времени — значит подписи за одного кандидата в одном терме взаимозаменяемы и
/// проверяются прямо из записи Elect.
fn elect_msg(term: u64, candidate: &[u8; 32]) -> Vec<u8> {
    let mut w = Writer::new();
    w.fixed(b"SCEV1").u64(term).fixed(candidate);
    w.into_vec()
}

/// Голос узла: "SCVT1" ‖ u64 term ‖ K32 voter ‖ K32 candidate ‖ u64 ts ‖ S64 sig(voter над elect_msg).
pub fn build_vote(voter_seed: &[u8; 32], term: u64, candidate: &[u8; 32], ts: i64) -> Vec<u8> {
    let voter = crypto::ed_pub(voter_seed);
    let sig = crypto::ed_sign(voter_seed, &elect_msg(term, candidate));
    let mut w = Writer::new();
    w.fixed(b"SCVT1")
        .u64(term)
        .fixed(&voter)
        .fixed(candidate)
        .u64(ts as u64)
        .fixed(&sig);
    w.into_vec()
}

struct Vote {
    term: u64,
    voter: [u8; 32],
    candidate: [u8; 32],
    sig: [u8; 64],
}

fn parse_vote(raw: &[u8]) -> Option<Vote> {
    let mut r = Reader::new(raw);
    r.magic("SCVT1").ok()?;
    let term = r.u64().ok()?;
    let voter: [u8; 32] = r.fixed(32).ok()?.try_into().ok()?;
    let candidate: [u8; 32] = r.fixed(32).ok()?.try_into().ok()?;
    let _ts = r.u64().ok()?;
    let sig: [u8; 64] = r.fixed(64).ok()?.try_into().ok()?;
    r.done().ok()?;
    if !crypto::ed_verify(&voter, &elect_msg(term, &candidate), &sig) {
        return None;
    }
    Some(Vote {
        term,
        voter,
        candidate,
        sig,
    })
}

/// Итог выборов: "SCEL1" ‖ u64 term ‖ K32 notary ‖ uv n ‖ (K32 voter ‖ S64 sig)*.
fn build_elect(term: u64, notary: &[u8; 32], endorsers: &[([u8; 32], [u8; 64])]) -> Vec<u8> {
    let mut w = Writer::new();
    w.fixed(b"SCEL1").u64(term).fixed(notary).uv(endorsers.len() as u64);
    for (v, s) in endorsers {
        w.fixed(v).fixed(s);
    }
    w.into_vec()
}

/// Разобранный Elect (без проверки кворума — её делает Consensus, зная состав сети).
pub struct Elect {
    pub term: u64,
    pub notary: [u8; 32],
    endorsers: Vec<([u8; 32], [u8; 64])>,
}

pub fn parse_elect(raw: &[u8]) -> Option<Elect> {
    let mut r = Reader::new(raw);
    r.magic("SCEL1").ok()?;
    let term = r.u64().ok()?;
    let notary: [u8; 32] = r.fixed(32).ok()?.try_into().ok()?;
    let n = r.uv().ok()?;
    if n > 1024 {
        return None;
    }
    let mut endorsers = Vec::with_capacity(n as usize);
    for _ in 0..n {
        let v: [u8; 32] = r.fixed(32).ok()?.try_into().ok()?;
        let s: [u8; 64] = r.fixed(64).ok()?.try_into().ok()?;
        endorsers.push((v, s));
    }
    r.done().ok()?;
    Some(Elect {
        term,
        notary,
        endorsers,
    })
}

pub struct Consensus {
    me: [u8; 32],
    term: u64,
    notary: Option<[u8; 32]>,
    notary_since: i64,
    notary_last_seen: i64,
    members: BTreeMap<[u8; 32], i64>,       // pubkey -> когда видели в последний раз
    member_since: BTreeMap<[u8; 32], i64>,  // pubkey -> с какого момента непрерывно на связи (аптайм)
    // накопленные голоса: term -> candidate -> (voter -> sig)
    tally: BTreeMap<u64, BTreeMap<[u8; 32], BTreeMap<[u8; 32], [u8; 64]>>>,
    seed: Option<[u8; 32]>,
    last_elect: Vec<u8>,
    heard_term: u64,      // наибольший номер срока, услышанный в пульсе соседей
    last_elect_at: i64,   // когда последний раз меняли нотариуса (анти-шторм)
}

impl Consensus {
    pub fn new(me: [u8; 32]) -> Self {
        Consensus {
            me,
            term: 0,
            notary: None,
            notary_since: 0,
            notary_last_seen: 0,
            members: BTreeMap::new(),
            member_since: BTreeMap::new(),
            tally: BTreeMap::new(),
            seed: None,
            last_elect: Vec::new(),
            heard_term: 0,
            last_elect_at: 0,
        }
    }

    /// Машина выборов узла со своим ключом (seed): умеет слать пульс и голосовать сама.
    pub fn with_seed(seed: [u8; 32]) -> Self {
        let mut c = Consensus::new(crypto::ed_pub(&seed));
        c.seed = Some(seed);
        c
    }

    pub fn me(&self) -> [u8; 32] {
        self.me
    }

    pub fn live_count(&self, now: i64) -> usize {
        self.live(now).len()
    }

    /// Последний принятый итог выборов — раздаётся новым узлам.
    pub fn last_elect(&self) -> &[u8] {
        &self.last_elect
    }

    /// Свой пульс: "SCHB1" ‖ K32 key ‖ u64 ts ‖ S64 sig. Себя тоже отмечаем живым.
    pub fn heartbeat(&mut self, now: i64) -> Vec<u8> {
        let seed = match self.seed {
            Some(s) => s,
            None => return Vec::new(),
        };
        self.note_member(self.me, now);
        let mut w = Writer::new();
        w.fixed(b"SCHB2").fixed(&self.me).u64(now as u64).u64(self.term);
        let unsigned = w.into_vec();
        let sig = crypto::ed_sign(&seed, &unsigned);
        let mut out = unsigned;
        out.extend_from_slice(&sig);
        out
    }

    /// Чужой пульс: проверить подпись и свежесть (±60 с), отметить узел живым.
    pub fn add_heartbeat(&mut self, raw: &[u8], now: i64) -> bool {
        let mut r = Reader::new(raw);
        if r.magic("SCHB2").is_err() {
            return false;
        }
        let key: [u8; 32] = match r.fixed(32).ok().and_then(|v| v.try_into().ok()) {
            Some(k) => k,
            None => return false,
        };
        let ts = match r.u64() {
            Ok(t) => t as i64,
            Err(_) => return false,
        };
        let peer_term = match r.u64() {
            Ok(t) => t,
            Err(_) => return false,
        };
        let signed = r.pos;
        let sig = match r.fixed(64) {
            Ok(s) => s,
            Err(_) => return false,
        };
        if r.done().is_err() || (now - ts).abs() > 60_000 {
            return false;
        }
        if !crypto::ed_verify(&key, &raw[..signed], &sig) {
            return false;
        }
        self.note_member(key, now);
        if peer_term > self.heard_term {
            self.heard_term = peer_term;
        }
        true
    }

    /// Проголосовать самому: вернуть (голос, итог), итог — если мой голос добрал кворум.
    pub fn vote_self(&mut self, now: i64) -> Option<(Vec<u8>, Option<Vec<u8>>)> {
        let seed = self.seed?;
        let vote = self.make_vote(now, &seed)?;
        let elect = self.add_vote(&vote, now);
        Some((vote, elect))
    }

    pub fn term(&self) -> u64 {
        self.term
    }
    pub fn notary(&self) -> Option<[u8; 32]> {
        self.notary
    }
    pub fn is_notary(&self, key: &[u8; 32]) -> bool {
        self.notary.as_ref() == Some(key)
    }

    /// Отметить узел живым (увидели его объявление/ответ). Нотариуса — ещё и как «на связи».
    pub fn note_member(&mut self, key: [u8; 32], now: i64) {
        let was_live = self.members.get(&key).map_or(false, |&t| now - t <= MEMBER_WINDOW_MS);
        if !was_live {
            self.member_since.insert(key, now); // аптайм считаем заново после перерыва
        }
        self.members.insert(key, now);
        if self.notary == Some(key) {
            self.notary_last_seen = now;
        }
    }

    /// Узел пригоден в нотариусы: на связи и с подтверждённым аптаймом (не мигающая нода).
    fn eligible(&self, key: &[u8; 32], now: i64) -> bool {
        let live = self.members.get(key).map_or(false, |&t| now - t <= MEMBER_WINDOW_MS);
        let uptime = self.member_since.get(key).map_or(0, |&s| now - s);
        // A phone with no reachable peers must be able to run its own notary.
        let solo_self = *key == self.me && self.live(now).len() == 1;
        live && (uptime >= MIN_UPTIME_MS || solo_self)
    }

    fn live(&self, now: i64) -> Vec<[u8; 32]> {
        self.members
            .iter()
            .filter(|(_, &t)| now - t <= MEMBER_WINDOW_MS)
            .map(|(k, _)| *k)
            .collect()
    }

    fn quorum(&self, now: i64) -> usize {
        let n = self.live(now).len().max(1);
        n / 2 + 1
    }

    /// Детерминированный кандидат на терм: наименьший sha256(key ‖ term) среди живых.
    fn pick(&self, now: i64, term: u64) -> Option<[u8; 32]> {
        self.members
            .keys()
            .filter(|k| self.eligible(k, now))
            .cloned()
            .min_by(|a, b| {
                let ha = crypto::sha256(&[&a[..], &term.to_be_bytes()].concat());
                let hb = crypto::sha256(&[&b[..], &term.to_be_bytes()].concat());
                ha.cmp(&hb)
            })
    }

    /// Нужны ли выборы: нет нотариуса, молчит > 10 с, или наступили новые сутки.
    pub fn needs_election(&self, now: i64) -> bool {
        match self.notary {
            None => !self.live(now).is_empty(),
            Some(n) => {
                // Перевыборы: нотариус молчит > 10 с, новые сутки, или для текущего состава
                // законный нотариус уже другой (слияние «островов») — но не чаще кулдауна, чтобы не штормить.
                // Отставшие узлы догоняют не выборами, а принятием готового итога (см. tick + apply_elect).
                now - self.notary_last_seen > SILENCE_MS
                    || day_index(now) != day_index(self.notary_since)
                    || (self.pick(now, self.term) != Some(n)
                        && now - self.last_elect_at > ELECTION_COOLDOWN_MS)
            }
        }
    }

    pub fn next_term(&self) -> u64 {
        self.term.max(self.heard_term) + 1
    }

    /// Есть узел с бОльшим сроком — мы отстали (надо забрать и применить его итог выборов).
    pub fn behind(&self) -> bool {
        self.heard_term > self.term
    }

    /// Сформировать свой голос за детерминированного кандидата на следующий терм (если я живой участник).
    pub fn make_vote(&self, now: i64, my_seed: &[u8; 32]) -> Option<Vec<u8>> {
        let term = self.next_term();
        let candidate = self.pick(now, term)?;
        Some(build_vote(my_seed, term, &candidate, now))
    }

    /// Принять чужой голос. Возвращает Some(Elect) когда набрался кворум — его рассылают и применяют.
    pub fn add_vote(&mut self, raw: &[u8], now: i64) -> Option<Vec<u8>> {
        let v = parse_vote(raw)?;
        if v.term <= self.term {
            return None; // голос за уже прошедший терм
        }
        // голосующий — участник сети; отметим его живым
        self.note_member(v.voter, now);
        // кандидат должен совпадать с детерминированным выбором на этот терм (иначе раскол)
        if self.pick(now, v.term) != Some(v.candidate) {
            return None;
        }
        let quorum = self.quorum(now);
        let per_cand = self.tally.entry(v.term).or_default();
        let voters = per_cand.entry(v.candidate).or_default();
        voters.insert(v.voter, v.sig);
        if voters.len() >= quorum {
            let endorsers: Vec<([u8; 32], [u8; 64])> =
                voters.iter().map(|(k, s)| (*k, *s)).collect();
            return Some(build_elect(v.term, &v.candidate, &endorsers));
        }
        None
    }

    /// Применить итог выборов: проверить кворум и подписи, принять нового нотариуса (больший терм).
    pub fn apply_elect(&mut self, raw: &[u8], now: i64) -> bool {
        let e = match parse_elect(raw) {
            Some(e) => e,
            None => return false,
        };
        if e.term <= self.term {
            return false; // старый/текущий терм — возвращение смещённого нотариуса отбрасывается
        }
        let msg = elect_msg(e.term, &e.notary);
        let mut seen = std::collections::BTreeSet::new();
        for (voter, sig) in &e.endorsers {
            if !seen.insert(*voter) {
                return false; // дубль голосующего
            }
            if !crypto::ed_verify(voter, &msg, sig) {
                return false;
            }
            self.members.entry(*voter).or_insert(now); // эндорсеры — участники
        }
        let notary_live = self
            .members
            .get(&e.notary)
            .map_or(false, |&t| now - t <= MEMBER_WINDOW_MS);
        // Принять итог, если набран кворум ИЛИ избранный нотариус сейчас на связи
        // (новый/отставший узел перенимает живого нотариуса без новых выборов — это убирает шторм).
        if seen.len() < self.quorum(now) && !notary_live {
            return false;
        }
        self.last_elect_at = now;
        self.term = e.term;
        if e.term > self.heard_term {
            self.heard_term = e.term;
        }
        self.last_elect = raw.to_vec();
        self.notary = Some(e.notary);
        self.notary_since = now;
        self.notary_last_seen = now;
        // старые накопленные голоса больше не нужны
        self.tally.retain(|t, _| *t > self.term);
        true
    }

    /// Удобный доступ: я ли сейчас нотариус.
    pub fn i_am_notary(&self) -> bool {
        self.notary == Some(self.me)
    }
}
