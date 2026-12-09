//! CLI радужной таблицы stayConnect.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::time::Duration;

use scrainbow::format::Kind;
use scrainbow::hash::{normalize_mac, parse_hash, sha256_hex};
use scrainbow::import::{import, Filter, Source};
use scrainbow::shard;
use scrainbow::sync;
use scrainbow::table::{Table, TableView};
use scrainbow::Stats;

fn main() -> ExitCode {
    let argv: Vec<String> = std::env::args().skip(1).collect();
    match run(&argv) {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("ошибка: {e}");
            ExitCode::FAILURE
        }
    }
}

const HELP: &str = "радужная таблица stayConnect: хеш -> значение (пароли и MAC)

Использование:
  rainbow create <файл>                       создать пустую таблицу
  rainbow add <файл> [источники...]           добавить значения в таблицу
  rainbow watch <файл> --db <база>            следить за базой и дополнять таблицу
  rainbow lookup <файл> <хеш|значение>        найти значение по хешу или по значению
  rainbow lookup-shards <каталог> <хеш>       найти значение в наборе частей
  rainbow list <файл>                         показать записи
  rainbow stats <файл>                        сводка по таблице
  rainbow verify <файл>                       проверить целостность
  rainbow shard <файл> --out <каталог>        нарезать на части для раздачи
  rainbow manifest <каталог> [--out <файл>]   описать части (размер и SHA-256)
  rainbow merge <каталог> --out <файл>        собрать части обратно
  rainbow serve <файл> [--addr host:port]     хаб синхронизации (по умолчанию 127.0.0.1:8787)
  rainbow pull <файл> --url <адрес>           забрать таблицу с хаба и влить
  rainbow push <файл> --url <адрес>           залить свою таблицу на хаб
  rainbow sync <файл> --url <адрес>           двусторонняя синхронизация с хабом
  rainbow sync <файл> --from <файл|каталог>   влить чужую таблицу или части с диска

Источники для add и watch:
  --db <путь>     Room-база приложения (SQLite, таблица networks)
  --csv <путь>    CSV со списком сетей: MAC, название, пароль
  --text <путь>   текст: одно значение в строке
  --stdin         значения из стандартного ввода

Общие ключи:
  --kind any|pw|mac   что брать (по умолчанию any)
  --limit N           сколько записей показать (для list)
  --offset N          пропустить первые N записей (для list)
  --count N           сколько частей делать (для shard, по умолчанию 8)
  --interval N        как часто опрашивать базу в watch, секунд (по умолчанию 5)
  --value             аргумент lookup — это значение, а не хеш
  --url <адрес>       адрес хаба, например http://192.168.1.10:8787/table.rbt
  --addr host:port    адрес, на котором поднимать хаб
  --token <токен>     токен доступа (или переменная окружения RAINBOW_TOKEN)
  --from <путь>       чужой файл таблицы или каталог с частями
";

fn run(argv: &[String]) -> Result<(), String> {
    if argv.is_empty() || argv[0] == "help" || argv[0] == "--help" || argv[0] == "-h" {
        println!("{HELP}");
        return Ok(());
    }
    let args = Args::parse(&argv[1..]);
    let cmd = argv[0].as_str();
    match cmd {
        "create" => cmd_create(&args),
        "add" => cmd_add(&args),
        "watch" => cmd_watch(&args),
        "lookup" => cmd_lookup(&args),
        "lookup-shards" => cmd_lookup_shards(&args),
        "list" => cmd_list(&args),
        "stats" => cmd_stats(&args),
        "verify" => cmd_verify(&args),
        "shard" => cmd_shard(&args),
        "manifest" => cmd_manifest(&args),
        "merge" => cmd_merge(&args),
        "serve" => cmd_serve(&args),
        "pull" => cmd_pull(&args),
        "push" => cmd_push(&args),
        "sync" => cmd_sync(&args),
        other => Err(format!("неизвестная команда: {other}

{HELP}")),
    }
}

// --- команды ---

fn cmd_create(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let mut table = Table::create(path).map_err(|e| e.to_string())?;
    let stats = table.commit().map_err(|e| e.to_string())?;
    println!("таблица создана: {path}");
    print_stats(&stats);
    Ok(())
}

fn cmd_add(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let filter = filter_of(args)?;
    let mut sources: Vec<Source> = Vec::new();
    for p in args.many("db") {
        sources.push(Source::Db(PathBuf::from(p)));
    }
    for p in args.many("csv") {
        sources.push(Source::Csv(PathBuf::from(p)));
    }
    for p in args.many("text") {
        sources.push(Source::Text(PathBuf::from(p)));
    }
    if args.has("stdin") {
        sources.push(Source::Stdin);
    }
    if sources.is_empty() {
        return Err("нечего импортировать: укажите --db, --csv, --text или --stdin".into());
    }
    let mut table = open_or_create(path)?;
    let st = import(&mut table, filter, &sources).map_err(|e| e.to_string())?;
    let stats = table.commit().map_err(|e| e.to_string())?;
    println!(
        "добавлено: {}, повторов: {}, отброшено: {}",
        st.added, st.duplicates, st.invalid
    );
    print_stats(&stats);
    Ok(())
}

fn cmd_watch(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let db = args.one("db").ok_or("нужен --db с базой приложения")?.to_string();
    let filter = filter_of(args)?;
    let interval = args
        .one("interval")
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(5)
        .max(1);
    println!("слежу за {db}, дополняю {path} каждые {interval} с");
    loop {
        let mut table = open_or_create(path)?;
        let st = import(&mut table, filter, &[Source::Db(PathBuf::from(&db))])
            .map_err(|e| e.to_string())?;
        let stats = table.commit().map_err(|e| e.to_string())?;
        if st.added > 0 {
            println!("добавлено новых значений: {}", st.added);
            print_stats(&stats);
        }
        std::thread::sleep(Duration::from_secs(interval));
    }
}

fn cmd_lookup(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let arg = args.positional.get(1).ok_or("нужен хеш или значение")?;
    let filter = filter_of(args)?;
    let view = TableView::open(path).map_err(|e| e.to_string())?;
    let mut found = false;
    if !args.has("value") {
        if let Some(hash) = parse_hash(arg) {
            if let Some(hit) = view.lookup_hash(&hash).map_err(|e| e.to_string())? {
                print_hit(&hit);
                found = true;
            }
        }
    }
    if !found && filter.allows(Kind::Password) {
        if let Some(hit) = view
            .lookup_value(Kind::Password, arg)
            .map_err(|e| e.to_string())?
        {
            print_hit(&hit);
            found = true;
        }
    }
    if !found && filter.allows(Kind::Mac) && normalize_mac(arg).is_some() {
        if let Some(hit) = view.lookup_value(Kind::Mac, arg).map_err(|e| e.to_string())? {
            print_hit(&hit);
            found = true;
        }
    }
    if !found {
        println!("не найдено");
    }
    Ok(())
}

fn cmd_lookup_shards(args: &Args) -> Result<(), String> {
    let dir = args.positional.first().ok_or("нужен каталог с частями")?;
    let arg = args.positional.get(1).ok_or("нужен хеш или значение")?;
    let filter = filter_of(args)?;
    let hash = parse_hash(arg)
        .or_else(|| {
            if filter.allows(Kind::Password) {
                Some(scrainbow::hash::hash_password(arg))
            } else {
                None
            }
        })
        .ok_or_else(|| "нужен 64-символьный hex-хеш".to_string())?;
    match shard::lookup_shards(Path::new(dir), &hash).map_err(|e| e.to_string())? {
        Some(hit) => {
            print_hit(&hit);
            Ok(())
        }
        None => {
            println!("не найдено");
            Ok(())
        }
    }
}

fn cmd_list(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let filter = filter_of(args)?;
    let offset: usize = args
        .one("offset")
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    let limit: usize = args.one("limit").and_then(|s| s.parse().ok()).unwrap_or(usize::MAX);
    let view = TableView::open(path).map_err(|e| e.to_string())?;
    let mut index = 0usize;
    let mut printed = 0usize;
    for hit in view.hits() {
        let hit = hit.map_err(|e| e.to_string())?;
        index += 1;
        if index <= offset {
            continue;
        }
        if printed >= limit {
            break;
        }
        if !filter.allows(hit.kind) {
            continue;
        }
        println!("{}  {}  {}", sha256_hex(&hit.hash), hit.kind.label(), hit.value);
        printed += 1;
    }
    Ok(())
}

fn cmd_stats(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let view = TableView::open(path).map_err(|e| e.to_string())?;
    print_stats(&view.stats());
    Ok(())
}

fn cmd_verify(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let view = TableView::open(path).map_err(|e| e.to_string())?;
    view.verify().map_err(|e| e.to_string())?;
    println!("целостность в порядке: {path}");
    Ok(())
}

fn cmd_shard(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let out = args.one("out").ok_or("нужен --out с каталогом для частей")?;
    let count: usize = args.one("count").and_then(|s| s.parse().ok()).unwrap_or(8);
    let infos = shard::shard(Path::new(path), Path::new(out), count).map_err(|e| e.to_string())?;
    let manifest = shard::manifest(Path::new(out)).map_err(|e| e.to_string())?;
    std::fs::write(
        Path::new(out).join("manifest.json"),
        manifest.to_json(),
    )
    .map_err(|e| e.to_string())?;
    println!("частей: {}", infos.len());
    for info in &infos {
        println!(
            "  {}  записей: {}  байт: {}  sha256: {}",
            info.file, info.entries, info.bytes, info.sha256
        );
    }
    println!("манифест: {}/manifest.json", out.trim_end_matches('/'));
    Ok(())
}

fn cmd_manifest(args: &Args) -> Result<(), String> {
    let dir = args.positional.first().ok_or("нужен каталог с частями")?;
    let manifest = shard::manifest(Path::new(dir)).map_err(|e| e.to_string())?;
    let json = manifest.to_json();
    match args.one("out") {
        Some(out) => {
            std::fs::write(out, json).map_err(|e| e.to_string())?;
            println!("манифест записан: {out}");
        }
        None => println!("{json}"),
    }
    Ok(())
}

fn cmd_merge(args: &Args) -> Result<(), String> {
    let dir = args.positional.first().ok_or("нужен каталог с частями")?;
    let out = args.one("out").ok_or("нужен --out с файлом таблицы")?;
    let stats = shard::merge(Path::new(dir), Path::new(out)).map_err(|e| e.to_string())?;
    println!("собрано в {out}");
    print_stats(&stats);
    Ok(())
}

fn cmd_serve(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let addr = args.one("addr").unwrap_or("127.0.0.1:8787");
    let token = sync::resolve_token(args.one("token"));
    let _ = open_or_create(path)?;
    sync::serve(Path::new(path), addr, token.as_deref()).map_err(|e| e.to_string())
}

fn cmd_pull(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let url = hub_url(args)?;
    let token = sync::resolve_token(args.one("token"));
    let mut table = open_or_create(path)?;
    let added = sync::pull(&url, &mut table, token.as_deref()).map_err(|e| e.to_string())?;
    let stats = table.commit().map_err(|e| e.to_string())?;
    println!("забрано новых записей: {added}");
    print_stats(&stats);
    Ok(())
}

fn cmd_push(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let url = hub_url(args)?;
    let token = sync::resolve_token(args.one("token"));
    let answer = sync::push(Path::new(path), &url, token.as_deref()).map_err(|e| e.to_string())?;
    println!("хаб принял: {answer}");
    Ok(())
}

fn cmd_sync(args: &Args) -> Result<(), String> {
    let path = args.positional.first().ok_or("нужен путь к таблице")?;
    let token = sync::resolve_token(args.one("token"));
    let mut table = open_or_create(path)?;

    // Влить чужую таблицу или части с диска.
    if let Some(from) = args.one("from") {
        let p = Path::new(from);
        let mut added = 0u64;
        if p.is_dir() {
            for f in shard::shard_files(p).map_err(|e| e.to_string())? {
                let view = TableView::open(&f).map_err(|e| e.to_string())?;
                added += table.merge_view(&view).map_err(|e| e.to_string())?;
            }
        } else {
            let view = TableView::open(p).map_err(|e| e.to_string())?;
            added += table.merge_view(&view).map_err(|e| e.to_string())?;
        }
        let stats = table.commit().map_err(|e| e.to_string())?;
        println!("влито новых записей: {added}");
        print_stats(&stats);
        return Ok(());
    }

    // Двусторонняя синхронизация с хабом.
    let url = hub_url(args)?;
    let pulled = sync::pull(&url, &mut table, token.as_deref()).map_err(|e| e.to_string())?;
    table.commit().map_err(|e| e.to_string())?;
    let pushed = sync::push(Path::new(path), &url, token.as_deref()).map_err(|e| e.to_string())?;
    let stats = table.commit().map_err(|e| e.to_string())?;
    println!("забрано новых: {pulled}; отправлено: {pushed}");
    print_stats(&stats);
    Ok(())
}

/// Адрес таблицы на хабе: пользователь может дать и корень, и полный путь.
fn hub_url(args: &Args) -> Result<String, String> {
    let url = args.one("url").ok_or("нужен --url с адресом хаба")?;
    if url.ends_with('/') {
        Ok(format!("{url}table.rbt"))
    } else if url.ends_with(".rbt") {
        Ok(url.to_string())
    } else {
        Ok(format!("{url}/table.rbt"))
    }
}

// --- вспомогательное ---

fn open_or_create(path: &str) -> Result<Table, String> {
    if Path::new(path).exists() {
        Table::open(path).map_err(|e| e.to_string())
    } else {
        Table::create(path).map_err(|e| e.to_string())
    }
}

fn filter_of(args: &Args) -> Result<Filter, String> {
    match args.one("kind") {
        Some(k) => Filter::parse(k).ok_or_else(|| format!("неизвестный вид: {k}")),
        None => Ok(Filter::Any),
    }
}

fn print_hit(hit: &scrainbow::Hit) {
    println!(
        "найдено: {} = {}   sha256={}",
        hit.kind.label(),
        hit.value,
        sha256_hex(&hit.hash)
    );
}

fn print_stats(stats: &Stats) {
    let ratio = stats.ratio();
    let compression = if ratio <= 0.0 {
        "нет данных".to_string()
    } else if ratio < 1.0 {
        format!("в {:.2} раза меньше", 1.0 / ratio)
    } else {
        "не сжались".to_string()
    };
    println!(
        "записей: {} (паролей: {}, MAC: {}), файл: {} Б, значения: {} Б -> {} Б ({} )",
        stats.entries,
        stats.passwords,
        stats.macs,
        stats.file_bytes,
        stats.raw_bytes,
        stats.comp_bytes,
        compression,
    );
}

/// Разбор аргументов: позиционные и ключи вида --ключ значение.
struct Args {
    positional: Vec<String>,
    flags: HashMap<String, Vec<String>>,
}

impl Args {
    fn parse(argv: &[String]) -> Args {
        let mut positional = Vec::new();
        let mut flags: HashMap<String, Vec<String>> = HashMap::new();
        let mut i = 0usize;
        while i < argv.len() {
            let arg = &argv[i];
            if let Some(name) = arg.strip_prefix("--") {
                if let Some((k, v)) = name.split_once('=') {
                    flags.entry(k.to_string()).or_default().push(v.to_string());
                } else {
                    let takes_value = argv
                        .get(i + 1)
                        .map(|n| !n.starts_with("--"))
                        .unwrap_or(false);
                    if takes_value {
                        flags
                            .entry(name.to_string())
                            .or_default()
                            .push(argv[i + 1].clone());
                        i += 1;
                    } else {
                        flags.entry(name.to_string()).or_default().push(String::new());
                    }
                }
            } else {
                positional.push(arg.clone());
            }
            i += 1;
        }
        Args { positional, flags }
    }

    fn has(&self, key: &str) -> bool {
        self.flags.contains_key(key)
    }

    fn one(&self, key: &str) -> Option<&str> {
        self.flags
            .get(key)
            .and_then(|v| v.first())
            .map(|s| s.as_str())
            .filter(|s| !s.is_empty())
    }

    fn many(&self, key: &str) -> Vec<String> {
        self.flags.get(key).cloned().unwrap_or_default()
    }
}
