//! Синхронизация таблицы между узлами.
//!
//! Узел-хаб держит свою копию таблицы и отдаёт её по HTTP; любой узел может
//! прислать свою таблицу, хаб вольёт её в свою (объединение по хешу) и
//! отдаст обратно. Так база расходится между всеми: новые записи доходят до
//! всех, повторы отбрасываются, порядок не важен.
//!
//! Токен доступа передаётся заголовком X-Rainbow-Token. Если он задан на
//! сервере, клиент обязан его повторить. Трафик без HTTPS лучше пускать по
//! закрытой сети (Yggdrasil) или через обратный прокси.

use std::fs;
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::table::{Table, TableView};
use crate::{Error, Result};

/// Имя заголовка с токеном.
pub const TOKEN_HEADER: &str = "x-rainbow-token";

/// Токен из аргумента или переменной окружения RAINBOW_TOKEN.
pub fn resolve_token(arg: Option<&str>) -> Option<String> {
    arg.map(|s| s.trim().to_string())
        .or_else(|| std::env::var("RAINBOW_TOKEN").ok())
        .filter(|s| !s.is_empty())
}

/// Распарсить http://host:port/path.
fn parse_url(url: &str) -> Result<(String, u16, String)> {
    let rest = url
        .strip_prefix("http://")
        .ok_or_else(|| Error::Invalid(format!("поддерживается только http://, а не {url}")))?;
    let (authority, path) = match rest.find('/') {
        Some(i) => (&rest[..i], &rest[i..]),
        None => (rest, "/"),
    };
    let (host, port) = match authority.rfind(':') {
        Some(i) => (
            &authority[..i],
            authority[i + 1..]
                .parse::<u16>()
                .map_err(|_| Error::Invalid(format!("неверный порт в {url}")))?,
        ),
        None => (authority, 80),
    };
    let host = host.trim_start_matches('[').trim_end_matches(']');
    Ok((host.to_string(), port, path.to_string()))
}

/// Скачать таблицу с хаба и влить её в локальную. Возвращает число новых записей.
pub fn pull(url: &str, table: &mut Table, token: Option<&str>) -> Result<u64> {
    let (status, body) = request(url, "GET", None, token)?;
    if status != 200 {
        return Err(Error::Invalid(format!(
            "хаб ответил {status}: {}",
            String::from_utf8_lossy(&body)
        )));
    }
    let tmp = temp_path("rainbow-download");
    fs::write(&tmp, &body)?;
    let result = (|| {
        let view = TableView::open(&tmp)?;
        table.merge_view(&view)
    })();
    let _ = fs::remove_file(&tmp);
    result
}

/// Залить локальную таблицу на хаб: хаб вольёт её в свою и раздаст дальше.
pub fn push(table_path: &Path, url: &str, token: Option<&str>) -> Result<String> {
    let data = fs::read(table_path)?;
    let (status, body) = request(url, "PUT", Some(&data), token)?;
    if status != 200 {
        return Err(Error::Invalid(format!(
            "хаб ответил {status}: {}",
            String::from_utf8_lossy(&body)
        )));
    }
    Ok(String::from_utf8_lossy(&body).into_owned())
}

/// Односторонний HTTP-запрос: вернуть (код, тело).
pub fn request(url: &str, method: &str, body: Option<&[u8]>, token: Option<&str>) -> Result<(u16, Vec<u8>)> {
    let (host, port, path) = parse_url(url)?;
    let addr = (host.as_str(), port)
        .to_socket_addrs()?
        .next()
        .ok_or_else(|| Error::Invalid(format!("не разрешился адрес {host}")))?;
    let mut stream = TcpStream::connect(addr)?;
    let mut head = format!(
        "{method} {path} HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: close\r\nUser-Agent: scrainbow/0.1\r\n"
    );
    if let Some(t) = token {
        if !t.is_ascii() || t.contains(['\r', '\n']) {
            return Err(Error::Invalid(
                "токен должен быть из ASCII-символов без переводов строк".into(),
            ));
        }
        head.push_str(&format!("{TOKEN_HEADER}: {t}\r\n"));
    }
    if let Some(b) = body {
        head.push_str(&format!(
            "Content-Type: application/octet-stream\r\nContent-Length: {}\r\n",
            b.len()
        ));
    }
    head.push_str("\r\n");
    stream.write_all(head.as_bytes())?;
    if let Some(b) = body {
        stream.write_all(b)?;
    }
    stream.flush()?;

    let mut buf: Vec<u8> = Vec::new();
    let mut chunk = [0u8; 8192];
    let mut header_end = 0usize;
    loop {
        let n = stream.read(&mut chunk)?;
        if n == 0 {
            break;
        }
        buf.extend_from_slice(&chunk[..n]);
        if let Some(pos) = find(&buf, b"\r\n\r\n") {
            header_end = pos + 4;
            break;
        }
    }
    if header_end == 0 {
        return Err(Error::Invalid("сервер закрыл соединение без ответа".into()));
    }
    let head_text = String::from_utf8_lossy(&buf[..header_end]).into_owned();
    let status = parse_status(&head_text)?;
    let mut body_out = buf[header_end..].to_vec();
    match content_length(&head_text) {
        Some(len) => {
            while body_out.len() < len {
                let n = stream.read(&mut chunk)?;
                if n == 0 {
                    break;
                }
                body_out.extend_from_slice(&chunk[..n]);
            }
            body_out.truncate(len);
        }
        None => {
            // Тело без Content-Length: читаем до конца соединения.
            loop {
                let n = stream.read(&mut chunk)?;
                if n == 0 {
                    break;
                }
                body_out.extend_from_slice(&chunk[..n]);
            }
            if is_chunked(&head_text) {
                body_out = decode_chunked(&body_out)?;
            }
        }
    }
    Ok((status, body_out))
}

/// Разобрать chunked-тело (если сервер не указал Content-Length).
fn decode_chunked(data: &[u8]) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    let mut pos = 0usize;
    loop {
        let rel = find(&data[pos..], b"\r\n")
            .ok_or_else(|| Error::Invalid("chunked-тело оборвано".into()))?;
        let line_end = pos + rel;
        let line = String::from_utf8_lossy(&data[pos..line_end]).into_owned();
        let size_text = line.split(';').next().unwrap_or("").trim();
        let size = usize::from_str_radix(size_text, 16)
            .map_err(|_| Error::Invalid(format!("неверный размер чанка: {line}")))?;
        pos = line_end + 2;
        if size == 0 {
            break;
        }
        if pos + size > data.len() {
            return Err(Error::Invalid("chunked-тело оборвано".into()));
        }
        out.extend_from_slice(&data[pos..pos + size]);
        pos += size + 2;
    }
    Ok(out)
}

/// Тело пришло chunked-кодировкой?
fn is_chunked(head: &str) -> bool {
    head.lines().any(|l| {
        let lower = l.to_ascii_lowercase();
        lower.starts_with("transfer-encoding:") && lower.contains("chunked")
    })
}

/// Поднять хаб синхронизации: он отдаёт свою таблицу и принимает чужие.
pub fn serve(table_path: &Path, addr: &str, token: Option<&str>) -> Result<()> {
    let server = tiny_http::Server::http(addr)
        .map_err(|e| Error::Invalid(format!("не поднять сервер на {addr}: {e}")))?;
    let listen = match server.server_addr() {
        tiny_http::ListenAddr::IP(a) => a.to_string(),
        tiny_http::ListenAddr::Unix(p) => format!("{p:?}"),
    };
    println!("хаб синхронизации: http://{listen}");
    println!("таблица: {}", table_path.display());
    if token.is_none() {
        println!("токен не задан: доступ открыт всем, кто достанет до порта");
    }
    // Цикл на recv, а не на incoming_requests: оборванное соединение не должно
    // останавливать хаб (tiny_http на этом тихо завершает итератор).
    loop {
        match server.recv() {
            Ok(request) => handle(table_path, request, token),
            Err(e) => {
                if e.kind() == std::io::ErrorKind::Interrupted {
                    continue;
                }
                eprintln!("хаб: соединение оборвано: {e}");
            }
        }
    }
}

fn handle(table_path: &Path, mut request: tiny_http::Request, token: Option<&str>) {
    let method = request.method().as_str().to_string();
    let url = request.url().to_string();
    let mut body = Vec::new();
    if method == "PUT" {
        if let Err(e) = request.as_reader().read_to_end(&mut body) {
            respond(request, 400, format!("ошибка чтения тела: {e}"));
            return;
        }
    }
    if let Some(t) = token {
        let given = request
            .headers()
            .iter()
            .find(|h| h.field.equiv(TOKEN_HEADER))
            .map(|h| h.value.clone())
            .unwrap_or_default();
        if given != t {
            respond(request, 401, "нет или неверный токен".into());
            return;
        }
    }
    match (method.as_str(), url.as_str()) {
        ("GET", "/health") => respond(request, 200, "ok".into()),
        ("GET", "/table.rbt") => match fs::read(table_path) {
            Ok(data) => respond_bytes(request, 200, &data),
            Err(e) => respond(request, 500, format!("не прочитать таблицу: {e}")),
        },
        ("GET", "/manifest.json") => match table_manifest(table_path) {
            Ok(json) => respond(request, 200, json),
            Err(e) => respond(request, 500, e.to_string()),
        },
        ("PUT", "/table.rbt") => {
            let tmp = temp_path("rainbow-upload");
            if let Err(e) = fs::write(&tmp, &body) {
                respond(request, 500, format!("не сохранить загрузку: {e}"));
                return;
            }
            let result = (|| -> Result<String> {
                let view = TableView::open(&tmp)?;
                let mut table = Table::open(table_path)?;
                let added = table.merge_view(&view)?;
                let stats = table.commit()?;
                Ok(format!(
                    "{{\"added\":{},\"entries\":{},\"passwords\":{},\"macs\":{}}}",
                    added, stats.entries, stats.passwords, stats.macs
                ))
            })();
            let _ = fs::remove_file(&tmp);
            match result {
                Ok(json) => respond(request, 200, json),
                Err(e) => respond(request, 500, e.to_string()),
            }
        }
        _ => respond(request, 404, "неизвестный путь".into()),
    }
}

/// Описание таблицы для манифеста: сколько записей, размер и SHA-256 файла.
pub fn table_manifest(table_path: &Path) -> Result<String> {
    let view = TableView::open(table_path)?;
    let stats = view.stats();
    let sha = crate::shard::file_sha256(table_path)?;
    Ok(format!(
        "{{\"version\":1,\"entries\":{},\"passwords\":{},\"macs\":{},\"bytes\":{},\"sha256\":\"{}\"}}",
        stats.entries, stats.passwords, stats.macs, stats.file_bytes, sha
    ))
}

fn respond(request: tiny_http::Request, status: u16, body: String) {
    let _ = request.respond(
        tiny_http::Response::from_string(body)
            .with_status_code(status)
            .with_chunked_threshold(usize::MAX),
    );
}

fn respond_bytes(request: tiny_http::Request, status: u16, body: &[u8]) {
    let _ = request.respond(
        tiny_http::Response::from_data(body.to_vec())
            .with_status_code(status)
            .with_chunked_threshold(usize::MAX),
    );
}

/// Временный файл с уникальным именем.
fn temp_path(prefix: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    std::env::temp_dir().join(format!(
        "{prefix}-{}-{nanos}.rbt",
        std::process::id()
    ))
}

fn parse_status(head: &str) -> Result<u16> {
    let first = head.lines().next().unwrap_or("");
    let code = first
        .split_whitespace()
        .nth(1)
        .and_then(|c| c.parse::<u16>().ok())
        .ok_or_else(|| Error::Invalid(format!("непонятный ответ сервера: {first}")))?;
    Ok(code)
}

fn content_length(head: &str) -> Option<usize> {
    for line in head.lines() {
        let lower = line.to_ascii_lowercase();
        if let Some(rest) = lower.strip_prefix("content-length:") {
            return rest.trim().parse::<usize>().ok();
        }
    }
    None
}

fn find(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    haystack
        .windows(needle.len())
        .position(|window| window == needle)
}
