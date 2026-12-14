use super::*;
use rusqlite::{params, Connection};

pub fn open(root: &Path, id: &str) -> Result<Connection, String> {
    if id.is_empty() || !id.bytes().all(|b| b.is_ascii_digit()) {
        return Err("无效账号".into());
    }
    let db = Connection::open(root.join(format!("user-{id}.sqlite3"))).map_err(err)?;
    db.execute_batch("PRAGMA journal_mode=WAL;
 BEGIN;
 CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY,v TEXT NOT NULL);
 CREATE TABLE IF NOT EXISTS messages(c TEXT NOT NULL,seq INTEGER NOT NULL,body TEXT NOT NULL,PRIMARY KEY(c,seq));
 PRAGMA user_version=1;
 COMMIT;").map_err(err)?;
    Ok(db)
}
pub fn get(db: &Connection, k: &str) -> Result<Value, String> {
    use rusqlite::OptionalExtension;
    let s: Option<String> = db
        .query_row("SELECT v FROM meta WHERE k=?", [k], |r| r.get(0))
        .optional()
        .map_err(err)?;
    match s {
        Some(x) => serde_json::from_str(&x).map_err(err),
        None => Ok(Value::Null),
    }
}
pub fn put(db: &Connection, k: &str, v: Value) -> Result<(), String> {
    db.execute(
        "INSERT OR REPLACE INTO meta VALUES(?,?)",
        params![k, v.to_string()],
    )
    .map_err(err)?;
    Ok(())
}
fn has(db: &Connection, c: &str, seq: i64) -> Result<bool, String> {
    db.prepare_cached("SELECT 1 FROM messages WHERE c=? AND seq=?")
        .map_err(err)?
        .exists(params![c, seq])
        .map_err(err)
}
/// The cache keeps one contiguous window [floor, cursor] per conversation. The first page saved
/// (normally the latest page, not seq 1) opens it; older pages extend the floor down, newer ones
/// the cursor up. Rows past a gap are stored but stay outside the window until the gap is filled,
/// so the UI never shows a hole and catch-up always starts from `cursor`.
fn save(db: &mut Connection, c: &str, items: Vec<Value>) -> Result<i64, String> {
    let tx = db.transaction().map_err(err)?;
    let key = format!("cursor:{c}");
    let low = format!("floor:{c}");
    let mut pos = get(&tx, &key)?.as_i64().unwrap_or(0);
    let mut floor = get(&tx, &low)?.as_i64().unwrap_or(0);
    let mut lowest = i64::MAX;
    for item in items {
        let seq = item["seq"].as_i64().filter(|s| *s > 0).ok_or("无效序号")?;
        if item["conversationId"] != c {
            return Err("会话不匹配".into());
        }
        lowest = lowest.min(seq);
        tx.execute(
            "INSERT OR IGNORE INTO messages VALUES(?,?,?)",
            params![c, seq, item.to_string()],
        )
        .map_err(err)?;
    }
    if pos == 0 && lowest != i64::MAX {
        floor = lowest;
        pos = lowest;
    }
    if pos > 0 {
        while has(&tx, c, pos + 1)? {
            pos += 1
        }
        while floor > 1 && has(&tx, c, floor - 1)? {
            floor -= 1
        }
    }
    put(&tx, &key, json!(pos))?;
    put(&tx, &low, json!(floor))?;
    tx.commit().map_err(err)?;
    Ok(pos)
}
#[tauri::command]
pub fn save_messages(
    s: State<App>,
    account: String,
    conversation_id: String,
    items: Vec<Value>,
) -> Result<i64, String> {
    save(&mut s.db(&account)?, &conversation_id, items)
}
#[tauri::command]
pub fn cached_messages(
    s: State<App>,
    account: String,
    conversation_id: String,
) -> Result<Value, String> {
    let db = s.db(&account)?;
    let pos = get(&db, &format!("cursor:{conversation_id}"))?
        .as_i64()
        .unwrap_or(0);
    let floor = get(&db, &format!("floor:{conversation_id}"))?
        .as_i64()
        .unwrap_or(1);
    let mut st = db
        .prepare(
            "SELECT body FROM messages WHERE c=? AND seq>=? AND seq<=? ORDER BY seq DESC LIMIT 500",
        )
        .map_err(err)?;
    let mut items = vec![];
    for row in st
        .query_map(params![conversation_id, floor, pos], |r| r.get::<_, String>(0))
        .map_err(err)?
    {
        items.push(serde_json::from_str::<Value>(&row.map_err(err)?).map_err(err)?);
    }
    items.reverse();
    Ok(json!({"items":items,"cursor":pos}))
}
#[tauri::command]
pub fn cached_list(s: State<App>, account: String) -> Result<Value, String> {
    let v = get(&s.db(&account)?, "list")?;
    Ok(if v.is_array() { v } else { json!([]) })
}
#[tauri::command]
pub fn save_list(s: State<App>, account: String, items: Value) -> Result<(), String> {
    put(&s.db(&account)?, "list", items)
}
#[test]
fn gaps_rollback_restart_and_isolation() {
    let root = std::env::temp_dir().join(uuid::Uuid::new_v4().to_string());
    std::fs::create_dir(&root).unwrap();
    let mut db = open(&root, "1").unwrap();
    let m = |seq: i32| json!({"conversationId":"42","seq":seq});
    let floor = |db: &Connection| get(db, "floor:42").unwrap();
    // The latest page (seq 5..6) opens the window without seq 1.
    assert_eq!(save(&mut db, "42", vec![m(6), m(5), m(5)]).unwrap(), 6);
    assert_eq!(floor(&db), 5);
    // A bad row rolls back the whole batch.
    assert!(save(&mut db, "42", vec![m(4), Value::Null]).is_err());
    assert!(!has(&db, "42", 4).unwrap());
    assert_eq!(save(&mut db, "42", vec![]).unwrap(), 6);
    // Past a gap: stored, but outside the window until the gap fills.
    assert_eq!(save(&mut db, "42", vec![m(8)]).unwrap(), 6);
    assert_eq!(save(&mut db, "42", vec![m(7)]).unwrap(), 8);
    // An older page extends the floor down.
    assert_eq!(save(&mut db, "42", vec![m(3), m(4)]).unwrap(), 8);
    assert_eq!(floor(&db), 3);
    assert!(save(&mut db, "42", vec![json!({"conversationId":"7","seq":1})]).is_err());
    drop(db);
    assert_eq!(get(&open(&root, "1").unwrap(), "cursor:42").unwrap(), 8);
    assert!(get(&open(&root, "2").unwrap(), "cursor:42")
        .unwrap()
        .is_null());
    std::fs::remove_dir_all(root).unwrap();
}
