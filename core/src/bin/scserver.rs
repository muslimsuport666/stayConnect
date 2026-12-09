//! Нотариус-сервер на общем Rust-ядре (sccore): тот же движок журнала, что и на телефонах.
//! Минимальный HTTP без внешних зависимостей. Журнал хранится в файле (append), при старте читается.
//!
//! Эндпоинты (как у Go-сервера и телефонного StorageServer):
//!   GET  /n/v1/info        — ключ нотариуса и параметры сети
//!   POST /n/v1/challenge   — одноразовый nonce для регистрации
//!   POST /n/v1/tx          — подписать заявку, вернуть запись журнала
//!   GET  /n/v1/ledger?from=N — записи журнала с номера N
//!
//! Переменные окружения: SC_PORT (8090), SC_DATA (каталог данных, по умолчанию текущий), SC_ADMIN (hex ключа админа).
//! Не входит (в отличие от Go-сервера): p2p-обход, кластер/Raft, аппаратная аттестация.

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::Mutex;

use sccore::binfmt::{to_hex, Reader, Writer};
use sccore::Engine;

struct Store {
    eng: Engine,
    rows: Vec<Vec<u8>>,
    ledger_path: PathBuf,
}

fn main() {
    let data = std::env::var("SC_DATA").unwrap_or_else(|_| ".".into());
    let dir = PathBuf::from(&data);
    let _ = std::fs::create_dir_all(&dir);
    let port: u16 = std::env::var("SC_PORT").ok().and_then(|p| p.parse().ok()).unwrap_or(8090);
    // Адрес привязки: 127.0.0.1 по умолчанию; 0.0.0.0 — чтобы подключаться из локальной сети.
    let host = std::env::var("SC_HOST").unwrap_or_else(|_| "127.0.0.1".into());

    // Ключ нотариуса: файл из 32 байт, иначе сгенерировать и сохранить.
    let key_path = dir.join("scserver.key");
    let seed = load_or_make_key(&key_path);
    // Админ сети: из SC_ADMIN (hex) или сам нотариус (владелец).
    let admin_hex = std::env::var("SC_ADMIN").ok().filter(|s| s.len() == 64).unwrap_or_else(|| {
        to_hex(&sccore::crypto::ed_pub(&seed))
    });

    let mut eng = Engine::new(seed, admin_hex.clone());
    let ledger_path = dir.join("scserver-ledger.bin");
    let rows = read_ledger(&ledger_path);
    eng.load(&rows);
    let notary_hex = eng.notary_hex.clone();
    let last = eng.last_seq();

    let store = Mutex::new(Store { eng, rows, ledger_path });
    let store: &'static Mutex<Store> = Box::leak(Box::new(store));

    println!("scserver: notary {}  admin {}  seq {}  on {}:{}", notary_hex, admin_hex, last, host, port);

    let listener = TcpListener::bind((host.as_str(), port)).expect("bind");
    for conn in listener.incoming() {
        let Ok(stream) = conn else { continue };
        std::thread::spawn(move || {
            let _ = serve(stream, store);
        });
    }
}

fn load_or_make_key(path: &PathBuf) -> [u8; 32] {
    if let Ok(b) = std::fs::read(path) {
        if b.len() == 32 {
            let mut s = [0u8; 32];
            s.copy_from_slice(&b);
            return s;
        }
    }
    let mut s = [0u8; 32];
    let _ = getrandom::getrandom(&mut s);
    let _ = std::fs::write(path, &s);
    s
}

/// Журнал в файле: подряд uv(len) ‖ raw для каждой записи.
fn read_ledger(path: &PathBuf) -> Vec<Vec<u8>> {
    let Ok(data) = std::fs::read(path) else { return Vec::new() };
    let mut r = Reader::new(&data);
    let mut out = Vec::new();
    while r.has_more() {
        match r.bytes(256 * 1024) {
            Ok(rec) => out.push(rec),
            Err(_) => break,
        }
    }
    out
}

fn append_ledger(path: &PathBuf, raw: &[u8]) {
    if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(path) {
        let mut w = Writer::new();
        w.bytes(raw);
        let _ = f.write_all(&w.into_vec());
    }
}

struct Resp {
    code: u16,
    body: Vec<u8>,
}
fn resp(code: u16, body: Vec<u8>) -> Resp {
    Resp { code, body }
}

fn serve(mut stream: TcpStream, store: &'static Mutex<Store>) -> std::io::Result<()> {
    stream.set_read_timeout(Some(std::time::Duration::from_secs(15)))?;
    let mut reader = BufReader::new(stream.try_clone()?);

    let mut line = String::new();
    if reader.read_line(&mut line)? == 0 {
        return Ok(());
    }
    let mut parts = line.split_whitespace();
    let method = parts.next().unwrap_or("").to_string();
    let target = parts.next().unwrap_or("").to_string();

    let mut length = 0usize;
    loop {
        let mut h = String::new();
        if reader.read_line(&mut h)? == 0 {
            break;
        }
        let t = h.trim_end();
        if t.is_empty() {
            break;
        }
        if let Some(v) = t.to_ascii_lowercase().strip_prefix("content-length:") {
            length = v.trim().parse().unwrap_or(0);
        }
    }
    let mut body = vec![0u8; length.min(4 * 1024 * 1024)];
    reader.read_exact(&mut body)?;

    let path = target.split('?').next().unwrap_or("");
    let query = target.split('?').nth(1).unwrap_or("");
    let r = route(&method, path, query, &body, store);

    let head = format!(
        "HTTP/1.1 {} X\r\nContent-Type: application/octet-stream\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        r.code,
        r.body.len()
    );
    stream.write_all(head.as_bytes())?;
    stream.write_all(&r.body)?;
    stream.flush()
}

fn route(method: &str, path: &str, query: &str, body: &[u8], store: &Mutex<Store>) -> Resp {
    match (method, path) {
        ("GET", "/n/v1/info") => resp(200, store.lock().unwrap().eng.info()),
        ("POST", "/n/v1/challenge") => resp(200, store.lock().unwrap().eng.challenge()),
        ("POST", "/n/v1/tx") => {
            let mut s = store.lock().unwrap();
            match s.eng.submit(body) {
                Ok(raw) => {
                    s.rows.push(raw.clone());
                    append_ledger(&s.ledger_path, &raw);
                    resp(200, raw)
                }
                Err(rej) => resp(rej.code, rej.msg.into_bytes()),
            }
        }
        ("GET", "/n/v1/ledger") => {
            let from = query
                .split('&')
                .find_map(|kv| kv.strip_prefix("from="))
                .and_then(|v| v.parse::<u64>().ok())
                .unwrap_or(1)
                .max(1);
            let s = store.lock().unwrap();
            let mut w = Writer::new();
            let slice: Vec<&Vec<u8>> = s
                .rows
                .iter()
                .filter(|raw| seq_of(raw) >= from)
                .take(500)
                .collect();
            w.uv(slice.len() as u64);
            for raw in slice {
                w.bytes(raw);
            }
            resp(200, w.into_vec())
        }
        _ => resp(404, b"not found".to_vec()),
    }
}

/// Номер записи журнала из raw (SCL1 или SCL2).
fn seq_of(raw: &[u8]) -> u64 {
    sccore::wire::parse_entry(raw).map(|e| e.seq).unwrap_or(0)
}
