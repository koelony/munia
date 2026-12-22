use super::*;
use crate::stt::vocabulary::Term;
use rusqlite::params;
use uuid::Uuid;

#[derive(Serialize)]
pub struct Preset {
    pub id: String,
    pub name: String,
    pub enabled: bool,
    pub ready: bool,
}

struct EnabledPreset {
    entries: Vec<DictionaryEntry>,
    rules: Vec<CorrectionRule>,
}

#[derive(Default, Clone)]
pub struct Snapshot {
    pub words: Vec<String>,
    /// The same words with their pronunciations, for the speech recognizer.
    pub speech: Vec<Term>,
    pub custom_count: usize,
    pub corrections: Vec<crate::llm::CorrectionRule>,
    /// Number of effective words and rules per editable preset, Personal first.
    #[cfg(feature = "cloud-integration")]
    pub preset_sizes: Vec<(usize, usize)>,
}

impl Snapshot {
    /// Prefer the user's own spellings. A large catalogue adds substantial prefill on a
    /// cache miss, so include its spellings only where there is evidence in the input.
    pub fn for_polish(&self, text: &str) -> Vec<String> {
        let text = normalized_dictionary_identity(text);
        self.words
            .iter()
            .enumerate()
            .filter(|(i, word)| {
                *i < self.custom_count || text.contains(&normalized_dictionary_identity(word))
            })
            .map(|(_, word)| word.clone())
            .collect()
    }
}

pub(super) fn migrate(conn: &mut Connection) -> Result<()> {
    let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
    tx.execute_batch(
        "
        CREATE TABLE IF NOT EXISTS dictionary_presets (
            uid TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, enabled INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS dictionary_ready (
            uid TEXT PRIMARY KEY NOT NULL, slug TEXT UNIQUE NOT NULL, enabled INTEGER NOT NULL
        );",
    )?;
    for table in ["dictionary", "correction_rules"] {
        for (column, declaration) in [("preset_id", "TEXT NOT NULL DEFAULT ''"), ("uid", "TEXT")] {
            if !tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM pragma_table_info(?) WHERE name=?)",
                params![table, column],
                |r| r.get::<_, bool>(0),
            )? {
                tx.execute_batch(&format!(
                    "ALTER TABLE {table} ADD COLUMN {column} {declaration}"
                ))?;
            }
        }
        let ids = tx
            .prepare(&format!("SELECT id FROM {table} WHERE uid IS NULL"))?
            .query_map([], |r| r.get::<_, i64>(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        for id in ids {
            tx.execute(
                &format!("UPDATE {table} SET uid=? WHERE id=?"),
                params![new_id(), id],
            )?;
        }
        tx.execute_batch(&format!(
            "CREATE UNIQUE INDEX IF NOT EXISTS {table}_uid ON {table}(uid);
            CREATE INDEX IF NOT EXISTS {table}_preset ON {table}(preset_id)"
        ))?;
    }
    tx.commit()?;
    Ok(())
}

pub(crate) fn new_id() -> String {
    Uuid::new_v4().to_string()
}

pub(crate) fn editable(db: &Connection, id: &str) -> Result<()> {
    anyhow::ensure!(
        id.is_empty()
            || db.query_row(
                "SELECT EXISTS(SELECT 1 FROM dictionary_presets WHERE uid=?)",
                [id],
                |r| r.get::<_, bool>(0)
            )?,
        "dictionary_preset_missing"
    );
    Ok(())
}

fn presets(db: &Connection) -> Result<Vec<Preset>> {
    Ok(db
        .prepare("SELECT uid,name,enabled FROM dictionary_presets ORDER BY rowid")?
        .query_map([], |r| {
            Ok(Preset {
                id: r.get(0)?,
                name: r.get(1)?,
                enabled: r.get(2)?,
                ready: false,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?)
}

pub(super) fn entries(db: &Connection, id: &str) -> Result<Vec<DictionaryEntry>> {
    Ok(db
        .prepare("SELECT id,word,pronunciation FROM dictionary WHERE preset_id=? ORDER BY id")?
        .query_map([id], |r| {
            Ok(DictionaryEntry {
                id: r.get(0)?,
                word: r.get(1)?,
                pronunciation: r.get(2)?,
            })
        })?
        .collect::<rusqlite::Result<_>>()?)
}

pub(super) fn rules(db: &Connection, id: &str) -> Result<Vec<CorrectionRule>> {
    Ok(db.prepare("SELECT id,pattern,replacement,enabled FROM correction_rules WHERE preset_id=? ORDER BY id")?
        .query_map([id], |r|Ok(CorrectionRule{id:r.get(0)?,pattern:r.get(1)?,replacement:r.get(2)?,enabled:r.get(3)?}))?
        .collect::<rusqlite::Result<_>>()?)
}

impl DictionaryStore {
    pub fn presets(&self) -> Result<Vec<Preset>> {
        presets(&self.conn.lock().unwrap_or_else(|e| e.into_inner()))
    }

    pub fn create_preset(&self, name: &str, copy: Option<&str>) -> Result<String> {
        let name = validate_dictionary_text(name, 40, "preset")?;
        anyhow::ensure!(copy.is_none(), "unknown_dictionary");
        self.with_transaction(|tx| {
            anyhow::ensure!(
                tx.query_row("SELECT count(*) FROM dictionary_presets", [], |r| r
                    .get::<_, usize>(0))?
                    < 50,
                "preset_limit"
            );
            let id = new_id();
            tx.execute(
                "INSERT INTO dictionary_presets VALUES (?,?,1)",
                params![id, name],
            )?;
            Ok(id)
        })
    }

    pub fn rename_preset(&self, id: &str, name: &str) -> Result<()> {
        let name = validate_dictionary_text(name, 40, "preset")?;
        self.with_transaction(|tx| {
            anyhow::ensure!(
                tx.execute(
                    "UPDATE dictionary_presets SET name=? WHERE uid=?",
                    params![name, id]
                )? == 1,
                "preset_missing"
            );
            Ok(())
        })
    }

    pub fn set_preset_enabled(&self, id: &str, enabled: bool) -> Result<()> {
        self.with_transaction(|tx| {
            anyhow::ensure!(
                tx.execute(
                    "UPDATE dictionary_presets SET enabled=? WHERE uid=?",
                    params![enabled, id]
                )? == 1,
                "preset_missing"
            );
            Ok(())
        })
    }

    pub fn delete_preset(&self, id: &str) -> Result<()> {
        self.with_transaction(|tx| {
            anyhow::ensure!(
                !id.is_empty()
                    && tx.execute("DELETE FROM dictionary_presets WHERE uid=?", [id])? == 1,
                "preset_missing"
            );
            tx.execute("DELETE FROM dictionary WHERE preset_id=?", [id])?;
            tx.execute("DELETE FROM correction_rules WHERE preset_id=?", [id])?;
            Ok(())
        })
    }

    /// Read each book in its own consistent transaction. Legacy `dictionary_ready`
    /// rows remain in SQLite for sync compatibility but are never included in prompts.
    fn enabled_presets(&self) -> Result<Vec<EnabledPreset>> {
        let reader = &self.conn;
        #[cfg(feature = "cloud-integration")]
        let reader = self.snapshot_reader.as_ref().unwrap_or(reader);
        Self::transaction_on(reader, |tx| {
            let sets = presets(tx)?;
            std::iter::once("")
                .chain(sets.iter().filter(|s| s.enabled).map(|s| s.id.as_str()))
                .map(|id| {
                    Ok(EnabledPreset {
                        entries: entries(tx, id)?,
                        rules: rules(tx, id)?,
                    })
                })
                .collect()
        })
    }

    pub fn snapshot(&self) -> Result<Snapshot> {
        let mut sets = self.enabled_presets()?;
        #[cfg(feature = "cloud-integration")]
        if let Some(cloud) = self.cloud() {
            // An unavailable cache must not suppress device spellings.
            sets.extend(cloud.store.enabled_presets().unwrap_or_default());
        }
        let mut out = Snapshot::default();
        let mut words = HashSet::new();
        let mut patterns = HashSet::new();
        for set in sets {
            #[cfg(feature = "cloud-integration")]
            let before = (out.words.len(), out.corrections.len());
            for entry in set.entries {
                if words.insert(normalized_dictionary_identity(&entry.word)) {
                    out.words.push(entry.word.clone());
                    out.speech.push(Term {
                        word: entry.word,
                        pronunciation: entry.pronunciation,
                    });
                }
            }
            out.custom_count = out.words.len();
            for rule in set.rules {
                if rule.enabled
                    && out.corrections.len() < 100
                    && patterns.insert(normalized_dictionary_identity(&rule.pattern))
                {
                    out.corrections.push(crate::llm::CorrectionRule {
                        id: rule.id,
                        pattern: rule.pattern,
                        replacement: rule.replacement,
                        enabled: true,
                    });
                }
            }
            #[cfg(feature = "cloud-integration")]
            out.preset_sizes
                .push((out.words.len() - before.0, out.corrections.len() - before.1));
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(feature = "cloud-integration")]
    #[tokio::test]
    async fn a_recording_can_start_during_a_sync_write() {
        let dir = tempfile::tempdir().unwrap();
        let store = DictionaryStore::new(dir.path().join("munia.db")).unwrap();
        store.add("Before", None).await.unwrap();
        let (send, receive) = std::sync::mpsc::channel();
        let recording = std::thread::scope(|scope| {
            store
                .with_transaction(|tx| {
                    tx.execute("UPDATE dictionary SET word='After'", [])?;
                    let reader = &store;
                    scope.spawn(move || send.send(reader.snapshot().unwrap()).unwrap());
                    Ok(receive.recv_timeout(std::time::Duration::from_secs(2))?)
                })
                .unwrap()
        });
        assert_eq!(recording.words, ["Before"]);
        assert_eq!(store.snapshot().unwrap().words, ["After"]);
    }

    #[tokio::test]
    async fn migration_is_atomic_repeatable_and_keeps_personal_ids() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("old.sqlite");
        Connection::open(&path).unwrap().execute_batch("
            CREATE TABLE dictionary(id INTEGER PRIMARY KEY, word TEXT NOT NULL, pronunciation TEXT);
            INSERT INTO dictionary VALUES (7,'First','furst');
            CREATE TABLE correction_rules(id INTEGER PRIMARY KEY, pattern TEXT, replacement TEXT, enabled INTEGER);
            INSERT INTO correction_rules VALUES (5,'a','b',0);").unwrap();
        let ids = || {
            let store = DictionaryStore::new(path.clone()).unwrap();
            store.with_transaction(|db| {
                Ok(db.query_row("SELECT d.uid,c.uid FROM dictionary d,correction_rules c WHERE d.preset_id='' AND c.preset_id=''", [], |r| Ok((r.get::<_,String>(0)?, r.get::<_,String>(1)?)))?)
            }).unwrap()
        };
        let first = ids();
        assert_eq!(first, ids());
        for id in [first.0, first.1] {
            assert_eq!(Uuid::parse_str(&id).unwrap().get_version_num(), 4);
        }
        let store = DictionaryStore::new(path).unwrap();
        let entry = store.list().await.unwrap().remove(0);
        assert_eq!(
            (entry.id, entry.pronunciation.as_deref()),
            (7, Some("furst"))
        );
        assert!(!store.correction_rules().await.unwrap()[0].enabled);
        assert_eq!(store.words().await, ["First"]);
    }

    #[tokio::test]
    async fn custom_presets_respect_personal_precedence_and_exclude_ready_made_sets() {
        let store = DictionaryStore::new(":memory:".into()).unwrap();
        store.add("github", None).await.unwrap();
        store.add_correction("one", "two").await.unwrap();
        assert!(store.create_preset("Tools", Some("tech-terms")).is_err());
        let id = store.create_preset("Tools", None).unwrap();
        store.add_in(&id, "GitHub", None).await.unwrap();
        store.add_correction_in(&id, "one", "three").await.unwrap();
        store.add_in(&id, "Only here", None).await.unwrap();
        let before = store.snapshot().unwrap();
        assert_eq!(before.words, ["github", "Only here"]);
        assert_eq!(before.corrections[0].replacement, "two");
        assert!(store.add_in("tech-terms", "fake", None).await.is_err());
        assert!(store.delete_preset("").is_err());
        assert!(store.set_preset_enabled("", false).is_err());
        assert!(store.set_preset_enabled("tech-terms", true).is_err());
        assert!(store.delete_preset("tech-terms").is_err());
        store.set_preset_enabled(&id, false).unwrap();
        assert_eq!(store.words().await, ["github"]);
        assert!(before.words.iter().any(|w| w == "Only here"));
        store.rename_preset(&id, "Renamed").unwrap();
        assert_eq!(store.presets().unwrap().len(), 1);
        assert_eq!(store.presets().unwrap()[0].name, "Renamed");
        store.delete_preset(&id).unwrap();
        assert!(store.presets().unwrap().is_empty());
        assert_eq!(store.words().await, ["github"]);
        assert_eq!(store.correction_rules().await.unwrap().len(), 1);
    }
}

#[cfg(test)]
mod integration {
    use super::*;
    use crate::dictionary_io::*;

    #[tokio::test]
    async fn legacy_file_is_scoped_to_the_chosen_preset() {
        let store = DictionaryStore::new(":memory:".into()).unwrap();
        let file = br#"{"dictionary":[{"word":"Seabryn","pronunciation":"sea brin"}],"correction_rules":[{"pattern":"sea brin","replacement":"Seabryn","enabled":false}]}"#;
        let parsed = parse_dictionary_import(file, ImportFormat::Json).unwrap();
        let set = store.create_preset("Studio", None).unwrap();
        for target in ["", set.as_str()] {
            let result = commit_dictionary_import_in(&store, parsed.clone(), target)
                .await
                .unwrap();
            assert_eq!(result.accepted, 2);
            assert_eq!(
                preview_dictionary_import_in(&store, &parsed, target)
                    .await
                    .unwrap()
                    .skipped_duplicates,
                2
            );
            let export = export_dictionary_json(
                &store.list_in(target).unwrap(),
                &store.rules_in(target).unwrap(),
            )
            .unwrap();
            assert_eq!(
                parse_dictionary_import(export.as_bytes(), ImportFormat::Json)
                    .unwrap()
                    .rows,
                parsed.rows
            );
        }
        assert!(commit_dictionary_import_in(&store, parsed, "hk-mtr")
            .await
            .is_err());
    }

    #[tokio::test]
    async fn legacy_ready_made_rows_are_hidden_and_never_injected_into_prompts() {
        let store = DictionaryStore::new(":memory:".into()).unwrap();
        store.add("First", Some("fur-st")).await.unwrap();
        store
            .with_transaction(|tx| {
                for slug in ["hk-places", "hk-mtr", "tech-terms"] {
                    tx.execute(
                        "INSERT INTO dictionary_ready(uid,slug,enabled) VALUES (?,?,1)",
                        params![new_id(), slug],
                    )?;
                }
                Ok(())
            })
            .unwrap();
        assert!(store.presets().unwrap().is_empty());
        assert!(store.list_in("hk-mtr").unwrap().is_empty());
        let snapshot = store.snapshot().unwrap();
        assert_eq!(snapshot.words, ["First"]);
        assert_eq!(snapshot.custom_count, 1);
        assert_eq!(snapshot.for_polish("我喺鰂魚涌用 github"), ["First"]);
        assert_eq!(snapshot.for_polish("see you tomorrow"), ["First"]);
        let prompt = crate::stt::vocabulary::speech_prompt(&snapshot.speech).unwrap();
        assert_eq!(prompt, "First (fur-st)");
        assert!(store.add("\u{202e}bad", None).await.is_err());
    }
}
