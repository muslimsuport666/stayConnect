//! Тесты радужной таблицы: дедупликация, поиск, целостность, шардинг, синхронизация.

use std::fs;
use std::path::PathBuf;
use std::time::Duration;

use scrainbow::format::Kind;
use scrainbow::hash::{hash_password, normalize_mac, sha256_hex};
use scrainbow::import::{import, Filter, Source};
use scrainbow::shard;
use scrainbow::sync;
use scrainbow::table::{AddOutcome, Table, TableView};

fn tmp_path(name: &str) -> PathBuf {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    std::env::temp_dir().join(format!("rainbow-test-{name}-{}-{nanos}", std::process::id()))
}

fn fresh(name: &str) -> (PathBuf, Table) {
    let path = tmp_path(name);
    let table = Table::create(&path).unwrap();
    (path, table)
}

#[test]
fn одинаковый_пароль_попадает_в_таблицу_один_раз() {
    let (path, mut table) = fresh("dedup");
    assert_eq!(table.add(Kind::Password, "same").unwrap(), AddOutcome::Added);
    assert_eq!(
        table.add(Kind::Password, "same").unwrap(),
        AddOutcome::Duplicate
    );
    table.commit().unwrap();

    let view = TableView::open(&path).unwrap();
    assert_eq!(view.stats().entries, 1);
    assert_eq!(view.stats().passwords, 1);
    assert_eq!(view.stats().macs, 0);
}

#[test]
fn все_формы_mac_схлопываются_в_одну_запись() {
    let (path, mut table) = fresh("mac");
    table.add(Kind::Mac, "aa:bb:cc:dd:ee:01").unwrap();
    table.add(Kind::Mac, "AA-BB-CC-DD-EE-01").unwrap();
    table.add(Kind::Mac, "aabbccddee01").unwrap();
    table.commit().unwrap();

    let view = TableView::open(&path).unwrap();
    assert_eq!(view.stats().entries, 1);
    assert_eq!(view.stats().macs, 1);
    let hit = view.lookup_value(Kind::Mac, "aa-bb-cc-dd-ee-01").unwrap().unwrap();
    assert_eq!(hit.value, "AA:BB:CC:DD:EE:01");
    assert_eq!(normalize_mac("00:00:00:00:00:00"), None);
}

#[test]
fn поиск_идёт_по_хешу_и_по_значению() {
    let (path, mut table) = fresh("lookup");
    table.add(Kind::Password, "wifi-pass-2024").unwrap();
    table.add(Kind::Mac, "AA:BB:CC:DD:EE:FF").unwrap();
    table.commit().unwrap();

    let view = TableView::open(&path).unwrap();
    let hash = hash_password("wifi-pass-2024");
    let hit = view.lookup_hash(&hash).unwrap().unwrap();
    assert_eq!(hit.kind, Kind::Password);
    assert_eq!(hit.value, "wifi-pass-2024");
    assert_eq!(sha256_hex(&hash), sha256_hex(&hit.hash));

    let hit = view.lookup_value(Kind::Password, "wifi-pass-2024").unwrap().unwrap();
    assert_eq!(hit.value, "wifi-pass-2024");
    assert!(view.lookup_value(Kind::Password, "нет-такого").unwrap().is_none());
}

#[test]
fn хеш_совпадает_с_ядром_проекта() {
    let data = "пароль сети";
    assert_eq!(
        sccore::crypto::sha256(data.as_bytes()),
        hash_password(data)
    );
}

#[test]
fn таблица_растёт_и_индекс_пересобирается() {
    let (path, mut table) = fresh("grow");
    for i in 0..4000 {
        table.add(Kind::Password, &format!("pass-{i:06}")).unwrap();
    }
    table.commit().unwrap();

    let view = TableView::open(&path).unwrap();
    assert_eq!(view.stats().entries, 4000);
    view.verify().unwrap();
    for i in [0usize, 1999, 3999] {
        let value = format!("pass-{i:06}");
        let hit = view.lookup_value(Kind::Password, &value).unwrap().unwrap();
        assert_eq!(hit.value, value);
    }
    // Новые записи после пересборки индекса тоже находятся.
    let mut table = Table::open(&path).unwrap();
    table.add(Kind::Password, "pass-добавлен").unwrap();
    table.commit().unwrap();
    let view = TableView::open(&path).unwrap();
    assert_eq!(view.stats().entries, 4001);
    assert!(view
        .lookup_value(Kind::Password, "pass-добавлен")
        .unwrap()
        .is_some());
}

#[test]
fn проверка_ловит_испорченные_данные() {
    let (path, mut table) = fresh("verify");
    table.add(Kind::Password, "значение-для-проверки").unwrap();
    table.commit().unwrap();

    let view = TableView::open(&path).unwrap();
    view.verify().unwrap();

    // Портим байт в блобе — проверка обязана это заметить.
    let mut bytes = fs::read(&path).unwrap();
    let len = bytes.len();
    bytes[len - 10] ^= 0xff;
    fs::write(&path, &bytes).unwrap();
    let view = TableView::open(&path).unwrap();
    assert!(view.verify().is_err());
}

#[test]
fn нарезка_на_части_и_обратная_сборка_дают_то_же_самое() {
    let (path, mut table) = fresh("shard");
    for i in 0..500 {
        table.add(Kind::Password, &format!("p{i:04}")).unwrap();
        table.add(Kind::Mac, &format!("AA:BB:CC:DD:{:02X}:{:02X}", i / 256, i % 256)).unwrap();
    }
    table.commit().unwrap();

    let dir = tmp_path("shards");
    let infos = shard::shard(&path, &dir, 4).unwrap();
    assert_eq!(infos.len(), 4);
    let total: u64 = infos.iter().map(|i| i.entries).sum();
    assert_eq!(total, 1000);

    let merged = tmp_path("merged");
    let stats = shard::merge(&dir, &merged).unwrap();
    assert_eq!(stats.entries, 1000);

    let a = TableView::open(&path).unwrap();
    let b = TableView::open(&merged).unwrap();
    for hit in a.hits() {
        let hit = hit.unwrap();
        assert_eq!(
            b.lookup_hash(&hit.hash).unwrap().map(|h| h.value),
            Some(hit.value)
        );
    }
}

#[test]
fn слияние_идемпотентно() {
    let (path_a, mut a) = fresh("merge-a");
    let (path_b, mut b) = fresh("merge-b");
    a.add(Kind::Password, "общий").unwrap();
    a.add(Kind::Password, "только-в-a").unwrap();
    b.add(Kind::Password, "общий").unwrap();
    b.add(Kind::Password, "только-в-b").unwrap();
    a.commit().unwrap();
    b.commit().unwrap();

    let view_b = TableView::open(&path_b).unwrap();
    let added = a.merge_view(&view_b).unwrap();
    a.commit().unwrap();
    assert_eq!(added, 1); // «общий» уже был

    let view_a = TableView::open(&path_a).unwrap();
    assert_eq!(view_a.stats().entries, 3);
}

#[test]
fn импорт_из_csv_понимает_заголовок_и_разделители() {
    let (path, mut table) = fresh("csv");
    let csv = tmp_path("nets.csv");
    fs::write(
        &csv,
        "MAC;SSID;Password\nAA:BB:CC:DD:EE:01;Дом;пароль-дома\nAA:BB:CC:DD:EE:02;Офис;пароль-дома\n",
    )
    .unwrap();
    let st = import(&mut table, Filter::Any, &[Source::Csv(csv)]).unwrap();
    assert_eq!(st.added, 3);
    assert_eq!(st.duplicates, 1); // «пароль-дома» повторился
    table.commit().unwrap();

    let view = TableView::open(&path).unwrap();
    assert_eq!(view.stats().passwords, 1);
    assert_eq!(view.stats().macs, 2);
}

#[test]
fn импорт_из_room_базы_берёт_пароли_и_mac() {
    let (path, mut table) = fresh("db");
    let db = tmp_path("stayconnect.db");
    {
        let conn = rusqlite::Connection::open(&db).unwrap();
        conn.execute(
            "CREATE TABLE networks (id INTEGER PRIMARY KEY, ssid TEXT, password TEXT, bssid TEXT, deleted INTEGER)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO networks (ssid, password, bssid, deleted) VALUES ('Дом', 'пароль-дома', 'AA:BB:CC:DD:EE:01', 0)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO networks (ssid, password, bssid, deleted) VALUES ('Удалённая', 'пароль', 'AA:BB:CC:DD:EE:02', 1)",
            [],
        )
        .unwrap();
    }
    let st = import(&mut table, Filter::Any, &[Source::Db(db)]).unwrap();
    assert_eq!(st.added, 2); // удалённая запись пропущена
    table.commit().unwrap();

    let view = TableView::open(&path).unwrap();
    assert_eq!(view.stats().passwords, 1);
    assert_eq!(view.stats().macs, 1);
    assert!(view.lookup_value(Kind::Password, "пароль").unwrap().is_none());
}

#[test]
fn хаб_раздаёт_таблицу_узлам() {
    let (hub_path, mut hub) = fresh("hub");
    hub.add(Kind::Password, "на-хабе").unwrap();
    hub.commit().unwrap();

    let addr = "127.0.0.1:18791";
    let token = "test-token-42";
    let hub_path_for_thread = hub_path.clone();
    let handle = std::thread::spawn(move || {
        sync::serve(&hub_path_for_thread, addr, Some(token)).unwrap();
    });

    // Ждём, пока хаб поднимется.
    let mut ready = false;
    for _ in 0..50 {
        if std::net::TcpStream::connect(addr).is_ok() {
            ready = true;
            break;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    assert!(ready, "хаб не поднялся");

    let url = format!("http://{addr}/table.rbt");
    let (node_path, mut node) = fresh("node");
    node.add(Kind::Password, "на-узле").unwrap();
    node.commit().unwrap();

    // Узел заливает своё и забирает чужое.
    sync::push(&node_path, &url, Some(token)).unwrap();
    let pulled = sync::pull(&url, &mut node, Some(token)).unwrap();
    node.commit().unwrap();
    assert_eq!(pulled, 1);

    let view = TableView::open(&node_path).unwrap();
    assert_eq!(view.stats().entries, 2);
    assert!(view.lookup_value(Kind::Password, "на-хабе").unwrap().is_some());
    assert!(view.lookup_value(Kind::Password, "на-узле").unwrap().is_some());

    // Без токена сервер не пускает.
    assert!(sync::pull(&url, &mut node, Some("неверный")).is_err());

    drop(handle);
}
