//! Connect JSON for koel.cloud.v1.DictionaryService. Keep only cursors, IDs and hashes
//! beside the editable SQLite rows. Never hold a SQLite transaction over an RPC.
use super::{Client, SessionExpired};
use crate::storage::{normalized_dictionary_identity, unsafe_dictionary_char, DictionaryStore};
use anyhow::{ensure, Context, Result};
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashSet};
use unicode_normalization::UnicodeNormalization;
use uuid::Uuid;

const SYNC: &str = "DictionaryService/Sync";
const STATUS: &str = "DictionaryService/GetStatus";
const DELETE: &str = "DictionaryService/DeleteAll";
static SERIAL: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq)]
#[serde(rename_all = "camelCase", rename_all_fields = "camelCase")]
enum Item {
    Preset {
        name: String,
        #[serde(default)]
        enabled: bool,
    },
    Word {
        #[serde(default)]
        preset_id: String,
        word: String,
        #[serde(default)]
        pronunciation: String,
    },
    Correction {
        #[serde(default)]
        preset_id: String,
        pattern: String,
        replacement: String,
        #[serde(default)]
        enabled: bool,
    },
    ReadyMade {
        slug: String,
        #[serde(default)]
        enabled: bool,
    },
    Deleted {},
}
type Rows = BTreeMap<String, Item>;
type Shadow = BTreeMap<String, (u64, Vec<u8>)>;

fn valid_id(id: &str) -> bool {
    Uuid::parse_str(id).is_ok_and(|v| {
        v.get_version_num() == 4 && v.get_variant() == uuid::Variant::RFC4122 && v.to_string() == id
    })
}
fn valid_text(s: &str, limit: usize) -> bool {
    !s.is_empty()
        && s == s.trim()
        && s.nfc().eq(s.chars())
        && s.chars().count() <= limit
        && !s.chars().any(unsafe_dictionary_char)
}
impl Item {
    fn validate(&self) -> bool {
        let parent = |id: &str| id.is_empty() || valid_id(id);
        match self {
            Self::Word {
                preset_id,
                word,
                pronunciation,
            } => {
                parent(preset_id)
                    && valid_text(word, 100)
                    && (pronunciation.is_empty() || valid_text(pronunciation, 100))
            }
            Self::Correction {
                preset_id,
                pattern,
                replacement,
                ..
            } => parent(preset_id) && valid_text(pattern, 120) && valid_text(replacement, 120),
            Self::Preset { name, .. } => valid_text(name, 40),
            Self::ReadyMade { slug, .. } => valid_text(slug, 100),
            Self::Deleted {} => true,
        }
    }
    fn digest(&self) -> Vec<u8> {
        Sha256::digest(serde_json::to_vec(self).expect("dictionary value")).to_vec()
    }
    fn save(&self, db: &Connection, id: &str) -> Result<()> {
        match self {
            Self::Preset { name, enabled } => {
                db.execute(
                    "INSERT INTO dictionary_presets(uid,name,enabled) VALUES (?,?,?)
                    ON CONFLICT(uid) DO UPDATE SET name=excluded.name,enabled=excluded.enabled",
                    params![id, name, enabled],
                )?;
            }
            Self::Word {
                preset_id,
                word,
                pronunciation,
            } => {
                db.execute("INSERT INTO dictionary(uid,preset_id,word,pronunciation) VALUES (?,?,?,nullif(?,''))
                    ON CONFLICT(uid) DO UPDATE SET preset_id=excluded.preset_id,word=excluded.word,pronunciation=excluded.pronunciation",params![id,preset_id,word,pronunciation])?;
            }
            Self::Correction {
                preset_id,
                pattern,
                replacement,
                enabled,
            } => {
                db.execute("INSERT INTO correction_rules(uid,preset_id,pattern,replacement,enabled) VALUES (?,?,?,?,?)
                    ON CONFLICT(uid) DO UPDATE SET preset_id=excluded.preset_id,pattern=excluded.pattern,replacement=excluded.replacement,enabled=excluded.enabled",params![id,preset_id,pattern,replacement,enabled])?;
            }
            Self::ReadyMade { slug, enabled } => {
                db.execute(
                    "INSERT INTO dictionary_ready(uid,slug,enabled) VALUES (?,?,?)
                    ON CONFLICT(slug) DO UPDATE SET uid=excluded.uid,enabled=excluded.enabled",
                    params![id, slug, enabled],
                )?;
            }
            Self::Deleted {} => {
                for table in [
                    "dictionary",
                    "correction_rules",
                    "dictionary_presets",
                    "dictionary_ready",
                ] {
                    db.execute(&format!("DELETE FROM {table} WHERE uid=?"), [id])?;
                }
            }
        }
        Ok(())
    }
}

fn local(db: &Connection) -> Result<Rows> {
    let mut out = Rows::new();
    let mut stmt = db.prepare("SELECT uid,name,enabled FROM dictionary_presets")?;
    for row in stmt.query_map([], |r| {
        Ok((
            r.get(0)?,
            Item::Preset {
                name: r.get(1)?,
                enabled: r.get(2)?,
            },
        ))
    })? {
        let (id, item) = row?;
        out.insert(id, item);
    }
    let mut stmt =
        db.prepare("SELECT uid,preset_id,word,ifnull(pronunciation,'') FROM dictionary")?;
    for row in stmt.query_map([], |r| {
        Ok((
            r.get(0)?,
            Item::Word {
                preset_id: r.get(1)?,
                word: r.get(2)?,
                pronunciation: r.get(3)?,
            },
        ))
    })? {
        let (id, item) = row?;
        out.insert(id, item);
    }
    let mut stmt =
        db.prepare("SELECT uid,preset_id,pattern,replacement,enabled FROM correction_rules")?;
    for row in stmt.query_map([], |r| {
        Ok((
            r.get(0)?,
            Item::Correction {
                preset_id: r.get(1)?,
                pattern: r.get(2)?,
                replacement: r.get(3)?,
                enabled: r.get(4)?,
            },
        ))
    })? {
        let (id, item) = row?;
        out.insert(id, item);
    }
    let mut stmt = db.prepare("SELECT uid,slug,enabled FROM dictionary_ready")?;
    for row in stmt.query_map([], |r| {
        Ok((
            r.get(0)?,
            Item::ReadyMade {
                slug: r.get(1)?,
                enabled: r.get(2)?,
            },
        ))
    })? {
        let (id, item) = row?;
        out.insert(id, item);
    }
    Ok(out)
}

#[derive(Default, PartialEq)]
struct State {
    owner: Vec<u8>,
    epoch: String,
    cursor: u64,
    last: i64,
    reset: bool,
    generation: u64,
}
fn state(db: &Connection) -> Result<State> {
    db.execute_batch("CREATE TABLE IF NOT EXISTS dictionary_sync (
        singleton INTEGER PRIMARY KEY CHECK(singleton=1),owner BLOB NOT NULL DEFAULT X'',epoch TEXT NOT NULL DEFAULT '',
        cursor INTEGER NOT NULL DEFAULT 0,last INTEGER NOT NULL DEFAULT 0,reset INTEGER NOT NULL DEFAULT 0,generation INTEGER NOT NULL DEFAULT 0);
        INSERT OR IGNORE INTO dictionary_sync(singleton) VALUES (1);
        CREATE TABLE IF NOT EXISTS dictionary_shadow(uid TEXT PRIMARY KEY,revision INTEGER NOT NULL,digest BLOB NOT NULL);")?;
    Ok(db.query_row(
        "SELECT owner,epoch,cursor,last,reset,generation FROM dictionary_sync",
        [],
        |r| {
            Ok(State {
                owner: r.get(0)?,
                epoch: r.get(1)?,
                cursor: r.get(2)?,
                last: r.get(3)?,
                reset: r.get(4)?,
                generation: r.get(5)?,
            })
        },
    )?)
}
fn disable(db: &Connection, reset: bool) -> Result<()> {
    db.execute("UPDATE dictionary_sync SET owner=X'',epoch='',cursor=0,last=0,reset=?,generation=generation+1",[reset])?;
    db.execute("DELETE FROM dictionary_shadow", [])?;
    Ok(())
}
pub(super) fn stop(store: &DictionaryStore) -> Result<()> {
    store.with_transaction(|db| {
        state(db)?;
        disable(db, false)
    })
}

fn shadow(db: &Connection) -> Result<Shadow> {
    Ok(db
        .prepare("SELECT uid,revision,digest FROM dictionary_shadow")?
        .query_map([], |r| Ok((r.get(0)?, (r.get(1)?, r.get(2)?))))?
        .collect::<rusqlite::Result<_>>()?)
}

fn changes(rows: &Rows, known: &Shadow) -> Result<Vec<Value>> {
    let mut out = Vec::new();
    for (id, (rev, _)) in known {
        if !rows.contains_key(id) {
            out.push(json!({"id":id,"baseRevision":rev.to_string(),"deleted":{}}));
        }
    }
    // Parents must precede children even across batch boundaries.
    for parents in [true, false] {
        for (id, item) in rows {
            if matches!(item, Item::Preset { .. }) != parents {
                continue;
            }
            let prior = known.get(id);
            if prior.is_some_and(|(revision, hash)| *revision > 0 && *hash == item.digest()) {
                continue;
            }
            ensure!(valid_id(id) && item.validate(), "invalid");
            let mut change = serde_json::to_value(item)?;
            change["id"] = json!(id);
            change["baseRevision"] = json!(prior.map_or(0, |v| v.0).to_string());
            out.push(change);
        }
    }
    Ok(out)
}
fn uint(v: &Value) -> Result<u64> {
    if v.is_null() {
        return Ok(0);
    }
    if let Some(n) = v.as_u64() {
        return Ok(n);
    }
    Ok(v.as_str().context("revision")?.parse()?)
}

struct Download {
    cursor: u64,
    rows: BTreeMap<String, (u64, Item)>,
    rejected: bool,
}
async fn exchange(
    client: &Client,
    store: &DictionaryStore,
    guard: &State,
    epoch: &str,
    since: u64,
    pending: &[Value],
) -> Result<Download> {
    let mut out = Download {
        cursor: since,
        rows: BTreeMap::new(),
        rejected: false,
    };
    let mut upload = pending.chunks(500);
    let mut batch = upload.next().unwrap_or_default();
    loop {
        store.with_transaction(|db| {
            ensure!(state(db)? == *guard, "cancelled");
            // Remember in-flight creations, even if the response is lost. A local deletion
            // before the next retry still needs a tombstone for that UUID.
            for change in batch {
                if change["baseRevision"] == "0" && change.get("deleted").is_none() {
                    let mut payload = change.clone();
                    let id = payload
                        .as_object_mut()
                        .context("change")?
                        .remove("id")
                        .context("id")?;
                    payload
                        .as_object_mut()
                        .context("change")?
                        .remove("baseRevision");
                    let digest = serde_json::from_value::<Item>(payload)?.digest();
                    db.execute(
                        "INSERT INTO dictionary_shadow(uid,revision,digest) VALUES (?,0,?)
                        ON CONFLICT(uid) DO UPDATE SET digest=excluded.digest WHERE revision=0",
                        params![id.as_str().context("id")?, digest],
                    )?;
                }
            }
            Ok(())
        })?;
        let request = json!({
            "epoch":epoch, "since":out.cursor.to_string(), "changes":batch, "pageSize":500
        });
        let value = client.rpc(SYNC, request, true).await?;
        ensure!(value["epoch"] == epoch, "dictionary_reset");
        out.rejected |= value["rejected"].as_array().is_some_and(|r| !r.is_empty());
        let next = uint(&value["revision"])?;
        ensure!(next >= out.cursor, "cursor");
        for record in value["records"].as_array().into_iter().flatten() {
            let mut value = record.clone();
            let id = value["id"].as_str().context("id")?.to_owned();
            let revision = uint(&value["revision"])?;
            let item = value.as_object_mut().context("record")?;
            item.remove("id");
            item.remove("revision");
            let data: Item = serde_json::from_value(value)?;
            ensure!(
                valid_id(&id) && revision > 0 && revision <= next && data.validate(),
                "record"
            );
            out.rows.insert(id, (revision, data));
        }
        let more = value["more"] == true;
        ensure!(!more || next > out.cursor || !batch.is_empty(), "cursor");
        out.cursor = next;
        if more {
            batch = &[]
        } else if let Some(next) = upload.next() {
            batch = next
        } else {
            return Ok(out);
        }
    }
}

// UUID order makes independent, offline duplicates converge on the same surviving ID.
fn deduplicate(db: &Connection) -> Result<bool> {
    let mut seen = HashSet::new();
    let mut removed = false;
    for (id, item) in local(db)? {
        if let Item::Word {
            preset_id, word, ..
        } = item
        {
            if !seen.insert((preset_id, normalized_dictionary_identity(&word))) {
                db.execute("DELETE FROM dictionary WHERE uid=?", [id])?;
                removed = true;
            }
        }
    }
    Ok(removed)
}

fn apply(
    db: &Connection,
    original: &Rows,
    known: &Shadow,
    reply: &Download,
    replace: bool,
    full: bool,
) -> Result<bool> {
    let mut current = local(db)?;
    if replace {
        // A late edit must never be lost behind a replace confirmation.
        ensure!(current == *original, "changed");
        ensure!(
            reply
                .rows
                .values()
                .any(|(_, row)| matches!(row, Item::Word { .. } | Item::Correction { .. })),
            "empty"
        );
        db.execute_batch("DELETE FROM dictionary; DELETE FROM correction_rules;
            DELETE FROM dictionary_presets; DELETE FROM dictionary_ready; DELETE FROM dictionary_shadow;")?;
        current.clear();
    } else {
        for (id, (revision, hash)) in known {
            if reply.rows.contains_key(id) {
                continue;
            }
            // After tombstone expiry, only unchanged, acknowledged rows disappear.
            // A surviving local edit must retry as a creation, with base revision 0.
            if full && *revision > 0 && current.get(id).is_some_and(|i| i.digest() == *hash) {
                Item::Deleted {}.save(db, id)?;
            }
            if full || (*revision == 0 && !current.contains_key(id)) {
                db.execute("DELETE FROM dictionary_shadow WHERE uid=?", [id])?;
            }
        }
    }
    let mut again = false;
    let mut records: Vec<_> = reply.rows.iter().collect();
    records.sort_by_key(|(_, (revision, _))| *revision);
    for (id, (rev, item)) in records {
        // The service echoes an existing edit when a deletion didn't know its
        // revision. If it is our own lost creation, acknowledge it then retry
        // the local deletion with the actual revision. A different edit wins.
        let lost_creation = !current.contains_key(id)
            && known
                .get(id)
                .is_some_and(|(revision, hash)| *revision == 0 && *hash == item.digest());
        let mut unchanged = replace || (!lost_creation && original.get(id) == current.get(id));
        if let Item::ReadyMade { slug, .. } = item {
            // Different clients can allocate different IDs for the same slug.
            let by_slug = |rows: &Rows| {
                rows.iter().find_map(|(key, i)| match i {
                    Item::ReadyMade { slug: s, enabled } if s == slug => {
                        Some((key.clone(), *enabled))
                    }
                    _ => None,
                })
            };
            if let Some((other, enabled)) = by_slug(&current) {
                if other != *id {
                    db.execute("DELETE FROM dictionary_shadow WHERE uid=?", [&other])?;
                    if by_slug(original) != Some((other, enabled)) {
                        unchanged = false;
                        db.execute(
                            "UPDATE dictionary_ready SET uid=? WHERE slug=?",
                            params![id, slug],
                        )?;
                    }
                }
            }
        }
        if unchanged {
            item.save(db, id)?
        } else {
            again = true
        }
        if matches!(item, Item::Deleted { .. }) {
            db.execute("DELETE FROM dictionary_shadow WHERE uid=?", [id])?;
        } else {
            db.execute(
                "INSERT OR REPLACE INTO dictionary_shadow(uid,revision,digest) VALUES (?,?,?)",
                params![id, rev, item.digest()],
            )?;
        }
    }
    // A deleted preset can still have children created locally since the last sync.
    for table in ["dictionary", "correction_rules"] {
        if db.execute(&format!("UPDATE {table} SET preset_id='' WHERE preset_id<>'' AND preset_id NOT IN (SELECT uid FROM dictionary_presets)"),[])? > 0 { again=true; }
    }
    Ok(deduplicate(db)? || again)
}

fn view(meta: &State) -> Value {
    json!({"state":if meta.reset {"reset"} else if meta.owner.is_empty() {"off"} else {"on"},"last":meta.last})
}

fn identity(client: &Client, username: &str) -> Vec<u8> {
    Sha256::digest(format!("{}\0{}", client.origin, username)).to_vec()
}

async fn run(
    client: &Client,
    store: &DictionaryStore,
    username: &str,
    action: &str,
    confirmed: Option<usize>,
) -> Result<Value> {
    ensure!(!username.is_empty(), "session");
    let owner = identity(client, username);
    let meta = store.with_transaction(|db| {
        let meta = state(db)?;
        if !meta.owner.is_empty() && meta.owner != owner {
            disable(db, false)?;
            return state(db);
        }
        Ok(meta)
    })?;
    if action == "state" || (action == "sync" && meta.owner.is_empty()) {
        return Ok(view(&meta));
    }
    ensure!(
        matches!(action, "sync" | "enable" | "combine" | "replace" | "delete"),
        "action"
    );
    // The account service keys dictionaries by username. Validate with the very same
    // bearer used for the batch, even when the UI has a cached profile for a previous login.
    let session = client
        .rpc("AuthService/GetSession", json!({}), true)
        .await?;
    ensure!(session["username"] == username, "session");
    if action == "delete" {
        client.rpc(DELETE, json!({}), true).await?;
        stop(store)?;
        return Ok(json!({"state":"off"}));
    }
    let initial = action != "sync";
    let replace = action == "replace";
    let (original, known) = store.with_transaction(|db| {
        Ok((
            local(db)?,
            if initial { Shadow::new() } else { shadow(db)? },
        ))
    })?;
    let count = original
        .values()
        .filter(|r| matches!(r, Item::Word { .. } | Item::Correction { .. }))
        .count();
    let epoch = if initial {
        let status = client.rpc(STATUS, json!({}), true).await?;
        let has_account = uint(&status["words"])? + uint(&status["corrections"])? > 0;
        if (action == "enable" && count > 0 && has_account)
            || (replace && (confirmed != Some(count) || !has_account))
        {
            return Ok(json!({"state":"choice","local":count}));
        }
        status["epoch"]
            .as_str()
            .filter(|s| !s.is_empty())
            .context("epoch")?
            .to_owned()
    } else {
        meta.epoch.clone()
    };
    let pending = if replace {
        Vec::new()
    } else {
        changes(&original, &known)?
    };
    let mut full = initial;
    let since = if initial { 0 } else { meta.cursor };
    let mut guard = meta;
    if initial && !replace {
        // Remember consent and epoch before the first write, so a lost reply can be retried
        // without treating a subsequent DeleteAll as an empty account to repopulate.
        guard = store.with_transaction(|db| {
            ensure!(state(db)? == guard, "cancelled");
            disable(db, false)?;
            db.execute(
                "UPDATE dictionary_sync SET owner=?,epoch=?",
                params![owner, epoch],
            )?;
            state(db)
        })?;
    }
    let mut rebuilding = false;
    let reply = match exchange(client, store, &guard, &epoch, since, &pending).await {
        Err(e) if e.to_string() == "full_sync_required" && since > 0 => {
            full = true;
            rebuilding = true;
            exchange(client, store, &guard, &epoch, 0, &[]).await?
        }
        other => other?,
    };
    store.with_transaction(|db| {
        ensure!(state(db)? == guard, "cancelled");
        // Rebuild a stale cursor read-only. Preserve edits queued before that pull,
        // then schedule their upload against the freshly acknowledged revisions.
        let mut baseline = original.clone();
        if rebuilding {
            for change in &pending {
                let id = change["id"].as_str().context("id")?;
                if change.get("deleted").is_some() {
                    baseline.insert(id.to_owned(), Item::Deleted {});
                } else {
                    baseline.remove(id);
                }
            }
        }
        let again = apply(db, &baseline, &known, &reply, replace, full)?
            || (rebuilding && !pending.is_empty());
        db.execute(
            "UPDATE dictionary_sync SET owner=?,epoch=?,cursor=?,last=unixepoch(),reset=0",
            params![owner, epoch, reply.cursor],
        )?;
        let mut result = view(&state(db)?);
        if reply.rejected {
            result["state"] = json!("rejected");
        }
        result["again"] = json!(again && !reply.rejected);
        Ok(result)
    })
}

#[tauri::command]
pub async fn dictionary_sync(
    store: tauri::State<'_, DictionaryStore>,
    api: String,
    username: String,
    action: String,
    confirmed: Option<usize>,
) -> Result<Value, String> {
    if action == "off" {
        return stop(&store)
            .map(|_| json!({"state":"off"}))
            .map_err(|_| "failed".into());
    }
    let _serial = SERIAL.lock().await;
    let mut client = Client::new(&api).map_err(|_| "failed")?;
    if action != "state" {
        client.load_session().await.map_err(|_| "failed")?;
    }
    execute(&client, &store, &username, &action, confirmed).await
}

async fn execute(
    client: &Client,
    store: &DictionaryStore,
    username: &str,
    action: &str,
    confirmed: Option<usize>,
) -> Result<Value, String> {
    match run(client, store, username, action, confirmed).await {
        Ok(value) => Ok(value),
        Err(e) if e.is::<SessionExpired>() || e.to_string() == "session" => {
            stop(store).map_err(|_| "failed")?;
            Err("expired".into())
        }
        Err(e) if e.to_string() == "dictionary_reset" => {
            store
                .with_transaction(|db| disable(db, true))
                .map_err(|_| "failed")?;
            Ok(json!({"state":"reset"}))
        }
        Err(e)
            if e.downcast_ref::<reqwest::Error>()
                .is_some_and(|e| e.is_timeout() || e.is_connect()) =>
        {
            Err("waiting".into())
        }
        Err(_) => Err("failed".into()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::{
        matchers::{header, method, path},
        Mock, MockServer, Request, ResponseTemplate,
    };
    const ID: &str = "00000000-0000-4000-8000-000000000001";
    const SECOND: &str = "00000000-0000-4000-8000-000000000002";

    async fn fixture(words: usize) -> (MockServer, Client, DictionaryStore) {
        let server = MockServer::builder().start().await;
        let mut client = Client::new(&server.uri()).unwrap();
        client.token = Some("fixture".into());
        for (rpc, response) in [
            ("AuthService/GetSession", json!({"username":"a"})),
            (STATUS, json!({"words":words,"epoch":"first"})),
            (DELETE, json!({})),
        ] {
            Mock::given(method("POST"))
                .and(path(format!("/koel.cloud.v1.{rpc}")))
                .and(header("connect-protocol-version", "1"))
                .and(header("authorization", "Bearer fixture"))
                .respond_with(ResponseTemplate::new(200).set_body_json(response))
                .mount(&server)
                .await;
        }
        (
            server,
            client,
            DictionaryStore::new(":memory:".into()).unwrap(),
        )
    }

    async fn sync(server: &MockServer, reply: impl wiremock::Respond + 'static) {
        Mock::given(path(format!("/koel.cloud.v1.{SYNC}")))
            .and(method("POST"))
            .and(header("authorization", "Bearer fixture"))
            .respond_with(reply)
            .mount(server)
            .await;
    }
    fn ok(value: Value) -> ResponseTemplate {
        ResponseTemplate::new(200).set_body_json(value)
    }
    fn first() -> Value {
        json!({"epoch":"first","revision":"1","records":[{"id":ID,"revision":"1","word":{"word":"Alpha"}}]})
    }

    #[tokio::test]
    async fn consent_replace_and_delete_keep_device_data_private() {
        let (server, client, store) = fixture(1).await;
        store.add("Device", None).await.unwrap();
        sync(&server, |req: &Request| {
            let body: Value = req.body_json().unwrap();
            assert_eq!(body["changes"], json!([]));
            ok(first())
        })
        .await;
        assert_eq!(
            execute(&client, &store, "a", "sync", None).await.unwrap()["state"],
            "off"
        );
        assert!(server.received_requests().await.unwrap().is_empty());
        let choice = execute(&client, &store, "a", "enable", None).await.unwrap();
        assert_eq!(choice, json!({"state":"choice","local":1}));
        assert_eq!(
            execute(&client, &store, "a", "replace", Some(2))
                .await
                .unwrap()["state"],
            "choice"
        );
        assert_eq!(store.words().await, ["Device"]);
        execute(&client, &store, "a", "replace", Some(1))
            .await
            .unwrap();
        assert_eq!(store.words().await, ["Alpha"]);
        execute(&client, &store, "a", "delete", None).await.unwrap();
        assert_eq!(store.words().await, ["Alpha"]);
        assert_eq!(
            execute(&client, &store, "a", "state", None).await.unwrap()["state"],
            "off"
        );
    }

    #[tokio::test]
    async fn pages_conflicts_and_account_changes_are_isolated() {
        let (server, client, store) = fixture(2).await;
        sync(&server,|req:&Request| {
            let body:Value=req.body_json().unwrap();
            assert_eq!(body["epoch"],"first");
            assert_eq!(body["pageSize"],500);
            match body["since"].as_str().unwrap(){
                "0"=>{let mut page=first();page["more"]=json!(true);ok(page)}
                "1"=>ok(json!({"epoch":"first","revision":"2","records":[{"id":SECOND,"revision":"2","word":{"word":"ＡLPHA"}}]})),
                "2"=>{
                    assert_eq!(body["changes"],json!([{"id":SECOND,"baseRevision":"2","deleted":{}}]));
                    ok(json!({"epoch":"first","revision":"3","records":[{"id":SECOND,"revision":"3","deleted":{}}]}))
                },
                "3"=>{
                    assert_eq!(body["changes"][0]["baseRevision"],"1");
                    ok(json!({"epoch":"first","revision":"4","records":[{"id":ID,"revision":"4","word":{"word":"Newer"}}]}))
                },
                _=>panic!("unexpected page"),
            }
        }).await;
        assert_eq!(
            execute(&client, &store, "a", "enable", None).await.unwrap()["again"],
            true
        );
        assert_eq!(store.words().await, ["Alpha"]);
        execute(&client, &store, "a", "sync", None).await.unwrap();
        store
            .remove(store.list().await.unwrap()[0].id)
            .await
            .unwrap();
        execute(&client, &store, "a", "sync", None).await.unwrap();
        assert_eq!(store.words().await, ["Newer"]);
        let n = server.received_requests().await.unwrap().len();
        assert_eq!(
            execute(&client, &store, "b", "sync", None).await.unwrap()["state"],
            "off"
        );
        assert_eq!(server.received_requests().await.unwrap().len(), n);
        assert_eq!(
            execute(&client, &store, "b", "enable", None)
                .await
                .unwrap_err(),
            "expired"
        );
    }

    #[tokio::test]
    async fn preset_preferences_only_and_batches_are_bounded() {
        let (server, client, store) = fixture(0).await;
        let id = store.create_preset("Set", None).unwrap();
        store.set_preset_enabled("hk-mtr", true).unwrap();
        let mut db_rows = Rows::new();
        for n in 0..500 {
            db_rows.insert(
                Uuid::new_v4().to_string(),
                Item::Word {
                    word: format!("Fixture{n}"),
                    preset_id: id.clone(),
                    pronunciation: String::new(),
                },
            );
        }
        store
            .with_transaction(|db| {
                for (k, v) in &db_rows {
                    v.save(db, k)?
                }
                Ok(())
            })
            .unwrap();
        sync(&server,|req:&Request| {
            let body:Value=req.body_json().unwrap();
            let start=uint(&body["since"]).unwrap();
            let changes=body["changes"].as_array().unwrap();
            assert_eq!(changes.len(),if start==0{500}else{2});
            if start==0 {assert!(changes[0]["preset"].is_object())}
            let records=changes.iter().enumerate().map(|(i,row)|{
                let mut rec=row.clone();
                if rec["readyMade"].is_object(){assert_eq!(rec["readyMade"],json!({"slug":"hk-mtr","enabled":true}));}
                rec.as_object_mut().unwrap().remove("baseRevision");
                rec["revision"]=json!((start+1+i as u64).to_string());
                rec
            }).collect::<Vec<_>>();
            ok(json!({"epoch":"first","revision":(start+changes.len() as u64).to_string(),"records":records}))
        }).await;
        execute(&client, &store, "a", "enable", None).await.unwrap();
        assert!(store
            .with_transaction(|db| changes(&local(db)?, &shadow(db)?))
            .unwrap()
            .is_empty());
    }

    #[tokio::test]
    async fn expired_cursor_refreshes_but_reset_and_unauthorized_stop_sync() {
        for reason in ["dictionary_reset", "expired"] {
            let (server, client, store) = fixture(1).await;
            let call = std::sync::atomic::AtomicUsize::new(0);
            sync(&server, move |req: &Request| {
                let body: Value = req.body_json().unwrap();
                match call.fetch_add(1, std::sync::atomic::Ordering::Relaxed) {
                    0 => ok(first()),
                    1 => ResponseTemplate::new(400).set_body_json(
                        json!({"message":"full_sync_required","code":"failed_precondition"}),
                    ),
                    2 => {
                        assert_eq!(body["since"], "0");
                        assert_eq!(body["changes"], json!([]));
                        ok(first())
                    }
                    _ if reason == "expired" => ResponseTemplate::new(401),
                    _ => ResponseTemplate::new(400).set_body_json(
                        json!({"message":"dictionary_reset","code":"failed_precondition"}),
                    ),
                }
            })
            .await;
            execute(&client, &store, "a", "enable", None).await.unwrap();
            store.add("Pending", None).await.unwrap();
            assert_eq!(
                execute(&client, &store, "a", "sync", None).await.unwrap()["again"],
                true
            );
            let result = execute(&client, &store, "a", "sync", None).await;
            if reason == "expired" {
                assert_eq!(result.unwrap_err(), "expired")
            } else {
                assert_eq!(result.unwrap()["state"], "reset")
            }
            assert_eq!(store.words().await.len(), 2);
            assert!(store
                .with_transaction(|db| state(db))
                .unwrap()
                .owner
                .is_empty());
        }
    }

    #[tokio::test]
    async fn a_lost_create_reply_does_not_resurrect_a_local_delete() {
        let (server, client, store) = fixture(0).await;
        store.add("Pending", None).await.unwrap();
        let call = std::sync::atomic::AtomicUsize::new(0);
        sync(&server, move |req: &Request| {
            let body: Value = req.body_json().unwrap();
            let row = &body["changes"][0];
            let step = call.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            if step == 0 {
                assert_eq!(row["word"]["word"], "Pending");
                return ResponseTemplate::new(500);
            }
            assert_eq!(row["deleted"], json!({}));
            if step == 1 {
                assert_eq!(row["baseRevision"], "0");
                return ok(json!({"epoch":"first","revision":"1","records":[
                    {"id":row["id"],"revision":"1","word":{"word":"Pending"}}
                ]}));
            }
            assert_eq!(row["baseRevision"], "1");
            ok(json!({"epoch":"first","revision":"2","records":[
                {"id":row["id"],"revision":"2","deleted":{}}
            ]}))
        })
        .await;
        assert!(execute(&client, &store, "a", "enable", None).await.is_err());
        store
            .with_transaction(|db| {
                db.execute("DELETE FROM dictionary", [])?;
                Ok(())
            })
            .unwrap();
        assert_eq!(
            execute(&client, &store, "a", "sync", None).await.unwrap()["again"],
            true
        );
        assert!(store.words().await.is_empty());
        assert_eq!(
            execute(&client, &store, "a", "sync", None).await.unwrap()["again"],
            false
        );
        assert!(store.words().await.is_empty());
        assert!(store.with_transaction(|db| shadow(db)).unwrap().is_empty());
    }

    #[tokio::test]
    async fn a_rejection_preserves_local_words_and_the_account_budget_backs_off() {
        let (server, client, store) = fixture(0).await;
        store.add("Retained", None).await.unwrap();
        let count = std::sync::atomic::AtomicUsize::new(0);
        sync(&server, move |req: &Request| {
            let body: Value = req.body_json().unwrap();
            let item = &body["changes"][0];
            assert_eq!(item["word"]["word"], "Retained");
            if count.fetch_add(1, std::sync::atomic::Ordering::Relaxed) == 0 {
                ok(json!({"epoch":"first","rejected":[{"id":item["id"],"reason":"limit"}]}))
            } else {
                ResponseTemplate::new(429).insert_header("Retry-After", "60")
            }
        })
        .await;
        assert_eq!(
            execute(&client, &store, "a", "enable", None).await.unwrap()["state"],
            "rejected"
        );
        assert_eq!(
            execute(&client, &store, "a", "sync", None)
                .await
                .unwrap_err(),
            "failed"
        );
        let before = server.received_requests().await.unwrap().len();
        assert!(execute(&client, &store, "a", "sync", None).await.is_err());
        assert_eq!(server.received_requests().await.unwrap().len(), before);
        assert_eq!(store.words().await, ["Retained"]);
    }

    #[tokio::test]
    async fn replace_aborts_if_the_account_empties_after_confirmation() {
        let (server, client, store) = fixture(1).await;
        store.add("Retained", None).await.unwrap();
        sync(&server, ok(json!({"epoch":"first"}))).await;
        assert!(execute(&client, &store, "a", "replace", Some(1))
            .await
            .is_err());
        assert_eq!(store.words().await, ["Retained"]);
        assert_eq!(
            execute(&client, &store, "a", "state", None).await.unwrap()["state"],
            "off"
        );
    }

    #[tokio::test]
    async fn concurrent_edits_and_unknown_slugs_survive_a_download() {
        let store = DictionaryStore::new(":memory:".into()).unwrap();
        store
            .with_transaction(|db| {
                state(db)?;
                Item::Word {
                    preset_id: String::new(),
                    word: "Saved".into(),
                    pronunciation: String::new(),
                }
                .save(db, ID)?;
                let before = local(db)?;
                db.execute("UPDATE dictionary SET word='Local'", [])?;
                let rows = BTreeMap::from([
                    (ID.into(), (1, Item::Deleted {})),
                    (
                        SECOND.into(),
                        (
                            2,
                            Item::ReadyMade {
                                slug: "future".into(),
                                enabled: true,
                            },
                        ),
                    ),
                ]);
                assert!(apply(
                    db,
                    &before,
                    &Shadow::new(),
                    &Download {
                        cursor: 2,
                        rows,
                        rejected: false
                    },
                    false,
                    false
                )?);
                assert_eq!(changes(&local(db)?, &shadow(db)?)?.len(), 1);
                Ok(())
            })
            .unwrap();
        assert_eq!(store.words().await, ["Local"]);
        assert_eq!(store.presets().unwrap().len(), 3);
    }
}
