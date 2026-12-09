//! Источники данных для наполнения таблицы.
//!
//! Три источника:
//!   * Room-база приложения (SQLite, таблица networks);
//!   * CSV со списком сетей (MAC, название, пароль) — как в приложении;
//!   * текст: одно значение в строке.
//!
//! Каждый источник даёт строки: MAC, название, пароль и кто отправил.

use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};

use crate::row::Row;
use crate::table::{AddOutcome, Table};
use crate::{Error, Result};

/// Что импортируем.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Filter {
    /// И пароли, и MAC.
    Any,
    /// Только строки с паролем.
    Password,
    /// Только строки с MAC.
    Mac,
}

impl Filter {
    /// Разобрать фильтр из командной строки.
    pub fn parse(s: &str) -> Option<Filter> {
        match s.trim().to_lowercase().as_str() {
            "any" | "all" | "все" => Some(Filter::Any),
            "pw" | "pass" | "password" | "пароль" => Some(Filter::Password),
            "mac" | "macs" | "mac-адрес" => Some(Filter::Mac),
            _ => None,
        }
    }

    fn allows(self, row: &Row) -> bool {
        match self {
            Filter::Any => true,
            Filter::Password => !row.password.is_empty(),
            Filter::Mac => row.mac.is_some(),
        }
    }
}

/// Откуда берём данные.
#[derive(Clone, Debug)]
pub enum Source {
    /// Room-база приложения (SQLite).
    Db(PathBuf),
    /// CSV со списком сетей: MAC, название, пароль.
    Csv(PathBuf),
    /// Текст: одно значение в строке.
    Text(PathBuf),
    /// Стандартный ввод.
    Stdin,
}

/// Итог импорта.
#[derive(Clone, Copy, Debug, Default)]
pub struct ImportStats {
    /// Сколько значений встретили.
    pub seen: u64,
    /// Сколько строк добавили в таблицу.
    pub added: u64,
    /// Сколько оказалось повторами.
    pub duplicates: u64,
    /// Сколько не прошли проверку формата.
    pub invalid: u64,
}

/// Импортировать источники в таблицу. Отправитель строк — author.
pub fn import(
    table: &mut Table,
    filter: Filter,
    author: [u8; 32],
    sources: &[Source],
) -> Result<ImportStats> {
    let mut st = ImportStats::default();
    for src in sources {
        match src {
            Source::Db(p) => import_db(table, filter, author, p, &mut st)?,
            Source::Csv(p) => import_csv(table, filter, author, p, &mut st)?,
            Source::Text(p) => import_text(table, filter, author, p, &mut st)?,
            Source::Stdin => import_stdin(table, filter, author, &mut st)?,
        }
    }
    Ok(st)
}

fn add_row(
    table: &mut Table,
    filter: Filter,
    row: &Row,
    st: &mut ImportStats,
) -> Result<()> {
    st.seen += 1;
    if !filter.allows(row) {
        return Ok(());
    }
    match table.add_row(row) {
        Ok(AddOutcome::Added) => st.added += 1,
        Ok(AddOutcome::Duplicate) => st.duplicates += 1,
        Err(Error::Invalid(_)) => st.invalid += 1,
        Err(e) => return Err(e),
    }
    Ok(())
}

// --- Room-база ---

fn import_db(
    table: &mut Table,
    filter: Filter,
    author: [u8; 32],
    path: &Path,
    st: &mut ImportStats,
) -> Result<()> {
    let conn = rusqlite::Connection::open_with_flags(path, rusqlite::OpenFlags::SQLITE_OPEN_READ_WRITE)
        .or_else(|_| {
            rusqlite::Connection::open_with_flags(path, rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY)
        })
        .map_err(|e| Error::Invalid(format!("не открыть базу {}: {e}", path.display())))?;
    let (name, cols) = find_networks_table(&conn)?;
    let sel_mac = if cols.iter().any(|c| c == "bssid") { "bssid" } else { "NULL" };
    let sel_ssid = if cols.iter().any(|c| c == "ssid") { "ssid" } else { "NULL" };
    let sel_pw = if cols.iter().any(|c| c == "password") { "password" } else { "NULL" };
    let sel_del = if cols.iter().any(|c| c == "deleted") { "deleted" } else { "NULL" };
    let sql = format!(
        "SELECT {sel_mac}, {sel_ssid}, {sel_pw}, {sel_del} FROM {}",
        quote_ident(&name)
    );
    let mut stmt = conn.prepare(&sql)?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let mac: Option<String> = row.get(0)?;
        let ssid: Option<String> = row.get(1)?;
        let password: Option<String> = row.get(2)?;
        let deleted: rusqlite::types::Value = row.get(3)?;
        if is_deleted(&deleted) {
            continue;
        }
        let mac = mac.unwrap_or_default();
        let mac = mac.trim();
        let ssid = ssid.unwrap_or_default();
        let password = password.unwrap_or_default();
        if mac.is_empty() && password.is_empty() {
            continue;
        }
        let row = Row::new(Row::parse_mac(mac), &ssid, &password, author);
        add_row(table, filter, &row, st)?;
    }
    Ok(())
}

fn is_deleted(v: &rusqlite::types::Value) -> bool {
    use rusqlite::types::Value;
    match v {
        Value::Integer(i) => *i != 0,
        Value::Real(f) => *f != 0.0,
        Value::Text(s) => !(s.is_empty() || s.eq_ignore_ascii_case("false") || s == "0"),
        _ => false,
    }
}

/// Найти таблицу с колонками password/bssid: сперва networks, потом любую.
fn find_networks_table(conn: &rusqlite::Connection) -> Result<(String, Vec<String>)> {
    let mut names: Vec<String> = Vec::new();
    {
        let mut stmt = conn.prepare("SELECT name FROM sqlite_master WHERE type = 'table'")?;
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            if let Ok(name) = row.get::<_, String>(0) {
                names.push(name);
            }
        }
    }
    let mut ordered: Vec<String> = Vec::new();
    for n in &names {
        if n.eq_ignore_ascii_case("networks") {
            ordered.push(n.clone());
        }
    }
    for n in &names {
        if !n.eq_ignore_ascii_case("networks") {
            ordered.push(n.clone());
        }
    }
    for name in ordered {
        let cols = table_columns(conn, &name)?;
        let has_pw = cols.iter().any(|c| c == "password");
        let has_mac = cols.iter().any(|c| c == "bssid");
        if has_pw || has_mac {
            return Ok((name, cols));
        }
    }
    Err(Error::Invalid(
        "в базе нет таблицы с колонками password/bssid".into(),
    ))
}

fn table_columns(conn: &rusqlite::Connection, table: &str) -> Result<Vec<String>> {
    let sql = format!("PRAGMA table_info({})", quote_ident(table));
    let mut stmt = conn.prepare(&sql)?;
    let mut rows = stmt.query([])?;
    let mut cols = Vec::new();
    while let Some(row) = rows.next()? {
        if let Ok(name) = row.get::<_, String>(1) {
            cols.push(name.to_lowercase());
        }
    }
    Ok(cols)
}

fn quote_ident(name: &str) -> String {
    format!("\"{}\"", name.replace('"', "\"\""))
}

// --- CSV ---

fn import_csv(
    table: &mut Table,
    filter: Filter,
    author: [u8; 32],
    path: &Path,
    st: &mut ImportStats,
) -> Result<()> {
    let text = fs::read_to_string(path)
        .map_err(|e| Error::Invalid(format!("не прочитать {}: {e}", path.display())))?;
    let records = parse_csv(&text);
    let (roles, data_from) = match detect_roles(&records) {
        Some((roles, at)) => (roles, at + 1),
        None => (
            Roles {
                mac: Some(0),
                ssid: Some(1),
                password: Some(2),
            },
            0,
        ),
    };
    for row in records.iter().skip(data_from) {
        if row.iter().all(|c| c.trim().is_empty()) {
            continue;
        }
        let mac = roles
            .mac
            .and_then(|i| row.get(i))
            .map(|s| s.trim())
            .unwrap_or("");
        let ssid = roles
            .ssid
            .and_then(|i| row.get(i))
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        let password = roles
            .password
            .and_then(|i| row.get(i))
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        if mac.is_empty() && password.is_empty() {
            continue;
        }
        let row = Row::new(Row::parse_mac(mac), &ssid, &password, author);
        add_row(table, filter, &row, st)?;
    }
    Ok(())
}

/// Роли колонок CSV.
#[derive(Clone, Copy, Debug)]
struct Roles {
    mac: Option<usize>,
    ssid: Option<usize>,
    password: Option<usize>,
}

/// Найти строку заголовка и роли колонок (как в приложении).
fn detect_roles(records: &[Vec<String>]) -> Option<(Roles, usize)> {
    for (i, row) in records.iter().take(3).enumerate() {
        if let Some(roles) = roles_of(row) {
            return Some((roles, i));
        }
    }
    None
}

fn roles_of(row: &[String]) -> Option<Roles> {
    let mut mac = None;
    let mut ssid = None;
    let mut password = None;
    for (index, cell) in row.iter().enumerate() {
        let key = header_key(cell);
        if mac.is_none() && MAC_ALIASES.contains(&key.as_str()) {
            mac = Some(index);
        } else if ssid.is_none() && SSID_ALIASES.contains(&key.as_str()) {
            ssid = Some(index);
        } else if password.is_none() && PASSWORD_ALIASES.contains(&key.as_str()) {
            password = Some(index);
        }
    }
    let known = [mac, ssid, password].iter().filter(|x| x.is_some()).count();
    if known < 2 {
        return None;
    }
    if row.iter().any(|c| Row::parse_mac(c).is_some()) {
        return None;
    }
    Some(Roles {
        mac,
        ssid,
        password,
    })
}

/// Имя колонки без пробелов, знаков и регистра.
fn header_key(cell: &str) -> String {
    cell.trim()
        .to_lowercase()
        .chars()
        .filter(|c| c.is_alphanumeric())
        .collect()
}

const MAC_ALIASES: &[&str] = &[
    "bssid",
    "mac",
    "macaddress",
    "macadress",
    "macaddr",
    "macap",
    "hwaddr",
    "hardwareaddress",
    "deviceid",
    "devaddr",
    "адресmac",
    "macадрес",
    "мак",
    "hwадрес",
];

const SSID_ALIASES: &[&str] = &[
    "ssid",
    "name",
    "network",
    "networkname",
    "wifiname",
    "wifisname",
    "wifi",
    "essid",
    "title",
    "имя",
    "название",
    "сеть",
    "имясети",
    "названиесети",
    "наименование",
    "названиеwifi",
    "наименованиесети",
    "имяwifi",
];

const PASSWORD_ALIASES: &[&str] = &[
    "password",
    "pass",
    "passwd",
    "pwd",
    "passphrase",
    "key",
    "psk",
    "secret",
    "пароль",
    "парольwifi",
    "wifipassword",
    "парольсети",
    "wifiпароль",
    "код",
    "ключ",
];

/// Разобрать CSV: разделитель определяется сам, кавычки учитываются.
pub fn parse_csv(text: &str) -> Vec<Vec<String>> {
    let delim = detect_delimiter(text);
    let mut records: Vec<Vec<String>> = Vec::new();
    let mut row: Vec<String> = Vec::new();
    let mut field = String::new();
    let mut in_quotes = false;
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        if in_quotes {
            if c == '"' {
                if chars.peek() == Some(&'"') {
                    chars.next();
                    field.push('"');
                } else {
                    in_quotes = false;
                }
            } else {
                field.push(c);
            }
            continue;
        }
        match c {
            '"' => in_quotes = true,
            '\r' => {}
            '\n' => {
                row.push(std::mem::take(&mut field));
                records.push(std::mem::take(&mut row));
            }
            c if c == delim => {
                row.push(std::mem::take(&mut field));
            }
            c => field.push(c),
        }
    }
    if !field.is_empty() || !row.is_empty() {
        row.push(field);
        records.push(row);
    }
    records
}

/// Разделитель: табуляция, запятая или точка с запятой — по большему числу
/// вхождений вне кавычек.
fn detect_delimiter(text: &str) -> char {
    let mut best = ',';
    let mut best_count = 0usize;
    for d in ['\t', ',', ';'] {
        let mut count = 0usize;
        let mut in_quotes = false;
        for c in text.chars() {
            match c {
                '"' => in_quotes = !in_quotes,
                c if c == d && !in_quotes => count += 1,
                _ => {}
            }
            if count > best_count {
                best_count = count;
                best = d;
            }
        }
    }
    best
}

// --- Текст ---

fn import_text(
    table: &mut Table,
    filter: Filter,
    author: [u8; 32],
    path: &Path,
    st: &mut ImportStats,
) -> Result<()> {
    let text = fs::read_to_string(path)
        .map_err(|e| Error::Invalid(format!("не прочитать {}: {e}", path.display())))?;
    add_lines(table, filter, author, &text, st)
}

fn import_stdin(
    table: &mut Table,
    filter: Filter,
    author: [u8; 32],
    st: &mut ImportStats,
) -> Result<()> {
    let mut text = String::new();
    std::io::stdin().read_to_string(&mut text)?;
    add_lines(table, filter, author, &text, st)
}

fn add_lines(
    table: &mut Table,
    filter: Filter,
    author: [u8; 32],
    text: &str,
    st: &mut ImportStats,
) -> Result<()> {
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mac = Row::parse_mac(line);
        let row = match mac {
            Some(_) => Row::new(mac, "", "", author),
            None => Row::new(None, "", line, author),
        };
        add_row(table, filter, &row, st)?;
    }
    Ok(())
}
