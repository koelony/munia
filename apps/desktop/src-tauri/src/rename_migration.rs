//! Plan `rename-to-munia`: carry the profile forward before its stores are opened.
//! The bundle path stays valid for in-place updates. Keys are copied on demand by
//! the credential vault, and macOS grants are tied to the new bundle identifier.

use std::{
    fs,
    io::{self, ErrorKind},
    path::Path,
};

#[cfg(any(target_os = "macos", test))]
const MUNIA_ID: &str = "dev.koelony.munia";
pub(crate) const DATABASE: &str = "munia.db";

// These are on-disk identifiers written by older releases. Keep their exact spellings.
#[cfg(any(target_os = "macos", test))]
const PREVIOUS_MAC_ID: &str = "dev.oratype.mac";
#[cfg(any(target_os = "macos", test))]
const EARLIER_MAC_ID: &str = "dev.typelite.mac";
#[cfg(any(target_os = "macos", test))]
const PREVIOUS_RELEASE_NAME: &str = "OraType";
#[cfg(any(target_os = "macos", test))]
const PREVIOUS_DEV_NAME: &str = "OraType Dev";
#[cfg(any(target_os = "macos", test))]
const PREVIOUS_RELAY_NAME: &str = "OraType Dev Relay";
#[cfg(any(target_os = "macos", test))]
const PREVIOUS_LOG_FILE: &str = "oratype.log";
#[cfg(any(target_os = "macos", test))]
const EARLIER_LOG_FILE: &str = "typelite.log";
const PREVIOUS_DATABASE: &str = "oratype.db";
const EARLIER_DATABASE: &str = "typelite.db";

// Crash-recovery markers from older builds can still be present in a moved profile.
pub(crate) const LEGACY_MUTE_FLAGS: [&str; 2] = ["muted-by-oratype", "muted-by-typelite"];

fn exists(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(_) => Ok(true),
        Err(error) if error.kind() == ErrorKind::NotFound => Ok(false),
        Err(error) => Err(error),
    }
}

/// Within a flavor, an immediate predecessor takes priority over an older install.
#[cfg(any(target_os = "macos", test))]
fn profile_suffix(identifier: &str) -> Option<&str> {
    let suffix = identifier.strip_prefix(MUNIA_ID)?;
    (matches!(suffix, "" | ".dev" | ".relay-dev")
        || (suffix.starts_with(".relay-dev.") || suffix.starts_with(".dev."))
            && suffix
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_')))
    .then_some(suffix)
}

#[cfg(any(target_os = "macos", test))]
pub(crate) fn log_folder(identifier: &str) -> &str {
    match profile_suffix(identifier) {
        Some("") => "Munia",
        Some(".dev") => "Munia Dev",
        Some(".relay-dev") => "Munia Dev Relay",
        _ => identifier,
    }
}

#[cfg(target_os = "macos")]
pub(crate) fn run(identifier: &str) -> io::Result<()> {
    if let Some(home) = std::env::var_os("HOME") {
        move_folders(Path::new(&home), identifier)?;
    }
    Ok(())
}

#[cfg(any(target_os = "macos", test))]
fn move_folders(home: &Path, identifier: &str) -> io::Result<()> {
    let Some(suffix) = profile_suffix(identifier) else {
        return Ok(());
    };
    let library = home.join("Library");
    for parent in ["Application Support", "WebKit", "HTTPStorages"] {
        let parent = library.join(parent);
        let destination = parent.join(identifier);
        if !exists(&destination)? {
            for old_id in [PREVIOUS_MAC_ID, EARLIER_MAC_ID] {
                let source = parent.join(format!("{old_id}{suffix}"));
                if exists(&source)? {
                    fs::rename(source, &destination)?;
                    break;
                }
            }
        }
    }
    Ok(())
}

/// Move old logs before opening the new log. Keep older directories when the
/// destination already exists, including any logs from an earlier migration.
#[cfg(any(target_os = "macos", test))]
pub(crate) fn move_logs(home: &Path, identifier: &str) -> io::Result<()> {
    let old_names: &[&str] = match profile_suffix(identifier) {
        Some("") => &[PREVIOUS_RELEASE_NAME, "Typelite"],
        Some(".dev") => &[PREVIOUS_DEV_NAME, "Typelite Dev"],
        Some(".relay-dev") => &[PREVIOUS_RELAY_NAME],
        Some(_) => &[],
        None => return Ok(()),
    };
    let logs = home.join("Library/Logs");
    let destination = logs.join(log_folder(identifier));
    if !exists(&destination)? {
        for old in old_names {
            let source = logs.join(old);
            if exists(&source)? {
                fs::rename(source, &destination)?;
                break;
            }
        }
    }
    for suffix in ["", ".1"] {
        let target = destination.join(format!("munia.log{suffix}"));
        if !exists(&target)? {
            for former in [PREVIOUS_LOG_FILE, EARLIER_LOG_FILE] {
                let source = destination.join(format!("{former}{suffix}"));
                if exists(&source)? {
                    fs::rename(source, &target)?;
                    break;
                }
            }
        }
    }
    Ok(())
}

// Apply the current launch preference before deleting the corresponding old
// plists. Keep release, developer and Relay login items independent.
#[cfg(any(target_os = "macos", test))]
fn legacy_login_items<'a>(
    home: &'a Path,
    identifier: &str,
) -> impl Iterator<Item = std::path::PathBuf> + 'a {
    let names: &[&str] = match identifier {
        MUNIA_ID => &[PREVIOUS_RELEASE_NAME, "Typelite"],
        "dev.koelony.munia.dev" => &[PREVIOUS_DEV_NAME, "Typelite Dev"],
        "dev.koelony.munia.relay-dev" => &[PREVIOUS_RELAY_NAME],
        _ => &[],
    };
    names.iter().map(move |name| {
        home.join("Library/LaunchAgents")
            .join(format!("{name}.plist"))
    })
}

#[cfg(any(target_os = "macos", test))]
pub(crate) fn has_legacy_login_item(home: &Path, identifier: &str) -> bool {
    legacy_login_items(home, identifier).any(|agent| agent.is_file())
}

#[cfg(any(target_os = "macos", test))]
pub(crate) fn remove_legacy_login_items(home: &Path, identifier: &str) {
    for agent in legacy_login_items(home, identifier) {
        match fs::remove_file(agent) {
            Ok(()) => tracing::info!("Rename: removed a legacy login item"),
            Err(error) if error.kind() == ErrorKind::NotFound => {}
            Err(error) => tracing::warn!("Rename: could not remove a legacy login item: {error}"),
        }
    }
}

/// Rename the SQLite files before opening the database. Commit the move by
/// renaming the main file last, so another launch resumes after an interruption.
pub(crate) fn move_database(dir: &Path) -> io::Result<()> {
    let destination = dir.join(DATABASE);
    if exists(&destination)? {
        return Ok(());
    }
    for former in [PREVIOUS_DATABASE, EARLIER_DATABASE] {
        let source = dir.join(former);
        if !exists(&source)? {
            continue;
        }
        for suffix in ["-journal", "-wal", "-shm"] {
            let side = dir.join(format!("{former}{suffix}"));
            if exists(&side)? {
                let target = dir.join(format!("{DATABASE}{suffix}"));
                if exists(&target)? {
                    return Err(io::Error::new(
                        ErrorKind::AlreadyExists,
                        "Both old and new Munia database side files exist",
                    ));
                }
                fs::rename(side, target)?;
            }
        }
        return fs::rename(source, destination);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write(path: &Path, bytes: &str) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, bytes).unwrap();
    }

    #[test]
    fn former_profiles_move_once_with_settings_models_web_storage_and_logs() {
        for (id, service, database, log) in [
            (
                PREVIOUS_MAC_ID,
                PREVIOUS_RELEASE_NAME,
                PREVIOUS_DATABASE,
                PREVIOUS_LOG_FILE,
            ),
            (
                EARLIER_MAC_ID,
                "Typelite",
                EARLIER_DATABASE,
                EARLIER_LOG_FILE,
            ),
        ] {
            let home = tempfile::tempdir().unwrap();
            let library = home.path().join("Library");
            let support = library.join("Application Support");
            let old = support.join(id);
            write(&old.join("settings.json"), "settings");
            write(&old.join("models/example.bin"), "model");
            write(&old.join(database), "db");
            write(&old.join(format!("{database}-wal")), "wal");
            write(&old.join(format!("{database}-shm")), "shm");
            write(&library.join("WebKit").join(id).join("data"), "web");
            write(&library.join("Logs").join(service).join(log), "log");

            let new = support.join(MUNIA_ID);
            for _ in 0..2 {
                move_folders(home.path(), MUNIA_ID).unwrap();
                move_logs(home.path(), MUNIA_ID).unwrap();
                move_database(&new).unwrap();
            }
            assert!(!old.exists());
            for (path, expected) in [
                (new.join("settings.json"), "settings"),
                (new.join("models/example.bin"), "model"),
                (new.join(DATABASE), "db"),
                (new.join(format!("{DATABASE}-wal")), "wal"),
                (new.join(format!("{DATABASE}-shm")), "shm"),
                (library.join("WebKit").join(MUNIA_ID).join("data"), "web"),
                (library.join("Logs/Munia/munia.log"), "log"),
            ] {
                assert_eq!(fs::read_to_string(&path).unwrap(), expected);
            }
        }
    }

    #[test]
    fn the_current_profile_wins_and_relay_previews_keep_their_suffix() {
        let home = tempfile::tempdir().unwrap();
        let support = home.path().join("Library/Application Support");
        let old_preview = format!("{PREVIOUS_MAC_ID}.relay-dev.preview");
        for (id, text) in [
            (EARLIER_MAC_ID, "older"),
            (PREVIOUS_MAC_ID, "previous"),
            (old_preview.as_str(), "preview"),
        ] {
            write(&support.join(id).join("settings.json"), text);
        }
        move_folders(home.path(), MUNIA_ID).unwrap();
        assert_eq!(
            fs::read_to_string(support.join(MUNIA_ID).join("settings.json")).unwrap(),
            "previous"
        );
        write(
            &support.join(PREVIOUS_MAC_ID).join("settings.json"),
            "other",
        );
        move_folders(home.path(), MUNIA_ID).unwrap();
        assert_eq!(
            fs::read_to_string(support.join(MUNIA_ID).join("settings.json")).unwrap(),
            "previous"
        );
        assert!(support.join(EARLIER_MAC_ID).exists());
        assert!(support.join(PREVIOUS_MAC_ID).exists());

        let preview = "dev.koelony.munia.relay-dev.preview";
        move_folders(home.path(), preview).unwrap();
        assert_eq!(
            fs::read_to_string(support.join(preview).join("settings.json")).unwrap(),
            "preview"
        );
    }

    #[cfg(target_os = "macos")]
    #[test]
    #[ignore = "requires an explicitly isolated HOME"]
    fn first_launch_migrates_real_sqlite_and_web_storage_in_an_isolated_home() -> anyhow::Result<()>
    {
        let home = std::path::PathBuf::from(
            std::env::var_os("HOME").ok_or_else(|| anyhow::anyhow!("isolated HOME required"))?,
        );
        anyhow::ensure!(
            home.join(".munia-migration-test").is_file(),
            "isolated HOME required"
        );
        let library = home.join("Library");
        let support = library.join("Application Support");
        let old = support.join(PREVIOUS_MAC_ID);
        fs::create_dir_all(&old)?;
        {
            let db = rusqlite::Connection::open(old.join(PREVIOUS_DATABASE))?;
            db.execute_batch(
                "CREATE TABLE dictionary (word TEXT); INSERT INTO dictionary VALUES ('fixture');",
            )?;
        }
        write(&old.join("settings.json"), r#"{"fixture":true}"#);
        write(&old.join("models/model.bin"), "test model");
        write(
            &library.join("WebKit").join(PREVIOUS_MAC_ID).join("storage"),
            "test web storage",
        );
        write(
            &library
                .join("Logs")
                .join(PREVIOUS_RELEASE_NAME)
                .join(PREVIOUS_LOG_FILE),
            "test log",
        );
        for _ in 0..2 {
            run(MUNIA_ID)?;
            move_logs(&home, MUNIA_ID)?;
            move_database(&support.join(MUNIA_ID))?;
        }
        let current = support.join(MUNIA_ID);
        let db = rusqlite::Connection::open(current.join(DATABASE))?;
        let word: String = db.query_row("SELECT word FROM dictionary", [], |row| row.get(0))?;
        assert_eq!(word, "fixture");
        assert!(!old.exists());
        assert_eq!(
            fs::read_to_string(current.join("settings.json"))?,
            r#"{"fixture":true}"#
        );
        assert_eq!(
            fs::read_to_string(current.join("models/model.bin"))?,
            "test model"
        );
        assert_eq!(
            fs::read_to_string(library.join("WebKit/dev.koelony.munia/storage"))?,
            "test web storage"
        );
        assert_eq!(
            fs::read_to_string(library.join("Logs/Munia/munia.log"))?,
            "test log"
        );
        Ok(())
    }

    #[test]
    fn a_database_move_resumes_without_losing_a_moved_wal() {
        let dir = tempfile::tempdir().unwrap();
        let dir = dir.path();
        write(&dir.join(PREVIOUS_DATABASE), "db");
        write(&dir.join("munia.db-wal"), "previously moved");
        move_database(dir).unwrap();
        assert_eq!(fs::read_to_string(dir.join(DATABASE)).unwrap(), "db");
        assert_eq!(
            fs::read_to_string(dir.join("munia.db-wal")).unwrap(),
            "previously moved"
        );
    }

    #[test]
    fn legacy_login_cleanup_is_scoped_to_its_flavor() {
        let home = tempfile::tempdir().unwrap();
        let agents = home.path().join("Library/LaunchAgents");
        for name in [
            "Typelite",
            PREVIOUS_RELEASE_NAME,
            PREVIOUS_DEV_NAME,
            "Munia",
        ] {
            write(&agents.join(format!("{name}.plist")), "agent");
        }
        assert!(has_legacy_login_item(home.path(), MUNIA_ID));
        remove_legacy_login_items(home.path(), MUNIA_ID);
        assert!(!has_legacy_login_item(home.path(), MUNIA_ID));
        assert!(agents.join(format!("{PREVIOUS_DEV_NAME}.plist")).exists());
        assert!(agents.join("Munia.plist").exists());
    }
}
