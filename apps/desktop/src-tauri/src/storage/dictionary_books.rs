//! The original database is always the device dictionary. Each account has a
//! separate SQLite file, including its cursor and pending changes. A UI request
//! for a disconnected account must fail rather than fall back to the device.
use super::DictionaryStore;
use anyhow::{ensure, Result};
use rusqlite::Connection;
use std::path::PathBuf;
#[cfg(feature = "cloud-integration")]
use std::sync::Arc;

#[cfg(feature = "cloud-integration")]
#[derive(Clone)]
pub(crate) struct CloudBook {
    pub(crate) store: Arc<DictionaryStore>,
    pub(crate) scope: String,
}

pub(crate) enum Book<'a> {
    Device(&'a DictionaryStore),
    #[cfg(feature = "cloud-integration")]
    Cloud(Arc<DictionaryStore>),
}

impl std::ops::Deref for Book<'_> {
    type Target = DictionaryStore;

    fn deref(&self) -> &DictionaryStore {
        match self {
            Self::Device(device) => device,
            #[cfg(feature = "cloud-integration")]
            Self::Cloud(cloud) => cloud,
        }
    }
}

fn book_path(db: &Connection, owner: &[u8]) -> Result<PathBuf> {
    ensure!(owner.len() == 32, "invalid dictionary owner");
    let Some(path) = db.path().filter(|path| !path.is_empty()) else {
        return Ok(":memory:".into());
    };
    let key = owner.iter().map(|b| format!("{b:02x}")).collect::<String>();
    Ok(format!("{path}.cloud-{key}.sqlite").into())
}

pub(crate) fn ensure_checkpoint(db: &Connection) -> Result<()> {
    db.execute_batch("CREATE TABLE IF NOT EXISTS dictionary_sync (
        singleton INTEGER PRIMARY KEY CHECK(singleton=1),owner BLOB NOT NULL DEFAULT X'',epoch TEXT NOT NULL DEFAULT '',
        cursor INTEGER NOT NULL DEFAULT 0,last INTEGER NOT NULL DEFAULT 0,reset INTEGER NOT NULL DEFAULT 0,generation INTEGER NOT NULL DEFAULT 0);
        INSERT OR IGNORE INTO dictionary_sync(singleton) VALUES (1);
        CREATE TABLE IF NOT EXISTS dictionary_recovery(uid TEXT PRIMARY KEY,payload BLOB NOT NULL);
        CREATE TABLE IF NOT EXISTS dictionary_shadow(uid TEXT PRIMARY KEY,revision INTEGER NOT NULL,digest BLOB NOT NULL);")?;
    Ok(())
}

impl DictionaryStore {
    pub(crate) fn book(&self, scope: Option<&str>) -> Result<Book<'_>, String> {
        let Some(scope) = scope else {
            return Ok(Book::Device(self));
        };
        #[cfg(feature = "cloud-integration")]
        if let Some(cloud) = self.cloud().filter(|cloud| cloud.scope == scope) {
            return Ok(Book::Cloud(cloud.store));
        }
        #[cfg(not(feature = "cloud-integration"))]
        let _ = scope;
        Err("dictionary_cloud_unavailable".to_string())
    }

    #[cfg(feature = "cloud-integration")]
    pub(crate) fn cloud(&self) -> Option<CloudBook> {
        self.active_cloud
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }

    #[cfg(feature = "cloud-integration")]
    pub(crate) fn open_cloud(&self, owner: &[u8]) -> Result<CloudBook> {
        let path = self.with_transaction(|tx| book_path(tx, owner))?;
        Ok(CloudBook {
            store: Arc::new(Self::open_book(path)?),
            scope: super::dictionaries::new_id(),
        })
    }

    /// A pre-split database with an active checkpoint is the old account
    /// dictionary. Preserve its UUIDs, shadow and unacknowledged edits together.
    /// A device that never opted in (or opted out) keeps every row locally.
    pub(super) fn separate_legacy_dictionary(&self) -> Result<()> {
        let mut db = self.conn.lock().unwrap_or_else(|e| e.into_inner());
        db.execute_batch(
            "CREATE TABLE IF NOT EXISTS dictionary_selection (
                 singleton INTEGER PRIMARY KEY CHECK(singleton=1),
                 owner BLOB NOT NULL DEFAULT X'', session BLOB NOT NULL DEFAULT X'',
                 generation INTEGER NOT NULL DEFAULT 0);
             INSERT OR IGNORE INTO dictionary_selection(singleton) VALUES (1);",
        )?;
        let legacy: bool = db.query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE name='dictionary_sync')",
            [],
            |r| r.get(0),
        )?;
        if !legacy {
            return Ok(());
        }
        let owner: Vec<u8> = db.query_row(
            "SELECT owner FROM dictionary_sync WHERE singleton=1",
            [],
            |r| r.get(0),
        )?;
        if owner.is_empty() {
            db.execute_batch(
                "DROP TABLE IF EXISTS dictionary_shadow; DROP TABLE dictionary_sync;",
            )?;
            return Ok(());
        }
        let path = book_path(&db, &owner)?;
        // Commit the destination before clearing the source. A cross-database
        // transaction in WAL mode alone does not survive a crash atomically.
        // No other book can be opened until this startup migration finishes.
        Self::open_book(path.clone())?.with_transaction(|db| ensure_checkpoint(db))?;
        db.execute(
            "ATTACH DATABASE ? AS account_book",
            [path.to_string_lossy().as_ref()],
        )?;
        {
            let tx = db.transaction()?;
            tx.execute_batch(
                "INSERT OR REPLACE INTO account_book.dictionary(id,word,pronunciation,preset_id,uid)
                    SELECT id,word,pronunciation,preset_id,uid FROM main.dictionary;
                 INSERT OR REPLACE INTO account_book.correction_rules(id,pattern,replacement,enabled,created_at,preset_id,uid)
                    SELECT id,pattern,replacement,enabled,created_at,preset_id,uid FROM main.correction_rules;
                 INSERT OR REPLACE INTO account_book.dictionary_presets SELECT * FROM main.dictionary_presets;
                 INSERT OR REPLACE INTO account_book.dictionary_ready SELECT * FROM main.dictionary_ready;
                 INSERT OR REPLACE INTO account_book.dictionary_sync SELECT * FROM main.dictionary_sync;
                 INSERT OR REPLACE INTO account_book.dictionary_shadow SELECT * FROM main.dictionary_shadow;",
            )?;
            tx.commit()?;
        }
        db.execute_batch("DETACH DATABASE account_book")?;
        let tx = db.transaction()?;
        tx.execute("UPDATE dictionary_selection SET owner=?", [owner])?;
        tx.execute_batch(
            "DELETE FROM dictionary; DELETE FROM correction_rules; DELETE FROM dictionary_presets;
             DELETE FROM dictionary_ready; DROP TABLE dictionary_sync; DROP TABLE dictionary_shadow;",
        )?;
        tx.commit()?;
        Ok(())
    }
}
