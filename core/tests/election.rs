use sccore::consensus::{parse_elect, Consensus};
use sccore::crypto::ed_pub;

const T0: i64 = 1_700_000_000_000;
// Нотариусом может стать только узел с аптаймом ≥ 60 с (MIN_UPTIME_MS). Поэтому в тестах сначала
// «прогреваем» участников пульсами, и только потом проводим выборы в момент TE.
const TE: i64 = T0 + 61_000;
const SCHED: [i64; 4] = [T0, T0 + 25_000, T0 + 50_000, TE];

fn node(seed_byte: u8) -> ([u8; 32], [u8; 32]) {
    let seed = [seed_byte; 32];
    (seed, ed_pub(&seed))
}

/// Накопить аптайм у набора участников в одной машине (пульс каждые 25 с — без разрывов окна).
fn warm_members(c: &mut Consensus, pubs: &[[u8; 32]]) {
    for &t in &SCHED {
        for p in pubs {
            c.note_member(*p, t);
        }
    }
}

/// Накопить аптайм у двух телефонов через взаимные пульсы.
fn warm_pair(a: &mut Consensus, b: &mut Consensus) {
    for &t in &SCHED {
        let ha = a.heartbeat(t);
        let hb = b.heartbeat(t);
        a.add_heartbeat(&hb, t);
        b.add_heartbeat(&ha, t);
    }
}

/// Собрать голоса узлов и вернуть запись Elect (кворум), применив её ко всем.
fn elect(nodes: &[([u8; 32], [u8; 32])], tally: &mut Consensus, now: i64) -> Vec<u8> {
    let mut result = None;
    for (seed, _pub) in nodes {
        let vote = tally.make_vote(now, seed).expect("eligible candidate exists");
        if let Some(e) = tally.add_vote(&vote, now) {
            result = Some(e);
            break;
        }
    }
    result.expect("quorum reached")
}

#[test]
fn three_nodes_elect_same_notary() {
    let nodes = [node(1), node(2), node(3)];
    let pubs: Vec<[u8; 32]> = nodes.iter().map(|(_, p)| *p).collect();
    let mut cons: Vec<Consensus> = nodes.iter().map(|(_, p)| Consensus::new(*p)).collect();
    for cn in cons.iter_mut() {
        warm_members(cn, &pubs);
    }
    assert!(cons[0].needs_election(TE));

    let e = elect(&nodes, &mut cons[0], TE);
    let parsed = parse_elect(&e).unwrap();

    for cn in cons.iter_mut() {
        assert!(cn.apply_elect(&e, TE));
        assert_eq!(cn.notary(), Some(parsed.notary));
    }
    assert!(nodes.iter().any(|(_, p)| *p == parsed.notary));
}

#[test]
fn unstable_node_cannot_become_notary() {
    // A с аптаймом, B только что появился (аптайм 0) — кандидат только A.
    let a = node(1);
    let b = node(2);
    let mut c = Consensus::new(a.1);
    warm_members(&mut c, &[a.1]); // только A копил аптайм
    c.note_member(b.1, TE); // B появился в момент выборов, аптайма нет
    let e = elect(&[a, b], &mut c, TE);
    let parsed = parse_elect(&e).unwrap();
    assert_eq!(parsed.notary, a.1); // B нестабилен → нотариусом стал A
}

#[test]
fn silence_triggers_reelection() {
    let nodes = [node(1), node(2), node(3)];
    let pubs: Vec<[u8; 32]> = nodes.iter().map(|(_, p)| *p).collect();
    let mut cons = Consensus::new(nodes[0].1);
    warm_members(&mut cons, &pubs);
    let e1 = elect(&nodes, &mut cons, TE);
    assert!(cons.apply_elect(&e1, TE));
    assert_eq!(cons.term(), 1);

    // нотариус молчит > 10 с; остальные продолжают слать пульс
    let non: Vec<[u8; 32]> = pubs.iter().cloned().filter(|p| *p != cons.notary().unwrap()).collect();
    for &t in &[TE + 6_000, TE + 11_000] {
        for p in &non {
            cons.note_member(*p, t);
        }
    }
    let now = TE + 11_000;
    assert!(cons.needs_election(now));
    let non_nodes: Vec<_> = nodes.iter().cloned().filter(|(_, p)| non.contains(p)).collect();
    let e2 = elect(&non_nodes, &mut cons, now);
    assert!(cons.apply_elect(&e2, now));
    assert_eq!(cons.term(), 2);
}

#[test]
fn returning_deposed_notary_is_rejected() {
    let nodes = [node(1), node(2), node(3)];
    let pubs: Vec<[u8; 32]> = nodes.iter().map(|(_, p)| *p).collect();
    let mut cons = Consensus::new(nodes[0].1);
    warm_members(&mut cons, &pubs);
    let e1 = elect(&nodes, &mut cons, TE);
    assert!(cons.apply_elect(&e1, TE));
    let old_notary = cons.notary().unwrap();

    // старый нотариус оффлайн; остальные остаются на связи без разрывов, пока старый не выпадет из окна
    let non: Vec<([u8; 32], [u8; 32])> = nodes.iter().cloned().filter(|(_, p)| *p != old_notary).collect();
    let non_pubs: Vec<[u8; 32]> = non.iter().map(|(_, p)| *p).collect();
    for &t in &[TE + 10_000, TE + 25_000, TE + 35_000] {
        for p in &non_pubs {
            cons.note_member(*p, t);
        }
    }
    let now = TE + 35_000; // старый: молчит 35 с > окна 30 с → не кандидат
    let e2 = elect(&non, &mut cons, now);
    assert!(cons.apply_elect(&e2, now));
    assert_eq!(cons.term(), 2);
    let new_notary = cons.notary().unwrap();
    assert_ne!(new_notary, old_notary);

    // смещённый возвращается со старым итогом (срок 1) — отбрасывается
    assert!(!cons.apply_elect(&e1, now + 1000));
    assert_eq!(cons.notary(), Some(new_notary));
    assert!(!cons.is_notary(&old_notary));
}

#[test]
fn single_node_elects_itself() {
    let a = node(7);
    let mut cons = Consensus::with_seed(a.0);
    let now = T0;
    cons.heartbeat(now);
    assert!(cons.needs_election(now));
    let (_, elect) = cons
        .vote_self(now)
        .expect("single node can vote immediately");
    let e = elect.expect("single-node vote reaches quorum");
    assert!(cons.apply_elect(&e, now));
    assert_eq!(cons.term(), 1);
    assert!(cons.i_am_notary());
}

#[test]
fn multi_node_start_still_requires_uptime() {
    let a = node(8);
    let b = node(9);
    let mut cons = Consensus::with_seed(a.0);
    let mut peer = Consensus::with_seed(b.0);
    let now = T0;
    cons.heartbeat(now);
    assert!(cons.add_heartbeat(&peer.heartbeat(now), now));
    assert!(cons.vote_self(now).is_none());
}

#[test]
fn forged_elect_without_quorum_rejected() {
    let nodes = [node(1), node(2), node(3)];
    let pubs: Vec<[u8; 32]> = nodes.iter().map(|(_, p)| *p).collect();
    let mut cons = Consensus::new(nodes[0].1);
    warm_members(&mut cons, &pubs);
    let vote = cons.make_vote(TE, &nodes[0].0).unwrap();
    assert!(cons.add_vote(&vote, TE).is_none()); // один голос < кворум 2
    assert_eq!(cons.notary(), None);
}

#[test]
fn two_phones_via_heartbeats_and_self_votes() {
    let mut a = Consensus::with_seed([11u8; 32]);
    let mut b = Consensus::with_seed([22u8; 32]);
    warm_pair(&mut a, &mut b);
    assert_eq!(a.live_count(TE), 2);

    let (va, ea) = a.vote_self(TE).unwrap();
    assert!(ea.is_none());
    let (vb, _) = b.vote_self(TE).unwrap();
    let elect = a.add_vote(&vb, TE).or_else(|| b.add_vote(&va, TE)).expect("quorum");
    assert!(a.apply_elect(&elect, TE));
    assert!(b.apply_elect(&elect, TE));
    assert_eq!(a.notary(), b.notary());
    assert!(a.notary() == Some(a.me()) || a.notary() == Some(b.me()));

    let hb = b.heartbeat(TE);
    assert!(!a.add_heartbeat(&hb, TE + 120_000)); // устаревший пульс отклоняется
}

#[test]
fn fresh_node_adopts_existing_notary() {
    let mut a = Consensus::with_seed([1u8; 32]);
    let mut b = Consensus::with_seed([2u8; 32]);
    warm_pair(&mut a, &mut b);
    let (va, _) = a.vote_self(TE).unwrap();
    let (vb, _) = b.vote_self(TE).unwrap();
    let e = a.add_vote(&vb, TE).unwrap();
    a.apply_elect(&e, TE);
    b.apply_elect(&e, TE);
    assert_eq!(a.term(), 1);

    // Новый узел C подключается и забирает готовый итог: нотариус A живой (аптайм C не важен для adopt).
    let mut c = Consensus::with_seed([3u8; 32]);
    let t1 = TE + 2_000;
    c.add_heartbeat(&a.heartbeat(t1), t1);
    c.add_heartbeat(&b.heartbeat(t1), t1);
    assert!(c.apply_elect(a.last_elect(), t1)); // A на связи → принять
    assert_eq!(c.notary(), a.notary());
}

#[test]
fn adopts_live_notary_below_quorum_no_storm() {
    // A один с аптаймом выбрал себя (мандат 1). B видит троих живыми (кворум 2),
    // но принимает ЖИВОГО нотариуса A без новых выборов — это убирает шторм.
    let a = node(1);
    let mut ca = Consensus::with_seed(a.0);
    warm_members(&mut ca, &[a.1]);
    let (_, e) = ca.vote_self(TE).unwrap();
    let elect = e.unwrap();
    assert!(ca.apply_elect(&elect, TE));

    let mut cb = Consensus::with_seed([2u8; 32]);
    let now = TE + 1000;
    cb.note_member(a.1, now);
    cb.note_member(ed_pub(&[9u8; 32]), now);
    assert!(cb.apply_elect(&elect, now)); // эндорсеров 1 < 2, но A живой → принять
    assert_eq!(cb.notary(), Some(a.1));
    assert!(!cb.needs_election(now));
}
