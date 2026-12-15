use sccore::binfmt::{to_hex, Writer};
use sccore::crypto;
use sccore::wire::{self, tx};
use sccore::Engine;

fn tx_request(seed: &[u8; 32], ty: u32, body: &[u8]) -> Vec<u8> {
    let actor = crypto::ed_pub(seed);
    let signature = crypto::ed_sign(seed, &wire::actor_message(ty, &actor, body));
    let mut w = Writer::new();
    w.u8(ty)
        .fixed(&actor)
        .bytes(body)
        .fixed(&signature)
        .bytes(&[]);
    w.into_vec()
}

fn register_body(box_key: &[u8; 32], device: &[u8; 32], nonce: &[u8]) -> Vec<u8> {
    let mut w = Writer::new();
    w.fixed(box_key).fixed(device).u8(1).bytes(nonce);
    w.into_vec()
}

fn admin_body(target: &[u8; 32], nonce: &[u8]) -> Vec<u8> {
    let mut w = Writer::new();
    w.fixed(target).u8(1).bytes(&[]).bytes(nonce);
    w.into_vec()
}

fn admin_commitment(member: &[u8; 32], secret: &[u8; 32]) -> [u8; 32] {
    let mut bytes = b"SCADMC1".to_vec();
    bytes.extend_from_slice(member);
    bytes.extend_from_slice(secret);
    crypto::sha256(&bytes)
}

fn admin_keys_body(
    epoch: u32,
    sign: &[u8; 32],
    box_key: &[u8; 32],
    envelopes: &[&[u8]],
    vault: &[u8],
    nonce: &[u8],
    proof: &[u8],
    commitments: &[[u8; 32]],
    leave: &[u8],
) -> Vec<u8> {
    let mut w = Writer::new();
    w.u32(epoch as u64)
        .fixed(sign)
        .fixed(box_key)
        .uv(envelopes.len() as u64);
    for envelope in envelopes {
        w.bytes(envelope);
    }
    w.bytes(vault)
        .bytes(nonce)
        .bytes(proof)
        .uv(commitments.len() as u64);
    for commitment in commitments {
        w.fixed(commitment);
    }
    w.bytes(leave);
    w.into_vec()
}

fn lib_keys_body(epoch: u32, box_key: &[u8; 32], vault: &[u8], nonce: &[u8]) -> Vec<u8> {
    let mut w = Writer::new();
    w.u32(epoch as u64)
        .fixed(box_key)
        .uv(0)
        .bytes(vault)
        .bytes(nonce);
    w.into_vec()
}

#[test]
fn distributed_admin_genesis_and_followup_transactions_are_supported() {
    let notary_seed = [7u8; 32];
    let admin_seed = [9u8; 32];
    let admin = crypto::ed_pub(&admin_seed);
    let admin_hex = to_hex(&admin);
    let mut engine = Engine::new(notary_seed, admin_hex.clone());

    let register = register_body(&[2; 32], &[3; 32], &[4; 16]);
    engine
        .submit(&tx_request(&admin_seed, tx::REGISTER, &register))
        .expect("register bootstrap admin");

    let group_seed = [11u8; 32];
    let group_sign = crypto::ed_pub(&group_seed);
    let group_box = [12u8; 32];
    let secret = [13u8; 32];
    let commitment = admin_commitment(&admin, &secret);
    let mut proof_message = b"SCGEN1".to_vec();
    proof_message.extend_from_slice(&group_sign);
    proof_message.extend_from_slice(&group_box);
    let mut proof = admin.to_vec();
    proof.extend_from_slice(&crypto::ed_sign(&admin_seed, &proof_message));

    let admin_keys = admin_keys_body(
        1,
        &group_sign,
        &group_box,
        &[&[21; 48]],
        &[22; 64],
        &[23; 16],
        &proof,
        &[commitment],
        &[],
    );
    engine
        .submit(&tx_request(&group_seed, tx::ADMIN_KEYS, &admin_keys))
        .expect("bootstrap admin group");

    let lib_box = [24u8; 32];
    engine
        .submit(&tx_request(
            &group_seed,
            tx::LIB_KEYS,
            &lib_keys_body(1, &lib_box, &[25; 64], &[26; 16]),
        ))
        .expect("initialize library keys");

    let mut nodes = Writer::new();
    let node_sign = crypto::ed_pub(&[27; 32]);
    nodes
        .uv(1)
        .bytes(b"node-1")
        .bytes(b"http://[200::1]:7700")
        .bytes(b"http://[200::1]:7700")
        .fixed(&node_sign)
        .bytes(&[28; 16]);
    engine
        .submit(&tx_request(
            &group_seed,
            tx::NOTARY_NODES,
            &nodes.into_vec(),
        ))
        .expect("set notary nodes");

    let rows: Vec<Vec<u8>> = (1..=engine.last_seq())
        .map(|seq| engine.entry(seq).expect("committed entry"))
        .collect();
    let mut replayed = Engine::new(notary_seed, admin_hex);
    replayed.load(&rows);

    let attacker_seed = [31u8; 32];
    let update = lib_keys_body(2, &[32; 32], &[33; 64], &[34; 16]);
    assert_eq!(
        replayed
            .submit(&tx_request(&attacker_seed, tx::LIB_KEYS, &update))
            .unwrap_err()
            .code,
        403
    );
    replayed
        .submit(&tx_request(
            &group_seed,
            tx::LIB_KEYS,
            &lib_keys_body(2, &[32; 32], &[33; 64], &[35; 16]),
        ))
        .expect("replayed group can rotate library keys");
}

#[test]
fn admin_group_removal_requires_the_member_leave_signature() {
    let notary_seed = [41u8; 32];
    let admin_seed = [42u8; 32];
    let admin = crypto::ed_pub(&admin_seed);
    let admin_hex = to_hex(&admin);
    let mut engine = Engine::new(notary_seed, admin_hex.clone());
    engine
        .submit(&tx_request(
            &admin_seed,
            tx::REGISTER,
            &register_body(&[43; 32], &[44; 32], &[45; 16]),
        ))
        .unwrap();

    let second_admin_seed = [60u8; 32];
    let second_admin = crypto::ed_pub(&second_admin_seed);
    engine
        .submit(&tx_request(
            &second_admin_seed,
            tx::REGISTER,
            &register_body(&[61; 32], &[62; 32], &[63; 16]),
        ))
        .unwrap();
    engine
        .submit(&tx_request(
            &admin_seed,
            tx::ADMIN,
            &admin_body(&second_admin, &[64; 16]),
        ))
        .unwrap();

    let group_seed = [46u8; 32];
    let group_sign = crypto::ed_pub(&group_seed);
    let group_box = [47u8; 32];
    let secret = [48u8; 32];
    let commitment = admin_commitment(&admin, &secret);
    let second_secret = [65u8; 32];
    let second_commitment = admin_commitment(&second_admin, &second_secret);
    let mut proof_message = b"SCGEN1".to_vec();
    proof_message.extend_from_slice(&group_sign);
    proof_message.extend_from_slice(&group_box);
    let mut proof = admin.to_vec();
    proof.extend_from_slice(&crypto::ed_sign(&admin_seed, &proof_message));
    let genesis = admin_keys_body(
        1,
        &group_sign,
        &group_box,
        &[&[49; 48], &[66; 48]],
        &[50; 64],
        &[51; 16],
        &proof,
        &[commitment, second_commitment],
        &[],
    );
    engine
        .submit(&tx_request(&group_seed, tx::ADMIN_KEYS, &genesis))
        .unwrap();

    let rotated_seed = [52u8; 32];
    let rotated_sign = crypto::ed_pub(&rotated_seed);
    let invalid_rotation = admin_keys_body(
        2,
        &rotated_sign,
        &[53; 32],
        &[&[54; 48]],
        &[55; 64],
        &[56; 16],
        &[],
        &[second_commitment],
        &[],
    );
    assert_eq!(
        engine
            .submit(&tx_request(&group_seed, tx::ADMIN_KEYS, &invalid_rotation))
            .unwrap_err()
            .code,
        403
    );

    let mut leave_message = b"SCLEAVE1".to_vec();
    leave_message.extend_from_slice(&2u32.to_be_bytes());
    let mut leave = admin.to_vec();
    leave.extend_from_slice(&secret);
    leave.extend_from_slice(&crypto::ed_sign(&admin_seed, &leave_message));
    let valid_rotation = admin_keys_body(
        2,
        &rotated_sign,
        &[53; 32],
        &[&[54; 48]],
        &[55; 64],
        &[58; 16],
        &[],
        &[second_commitment],
        &leave,
    );
    engine
        .submit(&tx_request(&group_seed, tx::ADMIN_KEYS, &valid_rotation))
        .expect("member-signed departure");
}
