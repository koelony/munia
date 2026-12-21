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
    recoverable: bool,
    generation: u64,
}
fn state(db: &Connection) -> Result<State> {
    crate::storage::dictionary_books::ensure_checkpoint(db)?;
    Ok(db.query_row(
        "SELECT owner,epoch,cursor,last,EXISTS(SELECT 1 FROM dictionary_recovery),generation FROM dictionary_sync",
        [],
        |r| {
            Ok(State {
                owner: r.get(0)?,
                epoch: r.get(1)?,
                cursor: r.get(2)?,
                last: r.get(3)?,
                recoverable: r.get(4)?,
                generation: r.get(5)?,
            })
        },
    )?)
}
struct Selection {
    owner: Vec<u8>,
    session: Vec<u8>,
    generation: u64,
}

fn selection(store: &DictionaryStore) -> Result<Selection> {
    store.with_transaction(|db| {
        Ok(db.query_row(
            "SELECT owner,session,generation FROM dictionary_selection WHERE singleton=1",
            [],
            |r| {
                Ok(Selection {
                    owner: r.get(0)?,
                    session: r.get(1)?,
                    generation: r.get(2)?,
                })
            },
        )?)
    })
}

/// Invalidate both pending activations and in-flight pages. An ordinary opt-out
/// keeps the account's cursor, shadow and any offline edits together.
pub(super) fn stop(store: &DictionaryStore) -> Result<()> {
    let mut active = store.active_cloud.lock().unwrap_or_else(|e| e.into_inner());
    let old = active.take();
    store.with_transaction(|db| {
        db.execute(
            "UPDATE dictionary_selection SET owner=X'',session=X'',generation=generation+1",
            [],
        )?;
        Ok(())
    })?;
    if let Some(old) = old {
        old.store.with_transaction(|db| {
            db.execute("UPDATE dictionary_sync SET generation=generation+1", [])?;
            Ok(())
        })?;
    }
    Ok(())
}

/// Keep unsent changes outside the next epoch. Re-enabling Cloud must never
/// resurrect an account dictionary that was deleted from a different device.
fn save_pending(db: &Connection) -> Result<()> {
    let known = shadow(db)?;
    let rows = local(db)?;
    let mut keep = HashSet::new();
    for (id, item) in &rows {
        if known
            .get(id)
            .is_some_and(|(rev, digest)| *rev != 0 && *digest == item.digest())
        {
            continue;
        }
        keep.insert(id);
        if let Item::Word { preset_id, .. } | Item::Correction { preset_id, .. } = item {
            keep.insert(preset_id);
        }
    }
    for id in keep {
        if let Some(item) = rows.get(id) {
            db.execute(
                "INSERT OR REPLACE INTO dictionary_recovery(uid,payload) VALUES (?,?)",
                params![id, serde_json::to_vec(item)?],
            )?;
        }
    }
    Ok(())
}

fn restore_pending(db: &Connection) -> Result<()> {
    let current = local(db)?;
    // A word, rule or switch recreated in the new dictionary wins.
    let key = |item: &Item| match item {
        Item::Word {
            preset_id, word, ..
        } => Some((
            "word",
            preset_id.clone(),
            normalized_dictionary_identity(word),
        )),
        Item::Correction {
            preset_id, pattern, ..
        } => Some((
            "rule",
            preset_id.clone(),
            normalized_dictionary_identity(pattern),
        )),
        Item::ReadyMade { slug, .. } => Some(("ready", String::new(), slug.clone())),
        _ => None,
    };
    let existing: HashSet<_> = current.values().filter_map(key).collect();
    let mut stmt = db.prepare("SELECT uid,payload FROM dictionary_recovery")?;
    for row in stmt.query_map([], |r| {
        Ok((r.get::<_, String>(0)?, r.get::<_, Vec<u8>>(1)?))
    })? {
        let (id, bytes) = row?;
        let item: Item = serde_json::from_slice(&bytes)?;
        if !current.contains_key(&id) && !key(&item).is_some_and(|k| existing.contains(&k)) {
            item.save(db, &id)?;
        }
    }
    db.execute("DELETE FROM dictionary_recovery", [])?;
    Ok(())
}

fn erase_cloud(store: &DictionaryStore, owner: &[u8], remote_reset: bool) -> Result<()> {
    let cloud = match store.cloud() {
        Some(cloud) => cloud,
        None => store.open_cloud(owner)?,
    };
    stop(store)?;
    cloud.store.with_transaction(|db| {
        let meta = state(db)?;
        ensure!(meta.owner.is_empty() || meta.owner == owner, "account");
        if remote_reset {
            save_pending(db)?;
        } else {
            db.execute("DELETE FROM dictionary_recovery", [])?;
        }
        db.execute_batch(
            "DELETE FROM dictionary; DELETE FROM correction_rules;
            DELETE FROM dictionary_presets; DELETE FROM dictionary_ready;
            DELETE FROM dictionary_shadow; DELETE FROM dictionary_sync;",
        )?;
        Ok(())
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
    full: bool,
) -> Result<bool> {
    let current = local(db)?;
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
        let mut unchanged = !lost_creation && original.get(id) == current.get(id);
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

fn view(meta: &State, scope: &str) -> Value {
    json!({"state":"on", "last":meta.last, "scope":scope, "recoverable":meta.recoverable})
}

fn identity(client: &Client, username: &str) -> Vec<u8> {
    Sha256::digest(format!("{}\0{}", client.origin, username)).to_vec()
}

async fn run(
    client: &Client,
    store: &DictionaryStore,
    username: &str,
    action: &str,
) -> Result<Value> {
    ensure!(
        matches!(action, "state" | "sync" | "enable" | "delete" | "restore"),
        "action"
    );
    ensure!(!username.is_empty(), "session");
    let owner = identity(client, username);
    let mut selected = selection(store)?;
    if !selected.owner.is_empty() && selected.owner != owner {
        stop(store)?;
        selected = selection(store)?;
    }
    if matches!(action, "state" | "sync" | "restore") && selected.owner.is_empty() {
        return Ok(json!({"state":"off"}));
    }
    // Resume a previously verified account offline. A new credential (or a
    // legacy checkpoint) must be authenticated before its cache is visible.
    let token = client.token.as_deref().context("session")?;
    let fingerprint = Sha256::digest(token).to_vec();
    if action != "state" || selected.session != fingerprint {
        let session = client
            .rpc("AuthService/GetSession", json!({}), true)
            .await?;
        ensure!(session["username"] == username, "session");
    }
    if action == "delete" {
        client.rpc(DELETE, json!({}), true).await?;
        erase_cloud(store, &owner, false)?;
        return Ok(json!({"state":"off"}));
    }
    let cloud = match store.cloud() {
        Some(cloud) => cloud,
        None => store.open_cloud(&owner)?,
    };
    let mut guard = cloud.store.with_transaction(|db| state(db))?;
    ensure!(guard.owner.is_empty() || guard.owner == owner, "account");
    if guard.epoch.is_empty() {
        let status = client.rpc(STATUS, json!({}), true).await?;
        let epoch = status["epoch"]
            .as_str()
            .filter(|s| !s.is_empty())
            .context("epoch")?;
        guard = cloud.store.with_transaction(|db| {
            db.execute(
                "UPDATE dictionary_sync SET owner=?, epoch=?",
                params![owner, epoch],
            )?;
            state(db)
        })?;
    }
    {
        let mut active = store.active_cloud.lock().unwrap_or_else(|e| e.into_inner());
        store.with_transaction(|db| {
            let updated = db.execute(
                "UPDATE dictionary_selection SET owner=?, session=? WHERE generation=?",
                params![owner, fingerprint, selected.generation],
            )?;
            ensure!(updated == 1, "cancelled");
            Ok(())
        })?;
        *active = Some(cloud.clone());
    }
    if action == "state" {
        return Ok(view(&guard, &cloud.scope));
    }
    if action == "restore" {
        guard = cloud.store.with_transaction(|db| {
            ensure!(state(db)? == guard, "cancelled");
            restore_pending(db)?;
            state(db)
        })?;
    }
    refresh(client, &cloud.store, &cloud.scope, guard).await
}

async fn refresh(
    client: &Client,
    store: &DictionaryStore,
    scope: &str,
    guard: State,
) -> Result<Value> {
    let (original, known) = store.with_transaction(|db| Ok((local(db)?, shadow(db)?)))?;
    let pending = changes(&original, &known)?;
    let epoch = &guard.epoch;
    let since = guard.cursor;
    let mut full = since == 0;
    let mut rebuilding = false;
    let reply = match exchange(client, store, &guard, epoch, since, &pending).await {
        Err(e) if e.to_string() == "full_sync_required" && since > 0 => {
            full = true;
            rebuilding = true;
            exchange(client, store, &guard, epoch, 0, &[]).await?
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
        let again =
            apply(db, &baseline, &known, &reply, full)? || (rebuilding && !pending.is_empty());
        db.execute(
            "UPDATE dictionary_sync SET cursor=?,last=unixepoch(),reset=0",
            [reply.cursor],
        )?;
        let mut result = view(&state(db)?, scope);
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
) -> Result<Value, String> {
    if action == "off" {
        return stop(&store)
            .map(|_| json!({"state":"off"}))
            .map_err(|_| "failed".into());
    }
    let _serial = SERIAL.lock().await;
    let mut client = Client::new(&api).map_err(|_| "failed")?;
    if action != "state" || !selection(&store).map_err(|_| "failed")?.owner.is_empty() {
        client.load_session().await.map_err(|_| "failed")?;
    }
    execute(&client, &store, &username, &action).await
}

async fn execute(
    client: &Client,
    store: &DictionaryStore,
    username: &str,
    action: &str,
) -> Result<Value, String> {
    match run(client, store, username, action).await {
        Ok(value) => Ok(value),
        Err(e) if e.is::<SessionExpired>() || e.to_string() == "session" => {
            stop(store).map_err(|_| "failed")?;
            Err("expired".into())
        }
        Err(e) if e.to_string() == "dictionary_reset" => {
            erase_cloud(store, &identity(client, username), true).map_err(|_| "failed")?;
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

    async fn enable_empty(
        server: &MockServer,
        client: &Client,
        store: &DictionaryStore,
    ) -> std::sync::Arc<DictionaryStore> {
        Mock::given(path(format!("/koel.cloud.v1.{SYNC}")))
            .respond_with(ok(json!({"epoch":"first"})))
            .up_to_n_times(1)
            .mount(server)
            .await;
        execute(client, store, "a", "enable").await.unwrap();
        store.cloud().unwrap().store
    }

    #[tokio::test]
    async fn enabling_and_deleting_never_upload_or_replace_device_entries() {
        let (server, client, store) = fixture(1).await;
        store.add("Device", None).await.unwrap();
        store.add_correction("private", "Device").await.unwrap();
        store.create_preset("private", None).unwrap();
        store
            .with_transaction(|db| {
                Item::ReadyMade {
                    slug: "hk-mtr".into(),
                    enabled: true,
                }
                .save(db, &Uuid::new_v4().to_string())
            })
            .unwrap();
        sync(&server, |req: &Request| {
            let body: Value = req.body_json().unwrap();
            assert_eq!(body["changes"], json!([]));
            ok(first())
        })
        .await;
        assert_eq!(
            execute(&client, &store, "a", "sync").await.unwrap()["state"],
            "off"
        );
        assert!(server.received_requests().await.unwrap().is_empty());
        let result = execute(&client, &store, "a", "enable").await.unwrap();
        let scope = result["scope"].as_str().unwrap();
        assert_eq!(store.list().await.unwrap().len(), 1);
        let cloud = store.book(Some(scope)).unwrap();
        assert_eq!(cloud.words().await, ["Alpha"]);
        assert_eq!(store.words().await, ["Device", "Alpha"]);
        execute(&client, &store, "a", "sync").await.unwrap();
        execute(&client, &store, "a", "delete").await.unwrap();
        assert!(store.book(Some(scope)).is_err());
        assert!(cloud.words().await.is_empty());
        assert_eq!(store.list().await.unwrap()[0].word, "Device");
        assert_eq!(store.snapshot().unwrap().custom_count, 1);
        assert_eq!(
            execute(&client, &store, "a", "state").await.unwrap()["state"],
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
            execute(&client, &store, "a", "enable").await.unwrap()["again"],
            true
        );
        assert_eq!(store.words().await, ["Alpha"]);
        execute(&client, &store, "a", "sync").await.unwrap();
        let cloud = store.cloud().unwrap().store;
        cloud
            .remove(cloud.list().await.unwrap()[0].id)
            .await
            .unwrap();
        execute(&client, &store, "a", "sync").await.unwrap();
        assert_eq!(store.words().await, ["Newer"]);
        let n = server.received_requests().await.unwrap().len();
        assert_eq!(
            execute(&client, &store, "b", "sync").await.unwrap()["state"],
            "off"
        );
        assert_eq!(server.received_requests().await.unwrap().len(), n);
        assert_eq!(
            execute(&client, &store, "b", "enable").await.unwrap_err(),
            "expired"
        );
    }

    #[tokio::test]
    async fn preset_preferences_only_and_batches_are_bounded() {
        let (server, client, store) = fixture(0).await;
        let cloud = enable_empty(&server, &client, &store).await;
        let id = cloud.create_preset("Set", None).unwrap();
        cloud
            .with_transaction(|db| {
                Item::ReadyMade {
                    slug: "hk-mtr".into(),
                    enabled: true,
                }
                .save(db, &Uuid::new_v4().to_string())
            })
            .unwrap();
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
        cloud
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
        execute(&client, &store, "a", "sync").await.unwrap();
        assert!(cloud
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
            execute(&client, &store, "a", "enable").await.unwrap();
            let cloud = store.cloud().unwrap().store;
            cloud.add("Pending", None).await.unwrap();
            assert_eq!(
                execute(&client, &store, "a", "sync").await.unwrap()["again"],
                true
            );
            let result = execute(&client, &store, "a", "sync").await;
            if reason == "expired" {
                assert_eq!(result.unwrap_err(), "expired")
            } else {
                assert_eq!(result.unwrap()["state"], "reset")
            }
            assert!(store.words().await.is_empty());
            assert!(selection(&store).unwrap().owner.is_empty());
            assert_eq!(
                cloud.words().await.len(),
                if reason == "expired" { 2 } else { 0 }
            );
        }
    }

    #[tokio::test]
    async fn a_remote_reset_never_reuploads_edits_without_explicit_recovery() {
        let (server, client, _) = fixture(1).await;
        let dir = tempfile::tempdir().unwrap();
        let store = DictionaryStore::new(dir.path().join("munia.db")).unwrap();
        store.add("Local", None).await.unwrap();
        let count = std::sync::atomic::AtomicUsize::new(0);
        sync(&server, move |req: &Request| {
            let body: Value = req.body_json().unwrap();
            match count.fetch_add(1, std::sync::atomic::Ordering::Relaxed) {
                0 => ok(first()),
                1 => ok(json!({"epoch":"changed"})),
                2 | 3 => {
                    assert_eq!(body["changes"], json!([]));
                    ok(json!({"epoch":"first"}))
                }
                _ => {
                    assert_eq!(body["changes"].as_array().unwrap().len(), 2);
                    assert_eq!(body["changes"][0]["preset"]["name"], "Group");
                    assert_eq!(body["changes"][1]["word"]["word"], "Unsent");
                    ok(json!({"epoch":"first"}))
                }
            }
        })
        .await;
        execute(&client, &store, "a", "enable").await.unwrap();
        let cloud = store.cloud().unwrap().store;
        let group = cloud.create_preset("Group", None).unwrap();
        cloud.add_in(&group, "Unsent", None).await.unwrap();
        assert_eq!(
            execute(&client, &store, "a", "sync").await.unwrap()["state"],
            "reset"
        );
        assert_eq!(
            execute(&client, &store, "a", "enable").await.unwrap()["recoverable"],
            true
        );
        execute(&client, &store, "a", "sync").await.unwrap();
        assert_eq!(store.words().await, ["Local"]);
        assert_eq!(
            execute(&client, &store, "a", "restore").await.unwrap()["recoverable"],
            false
        );
        assert_eq!(
            store.cloud().unwrap().store.list_in(&group).unwrap()[0].word,
            "Unsent"
        );
        assert_eq!(store.list().await.unwrap().len(), 1);
    }

    #[tokio::test]
    async fn a_lost_create_reply_does_not_resurrect_a_local_delete() {
        let (server, client, store) = fixture(0).await;
        let cloud = enable_empty(&server, &client, &store).await;
        cloud.add("Pending", None).await.unwrap();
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
        assert!(execute(&client, &store, "a", "sync").await.is_err());
        cloud
            .with_transaction(|db| {
                db.execute("DELETE FROM dictionary", [])?;
                Ok(())
            })
            .unwrap();
        assert_eq!(
            execute(&client, &store, "a", "sync").await.unwrap()["again"],
            true
        );
        assert!(store.words().await.is_empty());
        assert_eq!(
            execute(&client, &store, "a", "sync").await.unwrap()["again"],
            false
        );
        assert!(store.words().await.is_empty());
        assert!(cloud.with_transaction(|db| shadow(db)).unwrap().is_empty());
    }

    #[tokio::test]
    async fn a_rejection_preserves_local_words_and_the_account_budget_backs_off() {
        let (server, client, store) = fixture(0).await;
        let cloud = enable_empty(&server, &client, &store).await;
        cloud.add("Retained", None).await.unwrap();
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
            execute(&client, &store, "a", "sync").await.unwrap()["state"],
            "rejected"
        );
        assert_eq!(
            execute(&client, &store, "a", "sync").await.unwrap_err(),
            "failed"
        );
        let before = server.received_requests().await.unwrap().len();
        assert!(execute(&client, &store, "a", "sync").await.is_err());
        assert_eq!(server.received_requests().await.unwrap().len(), before);
        assert_eq!(store.words().await, ["Retained"]);
    }

    #[tokio::test]
    async fn opt_out_suspends_the_account_but_preserves_unsent_edits() {
        let (server, client, _) = fixture(0).await;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("munia.db");
        let store = DictionaryStore::new(path.clone()).unwrap();
        store.add("Device", None).await.unwrap();
        store.add_correction("foo", "Local").await.unwrap();
        let cloud = enable_empty(&server, &client, &store).await;
        let old = store.cloud().unwrap().scope;
        cloud.add("Remote", None).await.unwrap();
        cloud.add("Ｄevice", None).await.unwrap();
        cloud.add_correction("Ｆoo", "Cloud").await.unwrap();
        let snap = store.snapshot().unwrap();
        assert_eq!(snap.words, ["Device", "Remote"]);
        assert_eq!(snap.corrections.len(), 1);
        assert_eq!(snap.corrections[0].replacement, "Local");
        drop(cloud);
        drop(store);

        let store = DictionaryStore::new(path).unwrap();
        assert_eq!(store.words().await, ["Device"]);
        let count = server.received_requests().await.unwrap().len();
        let active = execute(&client, &store, "a", "state").await.unwrap();
        assert_eq!(server.received_requests().await.unwrap().len(), count);
        assert_ne!(active["scope"], old);
        assert!(store.book(Some(&old)).is_err());
        assert_eq!(store.words().await, ["Device", "Remote"]);
        stop(&store).unwrap();
        assert!(store.book(active["scope"].as_str()).is_err());
        assert_eq!(store.words().await, ["Device"]);
        assert_eq!(
            execute(&client, &store, "a", "sync").await.unwrap()["state"],
            "off"
        );
        assert_eq!(server.received_requests().await.unwrap().len(), count);
        sync(&server, |request: &Request| {
            let body: Value = request.body_json().unwrap();
            assert_eq!(body["changes"].as_array().unwrap().len(), 3);
            assert!(!body.to_string().contains("Local"));
            ok(json!({"epoch":"first"}))
        })
        .await;
        execute(&client, &store, "a", "enable").await.unwrap();
        assert_eq!(store.words().await, ["Device", "Remote"]);
        assert_eq!(
            execute(&client, &store, "b", "state").await.unwrap()["state"],
            "off"
        );
        assert_eq!(store.words().await, ["Device"]);
    }

    #[tokio::test]
    async fn migrates_only_an_opted_in_legacy_dictionary_with_its_checkpoint() {
        let (_server, client, _) = fixture(1).await;
        for enabled in [false, true] {
            let dir = tempfile::tempdir().unwrap();
            let path = dir.path().join("munia.db");
            let owner = identity(&client, "a");
            let store = DictionaryStore::new(path.clone()).unwrap();
            store.add("Existing", None).await.unwrap();
            store.add_correction("a", "b").await.unwrap();
            store
                .with_transaction(|db| {
                    Item::ReadyMade {
                        slug: "hk-mtr".into(),
                        enabled: true,
                    }
                    .save(db, &Uuid::new_v4().to_string())
                })
                .unwrap();
            store.create_preset("Set", None).unwrap();
            let rows = store
                .with_transaction(|db| {
                    state(db)?;
                    let rows = local(db)?;
                    if enabled {
                        db.execute(
                            "UPDATE dictionary_sync SET owner=?,epoch='first',cursor=42",
                            [&owner],
                        )?;
                        for (id, item) in &rows {
                            db.execute(
                                "INSERT INTO dictionary_shadow VALUES (?,1,?)",
                                params![id, item.digest()],
                            )?;
                        }
                    }
                    Ok(rows)
                })
                .unwrap();
            drop(store);
            let store = DictionaryStore::new(path).unwrap();
            assert_eq!(store.list().await.unwrap().is_empty(), enabled);
            if enabled {
                assert_eq!(
                    execute(&client, &store, "a", "state").await.unwrap()["state"],
                    "on"
                );
                store
                    .cloud()
                    .unwrap()
                    .store
                    .with_transaction(|db| {
                        assert_eq!(state(db)?.cursor, 42);
                        assert!(changes(&local(db)?, &shadow(db)?)?.is_empty());
                        assert!(local(db)? == rows);
                        Ok(())
                    })
                    .unwrap();
            } else {
                assert!(store.with_transaction(|db| local(db)).unwrap() == rows);
                assert!(selection(&store).unwrap().owner.is_empty());
            }
        }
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
                    false
                )?);
                assert_eq!(changes(&local(db)?, &shadow(db)?)?.len(), 1);
                Ok(())
            })
            .unwrap();
        assert_eq!(store.words().await, ["Local"]);
        assert!(store.presets().unwrap().is_empty());
        assert!(store
            .with_transaction(|db| local(db))
            .unwrap()
            .contains_key(SECOND));
    }
}
