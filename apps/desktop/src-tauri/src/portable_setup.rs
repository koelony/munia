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
use crate::portable_text::{interface_language, portable_text, saved_language, PortableText};
use crate::APP_NAME;

/// The words to use: the language saved in `data`, or else the one Windows is shown in.
fn text_for(data: &std::path::Path) -> PortableText {
    match saved_language(data) {
        Some(language) => portable_text(&language),
        None => portable_text(interface_language(&windows_language().unwrap_or_default())),
    }
}

/// The first of the display languages chosen in Windows, such as `zh-HK`.
fn windows_language() -> Option<String> {
    use windows_sys::Win32::Globalization::{GetUserPreferredUILanguages, MUI_LANGUAGE_NAME};

    let (mut count, mut length) = (0, 0);
    // SAFETY: without a buffer, the call only reports the length it needs.
    let sized = unsafe {
        GetUserPreferredUILanguages(
            MUI_LANGUAGE_NAME,
            &mut count,
            std::ptr::null_mut(),
            &mut length,
        )
    };
    if sized == 0 {
        return None;
    }
    let mut names = vec![0u16; length as usize];
    // SAFETY: `names` holds `length` characters.
    let filled = unsafe {
        GetUserPreferredUILanguages(
            MUI_LANGUAGE_NAME,
            &mut count,
            names.as_mut_ptr(),
            &mut length,
        )
    };
    let first = names.split(|unit| *unit == 0).next()?;
    (filled != 0 && !first.is_empty()).then(|| String::from_utf16_lossy(first))
}

fn message_box(text: &str, style: u32) -> i32 {
    let text = HSTRING::from(text.replace("{app}", APP_NAME));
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
                "{}\n\n{error}",
                text_for(&data_location::data_folder(root)).not_writable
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
                    let text = text_for(&app.path().app_data_dir()?);
                    if let Err(error) = first_run(app, root, &text) {
                        message_box(
                            &format!("{}\n\n{error}", text.setup_failed),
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

fn first_run(
    app: &tauri::AppHandle,
    root: &std::path::Path,
    text: &PortableText,
) -> tauri::Result<()> {
    let earlier = EarlierData {
        data: app.path().app_data_dir()?,
        webview: app.path().app_local_data_dir()?,
    };
    let mut copy = earlier.exists();
    while copy {
        let size = earlier.size().map(size_label).unwrap_or_default();
        let question = format!("{}{size}\n\n{}", text.copy_question, text.copy_details);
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
        let progress = Progress::start(text.copying);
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
            Err(ImportError::NoSpace { needed, available }) => text
                .no_space
                .replace("{needed}", &gigabytes(needed))
                .replace("{free}", &gigabytes(available)),
            Err(ImportError::Io(error)) => error.to_string(),
        };
        tracing::warn!("Portable data: copying failed: {problem}");
        message_box(
            &format!("{}\n\n{problem}", text.copy_failed),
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
    fn start(line: &str) -> Self {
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
                dialog.SetLine(1, &HSTRING::from(line), false, None)?;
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
