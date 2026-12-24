//! What a portable copy does when it starts on Windows: check its `userdata` folder, offer to
//! copy earlier data once, and look after its own start-at-login entry.
//!
//! These run before Munia has a window, so they use Windows' own message and progress boxes.

use tauri::Manager;
use windows::core::HSTRING;
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED,
};
use windows::Win32::UI::Shell::{
    CLSID_ProgressDialog, IProgressDialog, PROGDLG_AUTOTIME, PROGDLG_NOMINIMIZE,
};
use windows_sys::Win32::UI::WindowsAndMessaging::{
    MessageBoxW, IDNO, IDYES, MB_ICONERROR, MB_ICONQUESTION, MB_OK, MB_SETFOREGROUND,
    MB_YESNOCANCEL,
};

use crate::data_location::{self, EarlierData, ImportError};
use crate::login_item::{self, Startup};
use crate::APP_NAME;

fn message_box(text: &str, style: u32) -> i32 {
    let text = HSTRING::from(text);
    let title = HSTRING::from(APP_NAME);
    // SAFETY: both strings end with a NUL and outlive the call; no owner window is needed.
    unsafe {
        MessageBoxW(
            std::ptr::null_mut(),
            text.as_ptr(),
            title.as_ptr(),
            style | MB_SETFOREGROUND,
        )
    }
}

/// Ends the app with an explanation when a portable copy can't save next to itself. Using the
/// system folders instead would scatter settings without telling anyone.
pub fn require_writable_user_data() {
    let Some(root) = data_location::portable_root() else {
        return;
    };
    if let Err(error) = data_location::ensure_writable(root) {
        message_box(
            &format!(
                "{APP_NAME} can't save files in its folder.\n\n\
                 This portable copy keeps everything in the \"userdata\" folder next to \
                 munia.exe. Move the whole folder to a place where you can save files, such as \
                 Documents, then start it again.\n\n{error}"
            ),
            MB_OK | MB_ICONERROR,
        );
        std::process::exit(1);
    }
}

/// On a portable copy's first start, offers to copy the data an earlier version kept in the
/// system folders. Registered after the single-instance plugin, so no other copy is using that
/// data, and before anything reads settings.
pub fn first_run_plugin() -> tauri::plugin::TauriPlugin<tauri::Wry> {
    tauri::plugin::Builder::new("portable-data")
        .setup(|app, _| {
            if let Some(root) = data_location::portable_root() {
                if data_location::needs_first_run(root) {
                    if let Err(error) = first_run(app, root) {
                        message_box(
                            &format!("{APP_NAME} couldn't set up its folder.\n\n{error}"),
                            MB_OK | MB_ICONERROR,
                        );
                        app.cleanup_before_exit();
                        std::process::exit(1);
                    }
                }
            }
            Ok(())
        })
        .build()
}

fn first_run(app: &tauri::AppHandle, root: &std::path::Path) -> tauri::Result<()> {
    let earlier = EarlierData {
        data: app.path().app_data_dir()?,
        webview: app.path().app_local_data_dir()?,
    };
    let mut copy = earlier.exists();
    while copy {
        let size = earlier.size().map(size_label).unwrap_or_default();
        let question = format!(
            "Copy your existing {APP_NAME} settings and models into this folder?{size}\n\n\
             This portable copy now keeps everything in the \"userdata\" folder next to \
             munia.exe. The originals stay where they are.\n\n\
             Yes: copy them\nNo: start with new settings\nCancel: close {APP_NAME}"
        );
        match message_box(&question, MB_YESNOCANCEL | MB_ICONQUESTION) {
            IDYES => {}
            IDNO => {
                copy = false;
                continue;
            }
            _ => {
                app.cleanup_before_exit();
                std::process::exit(0);
            }
        }
        let progress = Progress::start();
        let result = data_location::import(
            root,
            &earlier,
            crate::stt::models::disk_available_space,
            &mut |copied, total| progress.update(copied, total),
        );
        drop(progress);
        let problem = match result {
            Ok(()) => {
                tracing::info!("Portable data: copied the earlier data");
                return Ok(());
            }
            Err(ImportError::Cancelled) => continue,
            Err(ImportError::NoSpace { needed, available }) => format!(
                "There isn't enough free space: {} needed, {} free.",
                gigabytes(needed),
                gigabytes(available)
            ),
            Err(ImportError::Io(error)) => error.to_string(),
        };
        tracing::warn!("Portable data: copying failed: {problem}");
        message_box(
            &format!(
                "{APP_NAME} couldn't copy your settings and models. The originals haven't \
                 changed.\n\n{problem}"
            ),
            MB_OK | MB_ICONERROR,
        );
    }
    data_location::start_fresh(root)?;
    tracing::info!("Portable data: started with new settings");
    Ok(())
}

fn size_label(bytes: u64) -> String {
    format!(" ({})", gigabytes(bytes))
}

fn gigabytes(bytes: u64) -> String {
    format!("{:.1} GB", bytes as f64 / 1e9)
}

/// Windows' progress box. It has its own thread, so it stays responsive while files are copied.
/// Copying goes on without it if it can't be shown.
struct Progress(Option<IProgressDialog>);

impl Progress {
    fn start() -> Self {
        // SAFETY: called on the main thread, where Tauri uses the same apartment type; asking
        // for it again only adds a reference.
        let dialog = unsafe {
            let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
            CoCreateInstance::<_, IProgressDialog>(
                &CLSID_ProgressDialog,
                None,
                CLSCTX_INPROC_SERVER,
            )
        };
        let shown = dialog.and_then(|dialog| {
            // SAFETY: the strings outlive the calls, which copy them.
            unsafe {
                dialog.SetTitle(&HSTRING::from(APP_NAME))?;
                dialog.SetLine(
                    1,
                    &HSTRING::from("Copying settings and models"),
                    false,
                    None,
                )?;
                dialog.StartProgressDialog(
                    None,
                    None::<&windows::core::IUnknown>,
                    PROGDLG_AUTOTIME | PROGDLG_NOMINIMIZE,
                    None,
                )?;
            }
            Ok(dialog)
        });
        Self(shown.ok())
    }

    /// Returns false once the user has pressed Cancel.
    fn update(&self, copied: u64, total: u64) -> bool {
        let Some(dialog) = &self.0 else {
            return true;
        };
        // SAFETY: `dialog` is a live COM object used on the thread that created it.
        unsafe {
            let _ = dialog.SetProgress64(copied, total);
            !dialog.HasUserCancelled().as_bool()
        }
    }
}

impl Drop for Progress {
    fn drop(&mut self) {
        if let Some(dialog) = &self.0 {
            // SAFETY: as in `update`.
            let _ = unsafe { dialog.StopProgressDialog() };
        }
    }
}

/// Makes "Launch at login" show what this device really does for this portable copy. A folder
/// that travels between devices must not add itself to each one's startup, and must leave an
/// installed copy's entry alone.
pub fn sync_auto_start(
    app: &tauri::AppHandle,
    config_manager: &crate::storage::ConfigManager,
    config: &mut crate::storage::AppConfig,
) {
    use tauri_plugin_autostart::ManagerExt;

    let Ok(exe) = std::env::current_exe() else {
        return;
    };
    let entry = |name: &str| {
        crate::platform::read_reg_sz(
            windows_sys::Win32::System::Registry::HKEY_CURRENT_USER,
            login_item::RUN_KEY,
            name,
        )
    };
    let autolaunch = app.autolaunch();

    // Portable copies used the installed app's name before `userdata`.
    let had_old_entry = entry(APP_NAME).is_some_and(|command| login_item::starts(&command, &exe));
    let own_entry = entry(&login_item::name());
    let enabled = match login_item::at_startup(
        config.auto_start,
        had_old_entry,
        own_entry.as_deref(),
        &exe,
        |path| path.exists(),
    ) {
        Startup::Register => match autolaunch.enable() {
            Ok(()) => true,
            Err(error) => {
                tracing::warn!("Failed to refresh launch at startup: {error}");
                false
            }
        },
        // Task Manager can switch an entry off without removing it.
        Startup::Registered => autolaunch.is_enabled().unwrap_or(false),
        Startup::NotRegistered => false,
    };
    if had_old_entry && enabled == config.auto_start {
        if let Err(error) = login_item::remove(APP_NAME) {
            tracing::warn!("Failed to remove the old launch at startup entry: {error}");
        }
    }
    if config.auto_start != enabled {
        config.auto_start = enabled;
        if let Err(error) = tauri::async_runtime::block_on(config_manager.save(config)) {
            tracing::warn!("Failed to persist launch at startup status after sync: {error}");
        }
    }
}
