use ed25519_dalek::{Signer, SigningKey};
use sccore::binfmt::{to_hex, Writer};
use sccore::crypto;
use sccore::wire::{self, tx};
use sccore::Engine;

fn actor_pub(seed: &[u8; 32]) -> [u8; 32] {
    SigningKey::from_bytes(seed).verifying_key().to_bytes()
}

fn sign(seed: &[u8; 32], msg: &[u8]) -> [u8; 64] {
    SigningKey::from_bytes(seed).sign(msg).to_bytes()
}

/// Собрать подписанную заявку (как txRequest в приложении).
fn tx_request(actor_seed: &[u8; 32], ty: u32, body: &[u8]) -> Vec<u8> {
    let actor = actor_pub(actor_seed);
    let msg = wire::actor_message(ty, &actor, body);
    let sig = sign(actor_seed, &msg);
    let mut w = Writer::new();
    w.u8(ty).fixed(&actor).bytes(body).fixed(&sig).bytes(&[]);
    w.into_vec()
}

fn register_body(box_: &[u8; 32], device: &[u8; 32], nonce: &[u8]) -> Vec<u8> {
    let mut w = Writer::new();
    w.fixed(box_).fixed(device).u8(1).bytes(nonce);
    w.into_vec()
}

#[test]
fn weak_ed25519_public_key_is_rejected() {
    // Identity point: compressed Edwards encoding (1, 0, ..., 0).
    let mut weak = [0u8; 32];
    weak[0] = 1;

    assert!(!crypto::ed_pub_valid(&weak));
    assert!(!crypto::ed_verify(&weak, b"any message", &[0u8; 64]));
}

#[test]
fn actor_message_vector() {
    // "SCQ1" ‖ u8 type ‖ K32 actor ‖ uv(len) ‖ body
    let actor = [0xabu8; 32];
    let body = [1u8, 2, 3];
    let m = wire::actor_message(5, &actor, &body);
    let mut expect = Vec::new();
    expect.extend_from_slice(b"SCQ1");
    expect.push(5);
    expect.extend_from_slice(&actor);
    expect.push(3); // uv len
    expect.extend_from_slice(&body);
    assert_eq!(m, expect);
}

#[test]
fn register_mints_starter_and_signs() {
    let notary_seed = [7u8; 32];
    let actor_seed = [9u8; 32];
    let actor = actor_pub(&actor_seed);
    let admin_hex = to_hex(&actor); // владелец = актор
    let mut eng = Engine::new(notary_seed, admin_hex);

    let body = register_body(&[2u8; 32], &[3u8; 32], &[4u8; 16]);
    let req = tx_request(&actor_seed, tx::REGISTER, &body);
    let raw = eng.submit(&req).expect("register ok");

    // баланс = STARTER (10)
    assert_eq!(eng.balance(&to_hex(&actor)), 10);
    assert_eq!(eng.last_seq(), 1);

    // запись подписана ключом нотариуса и разбирается
    let parsed = wire::parse_entry(&raw).expect("parse");
    assert_eq!(parsed.seq, 1);
    assert_eq!(parsed.ty, tx::REGISTER);
    // подпись нотариуса над телом без последних 64 байт
    let notary_pub = crypto::ed_pub(&notary_seed);
    let signed = &raw[..raw.len() - 64];
    let sig = &raw[raw.len() - 64..];
    assert!(crypto::ed_verify(&notary_pub, signed, sig), "notary sig");
    // prev первой записи — нули
    assert_eq!(parsed.prev, vec![0u8; 32]);
}

#[test]
fn replay_rebuilds_state() {
    let notary_seed = [7u8; 32];
    let actor_seed = [9u8; 32];
    let actor = actor_pub(&actor_seed);
    let admin_hex = to_hex(&actor);

    let mut eng = Engine::new(notary_seed, admin_hex.clone());
    let body = register_body(&[2u8; 32], &[3u8; 32], &[4u8; 16]);
    let raw = eng.submit(&tx_request(&actor_seed, tx::REGISTER, &body)).unwrap();

    // новый движок восстанавливает состояние из журнала
    let mut eng2 = Engine::new(notary_seed, admin_hex);
    eng2.load(&[raw.clone()]);
    assert_eq!(eng2.last_seq(), 1);
    assert_eq!(eng2.balance(&to_hex(&actor)), 10);
}

#[test]
fn read_only_replica_verifies_and_applies_primary_ledger() {
    let notary_seed = [7u8; 32];
    let actor_seed = [9u8; 32];
    let actor = actor_pub(&actor_seed);
    let notary_pub = crypto::ed_pub(&notary_seed);
    let admin_hex = to_hex(&actor);
    let mut primary = Engine::new(notary_seed, admin_hex.clone());
    let body = register_body(&[2u8; 32], &[3u8; 32], &[4u8; 16]);
    let row = primary
        .submit(&tx_request(&actor_seed, tx::REGISTER, &body))
        .unwrap();

    let mut replica = Engine::new_replica(notary_pub, admin_hex);
    replica.append_replica_entry(&row).unwrap();
    assert_eq!(replica.last_seq(), 1);
    assert_eq!(replica.balance(&to_hex(&actor)), 10);
    assert_eq!(
        replica
            .submit(&tx_request(&actor_seed, tx::REGISTER, &body))
            .unwrap_err()
            .code,
        503
    );

    let mut tampered = row;
    let last = tampered.len() - 1;
    tampered[last] ^= 1;
    assert_eq!(replica.append_replica_entry(&tampered).unwrap_err().code, 409);
    let mut empty_replica = Engine::new_replica(notary_pub, to_hex(&actor));
    assert_eq!(empty_replica.append_replica_entry(&tampered).unwrap_err().code, 401);
}

#[test]
fn notary_info_advertises_replica_urls() {
    let mut engine = Engine::new([7u8; 32], to_hex(&[1u8; 32]));
    let urls = vec![
        "http://[200:1::1]:7700".to_string(),
        "http://[200:2::2]:7700".to_string(),
    ];
    engine.set_server_urls(urls.clone());

    let info = engine.info();
    let mut reader = sccore::binfmt::Reader::new(&info);
    reader.fixed(32).unwrap();
    for _ in 0..6 {
        reader.u32().unwrap();
    }
    reader.u8().unwrap();
    assert_eq!(reader.uv().unwrap(), urls.len() as u64);
    let advertised: Vec<String> = (0..urls.len())
        .map(|_| String::from_utf8(reader.bytes(256).unwrap()).unwrap())
        .collect();
    assert_eq!(advertised, urls);
}

#[test]
fn duplicate_nonce_rejected() {
    let notary_seed = [7u8; 32];
    let actor_seed = [9u8; 32];
    let admin = to_hex(&actor_pub(&actor_seed));
    let mut eng = Engine::new(notary_seed, admin);
    let body = register_body(&[2u8; 32], &[3u8; 32], &[4u8; 16]);
    let req = tx_request(&actor_seed, tx::REGISTER, &body);
    assert!(eng.submit(&req).is_ok());
    // повтор той же заявки — уже зарегистрирован (409)
    let err = eng.submit(&req).unwrap_err();
    assert_eq!(err.code, 409);
}

#[test]
fn bad_actor_signature_rejected() {
    let mut eng = Engine::new([7u8; 32], to_hex(&[1u8; 32]));
    let actor_seed = [9u8; 32];
    let body = register_body(&[2u8; 32], &[3u8; 32], &[4u8; 16]);
    let mut req = tx_request(&actor_seed, tx::REGISTER, &body);
    // испортим последний байт подписи участника (она идёт после body, перед вложением)
    let n = req.len();
    req[n - 2] ^= 0xff; // вложение — последний байт (uv=0), портим предпоследний → часть подписи/формата
    assert!(eng.submit(&req).is_err());
}

#[test]
fn shared_ledger_rotating_notary() {
    // Один общий журнал: срок 1 ведёт нотариус A, срок 2 — B, тот же журнал продолжается.
    let a = [1u8; 32];
    let b = [2u8; 32];
    let apub = actor_pub(&a);
    let bpub = actor_pub(&b);
    let admin = to_hex(&apub);

    // A — нотариус срока 1, регистрирует участника.
    let mut ea = Engine::new(a, admin.clone());
    ea.set_term_notary(1, apub);
    ea.set_current_term(1);
    let raw_a = ea
        .submit(&tx_request(&[9u8; 32], tx::REGISTER, &register_body(&[2u8; 32], &[3u8; 32], &[4u8; 16])))
        .unwrap();

    // B реплицировал запись A (проверил против нотариуса срока 1) и стал нотариусом срока 2.
    let mut eb = Engine::new(b, admin.clone());
    eb.set_term_notary(1, apub);
    eb.set_term_notary(2, bpub);
    eb.set_current_term(1);
    eb.load(&[raw_a.clone()]);
    eb.set_current_term(2);
    let raw_b = eb
        .submit(&tx_request(&[10u8; 32], tx::REGISTER, &register_body(&[5u8; 32], &[6u8; 32], &[7u8; 16])))
        .unwrap();

    // Любой узел-проверяющий: знает нотариусов сроков 1 и 2, принимает обе записи одного журнала.
    let mut v = Engine::new([3u8; 32], admin.clone());
    v.set_term_notary(1, apub);
    v.set_term_notary(2, bpub);
    v.load(&[raw_a.clone(), raw_b.clone()]);
    assert_eq!(v.last_seq(), 2);
    assert_eq!(v.balance(&to_hex(&actor_pub(&[9u8; 32]))), 10);
    assert_eq!(v.balance(&to_hex(&actor_pub(&[10u8; 32]))), 10);

    // Смещённый нотариус A подделывает запись в срок 2 — проверяющий её отбрасывает.
    let mut ax = Engine::new(a, admin.clone());
    ax.set_term_notary(2, apub); // локально притворяется нотариусом срока 2
    ax.set_current_term(2);
    let forged = ax
        .submit(&tx_request(&[11u8; 32], tx::REGISTER, &register_body(&[8u8; 32], &[9u8; 32], &[1u8; 16])))
        .unwrap();
    let mut v2 = Engine::new([4u8; 32], admin);
    v2.set_term_notary(2, bpub); // настоящий нотариус срока 2 — B
    v2.set_current_term(2);
    v2.load(&[forged]);
    assert_eq!(v2.last_seq(), 0); // подделка A отброшена
}

#[test]
fn non_notary_cannot_write() {
    // Узел не нотариус текущего срока — писать не может.
    let mut e = Engine::new([5u8; 32], to_hex(&actor_pub(&[5u8; 32])));
    e.set_term_notary(1, actor_pub(&[9u8; 32])); // нотариус срока 1 — другой узел
    e.set_current_term(1);
    let err = e
        .submit(&tx_request(&[9u8; 32], tx::REGISTER, &register_body(&[2u8; 32], &[3u8; 32], &[4u8; 16])))
        .unwrap_err();
    assert_eq!(err.code, 403);
}

fn admin_body(target: &[u8; 32], op: u8, nonce: &[u8]) -> Vec<u8> {
    let mut w = Writer::new();
    w.fixed(target).u8(op as u32).bytes(&[]).bytes(nonce); // target, op, note(пусто), nonce
    w.into_vec()
}

#[test]
fn admin_added_by_admin_and_self_remove_only() {
    let notary_seed = [7u8; 32];
    let admin_seed = [9u8; 32];
    let admin = actor_pub(&admin_seed);
    let admin_hex = to_hex(&admin);
    let mut eng = Engine::new(notary_seed, admin_hex.clone());

    // Регистрируем трёх участников: стартовый админ A, B и C.
    eng.submit(&tx_request(&admin_seed, tx::REGISTER, &register_body(&[2u8; 32], &[3u8; 32], &[1u8; 16]))).unwrap();
    let b_seed = [11u8; 32]; let b = actor_pub(&b_seed); let b_hex = to_hex(&b);
    eng.submit(&tx_request(&b_seed, tx::REGISTER, &register_body(&[4u8; 32], &[5u8; 32], &[2u8; 16]))).unwrap();
    let c_seed = [12u8; 32]; let c = actor_pub(&c_seed); let c_hex = to_hex(&c);
    eng.submit(&tx_request(&c_seed, tx::REGISTER, &register_body(&[6u8; 32], &[7u8; 32], &[3u8; 16]))).unwrap();

    assert!(eng.is_admin(&admin_hex));
    assert!(!eng.is_admin(&b_hex));
    assert!(!eng.is_admin(&c_hex));

    // Не-админ C не может назначить B.
    assert!(eng.submit(&tx_request(&c_seed, tx::ADMIN, &admin_body(&b, 1, &[10u8; 16]))).is_err());
    assert!(!eng.is_admin(&b_hex));

    // Админ A назначает B.
    eng.submit(&tx_request(&admin_seed, tx::ADMIN, &admin_body(&b, 1, &[11u8; 16]))).expect("admin adds B");
    assert!(eng.is_admin(&b_hex));

    // B (уже админ) не может снять другого (A) — только себя.
    assert!(eng.submit(&tx_request(&b_seed, tx::ADMIN, &admin_body(&admin, 0, &[12u8; 16]))).is_err());
    assert!(eng.is_admin(&admin_hex));

    // B снимает сам себя — ок.
    eng.submit(&tx_request(&b_seed, tx::ADMIN, &admin_body(&b, 0, &[13u8; 16]))).expect("self remove");
    assert!(!eng.is_admin(&b_hex));

    // Список админов есть в журнале и восстанавливается при повторной загрузке.
    let rows: Vec<Vec<u8>> = (1..=eng.last_seq()).map(|s| eng.entry(s).unwrap()).collect();
    let mut eng2 = Engine::new(notary_seed, admin_hex.clone());
    eng2.load(&rows);
    assert!(eng2.is_admin(&admin_hex));
    assert!(!eng2.is_admin(&b_hex));
}
