//! Where Munia keeps its files.
//!
//! The installed app and macOS use the system's app data folders. A copy unpacked from the
//! portable Windows ZIP keeps everything in `userdata` next to `munia.exe`:
//!
//! - `userdata\data`: what the installed app keeps in `%APPDATA%\<identifier>`
//! - `userdata\Logs`: the log file
//! - `userdata\WebView2`: the browser profile behind the windows, with `localStorage`
//!
//! Ask this module for these folders. Tauri's own `app_data_dir()`, and store paths without a
//! folder, always mean the system's folders and would put a portable copy's files there.

use std::fs;
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use tauri::Manager;

/// In the portable ZIP. The installer leaves it out.
const PORTABLE_MARKER: &str = "munia-portable.txt";
/// Written by the installer. It wins, so a portable ZIP unpacked over an installed copy
/// doesn't move that copy's data.
const INSTALLER_MARKER: &str = "munia-nsis-install.txt";
const USER_DATA: &str = "userdata";

const DATA: &str = "data";
/// A copy of earlier data that isn't finished. It becomes `data` in one rename.
const PARTIAL_DATA: &str = "data.import";
const WEBVIEW: &str = "WebView2";
/// `localStorage` inside a WebView2 folder.
const LOCAL_STORAGE: &str = "EBWebView/Default/Local Storage";
/// Kept free after copying, for the browser profile, logs and settings.
const SPARE_BYTES: u64 = 200 * 1024 * 1024;

/// `userdata` for a portable copy in `app_folder`, or None for an installed or development copy.
/// An existing `userdata` counts too, so a lost marker never hides someone's settings.
fn user_data_in(app_folder: &Path) -> Option<PathBuf> {
    let user_data = app_folder.join(USER_DATA);
    let portable = app_folder.join(PORTABLE_MARKER).is_file() || user_data.is_dir();
    (portable && !is_installed_in(app_folder)).then_some(user_data)
}

fn is_installed_in(app_folder: &Path) -> bool {
    app_folder.join(INSTALLER_MARKER).is_file()
}

/// Whether the Windows installer created this copy.
#[cfg(target_os = "windows")]
pub fn is_installed() -> bool {
    std::env::current_exe()
        .ok()
        .and_then(|exe| exe.parent().map(is_installed_in))
        .unwrap_or(false)
}

/// The portable copy's `userdata` folder. None on macOS and Linux, and for an installed copy.
pub fn portable_root() -> Option<&'static Path> {
    static ROOT: OnceLock<Option<PathBuf>> = OnceLock::new();
    ROOT.get_or_init(|| {
        if !cfg!(target_os = "windows") {
            return None;
        }
        user_data_in(std::env::current_exe().ok()?.parent()?)
    })
    .as_deref()
}

pub fn is_portable() -> bool {
    portable_root().is_some()
}

/// Settings, dictionary, models, language presets and run timings.
pub fn app_data_dir<R: tauri::Runtime>(app: &tauri::AppHandle<R>) -> tauri::Result<PathBuf> {
    match portable_root() {
        Some(root) => Ok(data_folder(root)),
        None => app.path().app_data_dir(),
    }
}

/// The path to give the store plugin for `file`. The plugin puts a plain name in the system's
/// app data folder and keeps a full path as it is.
pub fn store_path(file: &str) -> PathBuf {
    store_path_in(portable_root(), file)
}

fn store_path_in(root: Option<&Path>, file: &str) -> PathBuf {
    root.map_or_else(|| file.into(), |root| root.join(DATA).join(file))
}

/// The pages open the same settings store as Rust.
#[tauri::command]
pub fn settings_store_path() -> PathBuf {
    store_path(crate::storage::SETTINGS_FILE)
}

/// A portable copy's log file.
pub fn portable_log_file() -> Option<PathBuf> {
    portable_root().map(|root| root.join("Logs").join("munia.log"))
}

/// A portable copy's browser profile. The installed app leaves the choice to Tauri.
pub fn portable_webview_dir() -> Option<PathBuf> {
    portable_root().map(|root| root.join(WEBVIEW))
}

/// Creates `root` and checks that files can be saved in it.
pub fn ensure_writable(root: &Path) -> io::Result<()> {
    fs::create_dir_all(root)?;
    let probe = root.join(format!(".write-check-{}", std::process::id()));
    fs::write(&probe, b"munia")?;
    fs::remove_file(&probe)
}

/// Until `data` exists, a portable copy has not chosen between earlier data and a fresh start.
pub fn needs_first_run(root: &Path) -> bool {
    !root.join(DATA).exists()
}

/// The data folder of the portable copy in `root`.
pub fn data_folder(root: &Path) -> PathBuf {
    root.join(DATA)
}

/// Starts with new settings.
pub fn start_fresh(root: &Path) -> io::Result<()> {
    remove_unfinished(root)?;
    fs::create_dir_all(root.join(DATA))
}

/// The system folders used by the installed app and by portable copies before `userdata`.
pub struct EarlierData {
    pub data: PathBuf,
    pub webview: PathBuf,
}

impl EarlierData {
    pub fn exists(&self) -> bool {
        [crate::storage::SETTINGS_FILE, "munia.db", "models"]
            .iter()
            .any(|name| self.data.join(name).exists())
    }

    pub fn size(&self) -> io::Result<u64> {
        Ok(total_size(&list_files(&self.data, skip_data)?))
    }
}

#[derive(Debug)]
pub enum ImportError {
    Cancelled,
    NoSpace { needed: u64, available: u64 },
    Io(io::Error),
}

impl From<io::Error> for ImportError {
    fn from(error: io::Error) -> Self {
        Self::Io(error)
    }
}

/// Copies `earlier` into `root`, only reading the originals. `data` appears when everything
/// has been copied, so a copy that is cancelled, fails or loses power starts again next time.
/// `progress` gets the bytes copied and the total, and returns false to cancel.
pub fn import(
    root: &Path,
    earlier: &EarlierData,
    available_space: impl Fn(&Path) -> io::Result<u64>,
    progress: &mut dyn FnMut(u64, u64) -> bool,
) -> Result<(), ImportError> {
    remove_unfinished(root)?;
    let result = import_files(root, earlier, available_space, progress);
    if result.is_err() {
        // The next attempt also clears this, in case it fails now.
        let _ = remove_unfinished(root);
    }
    result
}

fn import_files(
    root: &Path,
    earlier: &EarlierData,
    available_space: impl Fn(&Path) -> io::Result<u64>,
    progress: &mut dyn FnMut(u64, u64) -> bool,
) -> Result<(), ImportError> {
    let files = list_files(&earlier.data, skip_data)?;
    let total = total_size(&files);
    let needed = total + SPARE_BYTES;
    let available = available_space(root)?;
    if available < needed {
        return Err(ImportError::NoSpace { needed, available });
    }

    let partial = root.join(PARTIAL_DATA);
    fs::create_dir_all(&partial)?;
    copy_files(&earlier.data, &partial, &files, progress)?;

    // Holds the interface language and who is signed in. Losing it costs little, so a profile
    // that can't be read doesn't stop the copy.
    let storage = earlier.webview.join(LOCAL_STORAGE);
    if storage.is_dir() {
        let target = root.join(WEBVIEW).join(LOCAL_STORAGE);
        let copied = list_files(&storage, |path| path.ends_with("LOCK"))
            .map_err(ImportError::from)
            .and_then(|files| copy_files(&storage, &target, &files, &mut |_, _| true));
        if copied.is_err() {
            tracing::warn!("Portable data: the window's saved state could not be copied");
            fs::remove_dir_all(root.join(WEBVIEW))?;
        }
    }

    rename_when_free(&partial, &root.join(DATA))?;
    Ok(())
}

/// Removes what an unfinished first run left. The windows open after the first run, so until
/// `data` exists the browser profile holds only copied files.
fn remove_unfinished(root: &Path) -> io::Result<()> {
    for name in [PARTIAL_DATA, WEBVIEW] {
        match fs::remove_dir_all(root.join(name)) {
            Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(error),
            _ => {}
        }
    }
    Ok(())
}

/// Built-in search is a Python environment that only works in the folder it was set up in.
/// Unfinished downloads and process ids are of no use to another copy.
fn skip_data(path: &Path) -> bool {
    path == Path::new("search")
        || path
            .extension()
            .is_some_and(|extension| extension == "part" || extension == "pid")
}

/// Every file under `folder` with its size, as paths relative to it.
fn list_files(folder: &Path, skip: impl Fn(&Path) -> bool) -> io::Result<Vec<(PathBuf, u64)>> {
    let mut files = Vec::new();
    let mut folders = vec![PathBuf::new()];
    while let Some(parent) = folders.pop() {
        for entry in fs::read_dir(folder.join(&parent))? {
            let path = parent.join(entry?.file_name());
            if skip(&path) {
                continue;
            }
            // Follows links: someone may keep `models` on another drive.
            let metadata = fs::metadata(folder.join(&path))?;
            if !metadata.is_dir() {
                files.push((path, metadata.len()));
            } else if path.components().count() < 32 {
                folders.push(path);
            } else {
                return Err(io::Error::other("a folder links back to itself"));
            }
        }
    }
    Ok(files)
}

fn total_size(files: &[(PathBuf, u64)]) -> u64 {
    files.iter().map(|(_, size)| size).sum()
}

fn copy_files(
    from: &Path,
    to: &Path,
    files: &[(PathBuf, u64)],
    progress: &mut dyn FnMut(u64, u64) -> bool,
) -> Result<(), ImportError> {
    let total = total_size(files);
    let mut copied = 0;
    let mut buffer = vec![0; 1024 * 1024];
    for (path, _) in files {
        let target = to.join(path);
        if let Some(parent) = target.parent() {
            fs::create_dir_all(parent)?;
        }
        let mut source = fs::File::open(from.join(path))?;
        let mut target = fs::File::create(target)?;
        loop {
            if !progress(copied, total) {
                return Err(ImportError::Cancelled);
            }
            let length = source.read(&mut buffer)?;
            if length == 0 {
                break;
            }
            target.write_all(&buffer[..length])?;
            copied += length as u64;
        }
        // On disk before `data` appears, also when a USB drive is pulled out.
        target.sync_all()?;
    }
    Ok(())
}

/// Windows refuses to rename a folder while a virus scanner reads the new files in it.
fn rename_when_free(from: &Path, to: &Path) -> io::Result<()> {
    let mut attempts = 0;
    loop {
        match fs::rename(from, to) {
            Err(error) if error.kind() == io::ErrorKind::PermissionDenied && attempts < 20 => {
                attempts += 1;
                std::thread::sleep(std::time::Duration::from_millis(250));
            }
            result => return result,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write(path: PathBuf, content: &str) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, content).unwrap();
    }

    fn contents(folder: &Path) -> Vec<(PathBuf, Vec<u8>)> {
        let mut files: Vec<_> = list_files(folder, |_| false)
            .unwrap()
            .into_iter()
            .map(|(path, _)| (path.clone(), fs::read(folder.join(path)).unwrap()))
            .collect();
        files.sort();
        files
    }

    /// System folders with synthetic data, and an empty `userdata`.
    fn fixture() -> (tempfile::TempDir, EarlierData, PathBuf) {
        let dir = tempfile::tempdir().unwrap();
        let earlier = EarlierData {
            data: dir.path().join("Roaming"),
            webview: dir.path().join("Local"),
        };
        write(earlier.data.join("settings.json"), "settings");
        write(earlier.data.join("munia.db"), "dictionary");
        write(earlier.data.join("models/speech.bin"), "speech model");
        let storage = earlier.webview.join(LOCAL_STORAGE);
        write(storage.join("leveldb/000003.log"), "language");
        write(storage.join("leveldb/LOCK"), "");
        write(earlier.webview.join("EBWebView/Default/Cache/1"), "cache");
        let root = dir.path().join("Munia/userdata");
        fs::create_dir_all(&root).unwrap();
        (dir, earlier, root)
    }

    fn plenty(_: &Path) -> io::Result<u64> {
        Ok(u64::MAX)
    }

    #[test]
    fn the_files_next_to_the_app_decide_whether_it_is_portable() {
        for (name, files, portable) in [
            (
                "development build or a release before userdata",
                &[][..],
                false,
            ),
            ("unpacked ZIP", &[PORTABLE_MARKER], true),
            ("marker deleted", &["userdata/data/settings.json"], true),
            ("installed", &[INSTALLER_MARKER], false),
            (
                "ZIP unpacked over an installed copy",
                &[INSTALLER_MARKER, PORTABLE_MARKER],
                false,
            ),
        ] {
            let folder = tempfile::tempdir().unwrap();
            for file in files {
                write(folder.path().join(file), "");
            }
            assert_eq!(
                user_data_in(folder.path()),
                portable.then(|| folder.path().join("userdata")),
                "{name}"
            );
        }
    }

    #[test]
    fn other_copies_keep_the_system_folders() {
        assert_eq!(portable_root(), None);
        assert_eq!(portable_log_file(), None);
        assert_eq!(portable_webview_dir(), None);
        assert_eq!(settings_store_path(), PathBuf::from("settings.json"));
        let app = tauri::test::mock_app();
        assert_eq!(
            app_data_dir(app.handle()).unwrap(),
            app.path().app_data_dir().unwrap()
        );
    }

    #[test]
    fn the_store_plugin_keeps_a_portable_path() {
        use tauri_plugin_store::StoreExt;

        let root = tempfile::tempdir().unwrap();
        let app = tauri::test::mock_builder()
            .plugin(tauri_plugin_store::Builder::default().build())
            .build(tauri::test::mock_context(tauri::test::noop_assets()))
            .unwrap();
        let store = app
            .store(store_path_in(Some(root.path()), "settings.json"))
            .unwrap();
        store.set("saved", true);
        store.save().unwrap();
        assert!(root.path().join("data/settings.json").is_file());
    }

    #[test]
    fn earlier_data_is_copied_and_the_originals_stay() {
        let (dir, earlier, root) = fixture();
        write(earlier.data.join("search/installed.json"), "python");
        write(earlier.data.join("models/other.bin.part"), "unfinished");
        write(earlier.data.join("llama-server.pid"), "123");
        let before = (contents(&earlier.data), contents(&earlier.webview));
        assert!(earlier.exists());
        assert!(needs_first_run(&root));

        let mut last = (0, 0);
        import(&root, &earlier, plenty, &mut |copied, total| {
            last = (copied, total);
            true
        })
        .unwrap();

        assert_eq!(last, (earlier.size().unwrap(), earlier.size().unwrap()));
        assert_eq!(
            contents(&root),
            [
                (
                    Path::new("WebView2")
                        .join(LOCAL_STORAGE)
                        .join("leveldb/000003.log"),
                    b"language".to_vec()
                ),
                ("data/models/speech.bin".into(), b"speech model".to_vec()),
                ("data/munia.db".into(), b"dictionary".to_vec()),
                ("data/settings.json".into(), b"settings".to_vec()),
            ]
        );
        assert!(!needs_first_run(&root));
        assert_eq!(
            before,
            (contents(&earlier.data), contents(&earlier.webview))
        );
        drop(dir);
    }

    #[test]
    fn a_cancelled_copy_leaves_nothing_and_asks_again() {
        let (_dir, earlier, root) = fixture();
        let before = contents(&earlier.data);
        let result = import(&root, &earlier, plenty, &mut |copied, _| copied == 0);
        assert!(matches!(result, Err(ImportError::Cancelled)));
        assert!(contents(&root).is_empty());
        assert!(needs_first_run(&root));
        assert_eq!(contents(&earlier.data), before);
    }

    #[test]
    fn a_copy_cut_off_by_a_crash_starts_again() {
        let (_dir, earlier, root) = fixture();
        write(root.join(PARTIAL_DATA).join("models/speech.bin"), "spee");
        write(root.join(PARTIAL_DATA).join("deleted-since.json"), "old");
        assert!(needs_first_run(&root));
        import(&root, &earlier, plenty, &mut |_, _| true).unwrap();
        assert_eq!(
            fs::read(root.join("data/models/speech.bin")).unwrap(),
            b"speech model"
        );
        assert!(!root.join("data/deleted-since.json").exists());
        assert!(!root.join(PARTIAL_DATA).exists());
    }

    #[test]
    fn a_full_drive_is_reported_before_copying() {
        let (_dir, earlier, root) = fixture();
        let result = import(&root, &earlier, |_| Ok(10), &mut |_, _| {
            panic!("nothing should be copied")
        });
        let size = earlier.size().unwrap();
        assert!(matches!(
            result,
            Err(ImportError::NoSpace { needed, available: 10 }) if needed == size + SPARE_BYTES
        ));
        assert!(needs_first_run(&root));
    }

    #[test]
    fn a_fresh_start_ignores_earlier_data_for_good() {
        let (_dir, earlier, root) = fixture();
        write(root.join(PARTIAL_DATA).join("settings.json"), "half");
        start_fresh(&root).unwrap();
        assert!(contents(&root).is_empty());
        assert!(!needs_first_run(&root));
        assert!(earlier.exists());
    }

    #[test]
    fn a_folder_that_cannot_be_written_is_an_error() {
        let dir = tempfile::tempdir().unwrap();
        ensure_writable(&dir.path().join("Munia/userdata")).unwrap();
        assert!(contents(dir.path()).is_empty(), "the check cleans up");

        // A file where a folder is needed fails the same way for every user, administrators too.
        let blocked = dir.path().join("blocked");
        fs::write(&blocked, "").unwrap();
        assert!(ensure_writable(&blocked).is_err());
        assert!(ensure_writable(&blocked.join("userdata")).is_err());
    }

    #[cfg(unix)]
    #[test]
    fn a_read_only_folder_is_an_error() {
        use std::os::unix::fs::PermissionsExt;

        let dir = tempfile::tempdir().unwrap();
        fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o500)).unwrap();
        // The superuser can write anywhere.
        if fs::write(dir.path().join("probe"), "").is_ok() {
            return;
        }
        let error = ensure_writable(&dir.path().join("userdata")).unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::PermissionDenied);
    }
}
