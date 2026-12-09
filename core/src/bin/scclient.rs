//! Крошечный клиент для проверки scserver: регистрирует устройство и читает журнал.
//! Использование: scclient <host> <port>

use std::io::{Read, Write};
use std::net::TcpStream;

use sccore::binfmt::{to_hex, Reader, Writer};
use sccore::{crypto, wire};

fn http(host: &str, port: u16, method: &str, path: &str, body: &[u8]) -> (u16, Vec<u8>) {
    let mut s = TcpStream::connect((host, port)).expect("connect");
    let req = format!(
        "{} {} HTTP/1.1\r\nHost: {}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        method,
        path,
        host,
        body.len()
    );
    s.write_all(req.as_bytes()).unwrap();
    s.write_all(body).unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).unwrap();
    // разделить заголовки и тело
    let sep = b"\r\n\r\n";
    let pos = buf.windows(4).position(|w| w == sep).unwrap_or(0);
    let head = String::from_utf8_lossy(&buf[..pos]).to_string();
    let code = head
        .lines()
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|c| c.parse().ok())
        .unwrap_or(0);
    (code, buf[pos + 4..].to_vec())
}

fn register_request(seed: &[u8; 32], nonce: &[u8]) -> Vec<u8> {
    let actor = crypto::ed_pub(seed);
    // тело REGISTER: box ‖ deviceHash ‖ u8 secLevel ‖ bytes nonce
    let mut b = Writer::new();
    b.fixed(&[0x22u8; 32]).fixed(&[0x33u8; 32]).u8(1).bytes(nonce);
    let body = b.into_vec();
    // подписанная заявка: u8 type ‖ actor ‖ bytes body ‖ sig ‖ bytes attachment
    let sig = crypto::ed_sign(seed, &wire::actor_message(wire::tx::REGISTER, &actor, &body));
    let mut w = Writer::new();
    w.u8(wire::tx::REGISTER).fixed(&actor).bytes(&body).fixed(&sig).bytes(&[]);
    w.into_vec()
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let host = args.get(1).cloned().unwrap_or_else(|| "127.0.0.1".into());
    let port: u16 = args.get(2).and_then(|p| p.parse().ok()).unwrap_or(8090);

    let (c, info) = http(&host, port, "GET", "/n/v1/info", &[]);
    println!("info: HTTP {} notary={}", c, to_hex(&info[..32.min(info.len())]));

    let (c, nonce_raw) = http(&host, port, "POST", "/n/v1/challenge", &[]);
    let nonce = Reader::new(&nonce_raw).bytes(64).unwrap_or_default();
    println!("challenge: HTTP {} nonce {} bytes", c, nonce.len());

    let seed = [0x9au8; 32];
    let req = register_request(&seed, &nonce);
    let (c, out) = http(&host, port, "POST", "/n/v1/tx", &req);
    if c == 200 {
        let e = wire::parse_entry(&out).expect("entry");
        println!("register: HTTP 200  entry seq={} type={} transfers_in_raw_ok", e.seq, e.ty);
    } else {
        println!("register: HTTP {} msg={}", c, String::from_utf8_lossy(&out));
    }

    let (c, led) = http(&host, port, "GET", "/n/v1/ledger?from=1", &[]);
    let mut r = Reader::new(&led);
    let n = r.uv().unwrap_or(0);
    println!("ledger: HTTP {} entries={}", c, n);
}
