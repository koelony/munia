#[cfg(all(
    feature = "cloud-integration",
    not(debug_assertions),
    not(any(feature = "cloud-staging", feature = "cloud-production"))
))]
compile_error!("Choose cloud-staging or cloud-production for a Cloud release.");

#[cfg(all(feature = "relay-poc", not(debug_assertions)))]
compile_error!("The Relay proof-of-concept tools require a debug build.");

pub mod app_detector;
pub mod ask_panel;
pub mod audio;
mod capsule_diagnostics;
mod capsule_state;
pub mod commands;
pub mod copy_pill;
mod copy_pill_hit_test;
pub mod credentials;
pub mod cursor_context;
pub mod data_location;
#[cfg(any(feature = "dev-build", feature = "cloud-staging", test))]
mod dev_log;
pub mod dictionary_io;
pub mod error;
pub mod hands_free;
pub mod hotkey;
mod http_client;
#[cfg(target_os = "linux")]
mod linux_x11;
pub mod llm;
mod login_item;
mod meeting;
/// Native listener types exposed at their original crate path.
pub mod native_hotkey {
    pub use crate::hotkey::listener::*;
}
pub mod native_keys;
pub mod output;
pub mod overlay_window;
pub mod pipeline;
pub mod platform;
#[cfg(target_os = "windows")]
mod portable_setup;
#[cfg(any(target_os = "windows", test))]
mod portable_text;
pub mod readiness;
pub mod recording_deadline;
#[cfg(feature = "cloud-integration")]
mod relay_account_http;
#[cfg(feature = "cloud-integration")]
pub mod relay_client;
#[cfg(feature = "cloud-integration")]
mod relay_health;
#[cfg(feature = "cloud-integration")]
mod relay_host;
#[cfg(feature = "cloud-integration")]
mod relay_models;
#[cfg(feature = "cloud-integration")]
mod relay_session;
#[cfg(any(feature = "relay-poc", feature = "cloud-integration"))]
pub mod relay_wav;
pub mod search_server;
pub mod selection;
pub mod shortcut_gate;
pub mod speed_stats;
pub mod storage;
pub mod stt;
pub mod timing;
pub mod tray;
pub mod updates;
pub mod voice_intent;
pub mod web_search;
pub mod window_shown;
pub mod windows_backdrop;

pub use hotkey::{default_ask_shortcut, default_shortcut, parse_hotkey};
pub use tray::{refresh_tray, TrayHandle};

use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Emitter, Manager};
use tauri_plugin_store::StoreExt;
use tracing_subscriber::EnvFilter;

use std::sync::{Arc, Mutex};

fn build_shared_http_client() -> reqwest::Client {
    http_client::shared_builder()
        .build()
        .expect("Failed to create HTTP client")
}

/// Cached hotkey mode to avoid loading config from disk on every keypress.
/// Updated whenever config is saved.
pub struct HotkeyModeCache(pub Arc<Mutex<String>>);

/// Cached Ask Anything hotkey to route global-shortcut events without disk I/O.
pub struct AskHotkeyCache(pub Arc<Mutex<String>>);

/// Cached registered hotkey roles to route global-shortcut events without disk I/O.
pub struct HotkeyRoleCache(pub Arc<Mutex<hotkey::HotkeyRegistrationPlan>>);

/// Cached close_to_tray setting to avoid blocking I/O in the window close handler.
pub struct CloseToTrayCache(pub Arc<Mutex<bool>>);

/// Last global-hotkey registration error, if startup or settings registration failed.
pub struct HotkeyRegistrationError(pub Arc<Mutex<Option<String>>>);

#[derive(Debug, Clone, PartialEq, Eq)]
struct AutoStartSyncOutcome {
    config_auto_start: bool,
    error: Option<String>,
}

#[cfg(any(target_os = "macos", test))]
fn unescape_plist_xml(value: &str) -> String {
    value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}

#[cfg(any(target_os = "macos", test))]
fn launch_agent_program_path(plist_contents: &str) -> Option<String> {
    let key_idx = plist_contents.find("<key>ProgramArguments</key>")?;
    let after_key = &plist_contents[key_idx + "<key>ProgramArguments</key>".len()..];
    let array_start = after_key.find("<array>")? + "<array>".len();
    let after_array_open = &after_key[array_start..];
    let array_end = after_array_open.find("</array>")?;
    let array_body = &after_array_open[..array_end];
    let string_start = array_body.find("<string>")? + "<string>".len();
    let after_string_open = &array_body[string_start..];
    let string_end = after_string_open.find("</string>")?;
    let raw = after_string_open[..string_end].trim();
    if raw.is_empty() {
        return None;
    }
    Some(unescape_plist_xml(raw))
}

#[cfg(any(target_os = "macos", test))]
fn launch_agent_needs_refresh(plist_contents: &str, current_exe: &std::path::Path) -> bool {
    let Some(registered) = launch_agent_program_path(plist_contents) else {
        return true;
    };
    std::path::Path::new(&registered) != current_exe
}

fn current_launch_agent_needs_refresh() -> bool {
    #[cfg(target_os = "macos")]
    {
        let Some(home) = std::env::var_os("HOME").map(std::path::PathBuf::from) else {
            return false;
        };
        let plist_path = home
            .join("Library/LaunchAgents")
            .join(format!("{APP_NAME}.plist"));
        let Ok(contents) = std::fs::read_to_string(&plist_path) else {
            return false;
        };
        let Ok(exe) = std::env::current_exe() else {
            return false;
        };
        let current_exe = exe.canonicalize().unwrap_or(exe);
        launch_agent_needs_refresh(&contents, &current_exe)
    }
    #[cfg(not(target_os = "macos"))]
    {
        false
    }
}

fn reconcile_auto_start_preference(
    desired_enabled: bool,
    current_enabled: Result<bool, String>,
    needs_refresh: bool,
    apply: impl FnOnce(bool) -> Result<(), String>,
) -> AutoStartSyncOutcome {
    let current_enabled = match current_enabled {
        Ok(enabled) => enabled,
        Err(error) => {
            return AutoStartSyncOutcome {
                config_auto_start: desired_enabled,
                error: Some(format!("Failed to read launch at startup status: {error}")),
            };
        }
    };

    let should_refresh = desired_enabled && current_enabled && needs_refresh;
    if current_enabled == desired_enabled && !should_refresh {
        return AutoStartSyncOutcome {
            config_auto_start: desired_enabled,
            error: None,
        };
    }

    match apply(desired_enabled) {
        Ok(()) => AutoStartSyncOutcome {
            config_auto_start: desired_enabled,
            error: None,
        },
        Err(error) => {
            let action = if desired_enabled { "enable" } else { "disable" };
            AutoStartSyncOutcome {
                config_auto_start: current_enabled,
                error: Some(format!("Failed to {action} launch at startup: {error}")),
            }
        }
    }
}

/// Show or hide the Dock icon (Settings → System → "Show in Dock").
///
/// On macOS every app has an *activation policy*:
/// - `ActivationPolicy::Regular` is a normal app: Dock icon, and its own menu bar when focused.
/// - `ActivationPolicy::Accessory` is a menu-bar utility: no Dock icon and no app menu bar,
///   but it can still open windows. Munia's tray (menu-bar) icon keeps working either way.
///
/// Switching the policy while the app runs can hide its windows, so if the main window was
/// visible it is shown and focused again afterwards. `set_activation_policy` is queued on the
/// main event loop, and the re-show is queued after it so it runs once the switch is done.
/// Does nothing on other platforms.
pub(crate) fn apply_dock_visibility(app: &tauri::AppHandle, show_in_dock: bool) {
    #[cfg(target_os = "macos")]
    {
        let main_was_visible = app
            .get_webview_window("main")
            .and_then(|window| window.is_visible().ok())
            .unwrap_or(false);
        change_dock_visibility(
            show_in_dock,
            main_was_visible,
            |policy| app.set_activation_policy(policy),
            || apply_overlay_windows(app),
            || {
                let handle = app.clone();
                let _ = app.run_on_main_thread(move || {
                    if let Some(window) = handle.get_webview_window("main") {
                        let _ = window.show();
                        let _ = window.set_focus();
                    }
                });
            },
        );
    }
    #[cfg(not(target_os = "macos"))]
    let _ = (app, show_in_dock);
}

#[cfg(target_os = "macos")]
fn change_dock_visibility(
    show_in_dock: bool,
    main_was_visible: bool,
    set_policy: impl FnOnce(tauri::ActivationPolicy) -> tauri::Result<()>,
    apply_overlays: impl FnOnce(),
    queue_show_main: impl FnOnce(),
) {
    let policy = if show_in_dock {
        tauri::ActivationPolicy::Regular
    } else {
        tauri::ActivationPolicy::Accessory
    };
    if let Err(error) = set_policy(policy) {
        tracing::warn!("Failed to set macOS activation policy: {error}");
        return;
    }
    apply_overlays();
    if main_was_visible {
        queue_show_main();
    }
}

#[cfg(all(test, target_os = "macos"))]
mod dock_tests {
    use super::*;
    use std::cell::RefCell;

    #[test]
    fn changing_policy_restores_overlays_then_only_a_previously_visible_main_window() {
        for dock in [false, true] {
            for visible in [false, true] {
                let operations = RefCell::new(Vec::new());
                change_dock_visibility(
                    dock,
                    visible,
                    |policy| {
                        assert!(matches!(
                            (dock, policy),
                            (true, tauri::ActivationPolicy::Regular)
                                | (false, tauri::ActivationPolicy::Accessory)
                        ));
                        operations.borrow_mut().push("policy");
                        Ok(())
                    },
                    || operations.borrow_mut().push("overlays"),
                    || operations.borrow_mut().push("main"),
                );
                let mut expected = vec!["policy", "overlays"];
                if visible {
                    expected.push("main");
                }
                assert_eq!(operations.into_inner(), expected);
            }
        }
    }

    #[test]
    fn rejected_policy_leaves_window_focus_alone() {
        change_dock_visibility(
            true,
            true,
            |_| Err(std::io::Error::other("fixture").into()),
            || panic!("unexpected overlay change"),
            || panic!("unexpected focus change"),
        );
    }
}

/// Labels of the windows that float over other apps: the pill and the Ask panel.
#[cfg(any(target_os = "macos", target_os = "windows", test))]
const OVERLAY_WINDOW_LABELS: [&str; 2] = ["capsule", ask_panel::ASK_WINDOW_LABEL];

/// Lets the pill and the Ask panel show over full-screen apps (see `overlay_window`).
#[cfg(any(target_os = "macos", target_os = "windows"))]
pub(crate) fn apply_overlay_windows(app: &tauri::AppHandle) {
    for label in OVERLAY_WINDOW_LABELS {
        if let Some(window) = app.get_webview_window(label) {
            overlay_window::make_overlay(&window);
        }
    }
}

fn sync_auto_start_preference(
    app: &tauri::AppHandle,
    config_manager: &storage::ConfigManager,
    config: &mut storage::AppConfig,
) {
    use tauri_plugin_autostart::ManagerExt;

    #[cfg(target_os = "windows")]
    if data_location::is_portable() {
        return portable_setup::sync_auto_start(app, config_manager, config);
    }

    let autolaunch = app.autolaunch();
    let current_enabled = autolaunch.is_enabled().map_err(|e| e.to_string());
    let needs_refresh = config.auto_start
        && matches!(current_enabled, Ok(true))
        && current_launch_agent_needs_refresh();
    if needs_refresh {
        tracing::info!(
            "Launch at login plist points to a stale executable; refreshing for {APP_NAME}"
        );
    }
    let outcome = reconcile_auto_start_preference(
        config.auto_start,
        current_enabled,
        needs_refresh,
        |enabled| {
            if enabled {
                autolaunch.enable()
            } else {
                autolaunch.disable()
            }
            .map_err(|e| e.to_string())
        },
    );

    if let Some(error) = &outcome.error {
        tracing::warn!("{error}");
    }

    if config.auto_start != outcome.config_auto_start {
        config.auto_start = outcome.config_auto_start;
        if let Err(error) = tauri::async_runtime::block_on(config_manager.save(config)) {
            tracing::warn!("Failed to persist launch at startup status after sync: {error}");
        }
    }
}

#[cfg(any(target_os = "macos", test))]
fn should_restore_main_window_on_reopen(_has_visible_windows: bool) -> bool {
    true
}

fn restore_main_window(app: &tauri::AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}

fn should_preserve_auxiliary_window_on_close(label: &str) -> bool {
    label == "ask"
}

fn attach_ask_window_close_handler(handle: &tauri::AppHandle, ask_window: &tauri::WebviewWindow) {
    let handle = handle.clone();
    ask_window.on_window_event(move |event| {
        if let tauri::WindowEvent::CloseRequested { api, .. } = event {
            if should_preserve_auxiliary_window_on_close("ask") {
                api.prevent_close();
                ask_panel::close(&handle);
            }
        }
    });
}

type WindowBuilder<'a> = tauri::WebviewWindowBuilder<'a, tauri::Wry, tauri::AppHandle>;

/// Keeps the browser profile of a portable copy's window in `userdata`. Every window needs this,
/// or WebView2 puts its profile in the system's app data folder.
fn with_portable_profile(builder: WindowBuilder<'_>) -> WindowBuilder<'_> {
    match data_location::portable_webview_dir() {
        Some(profile) => builder.data_directory(profile),
        None => builder,
    }
}

/// Creates the windows of `tauri.conf.json` for a portable copy, at the moment Tauri creates
/// them for the others.
fn create_portable_windows(handle: &tauri::AppHandle) -> tauri::Result<()> {
    if data_location::is_portable() {
        for config in &handle.config().app.windows {
            with_portable_profile(tauri::WebviewWindowBuilder::from_config(handle, config)?)
                .build()?;
        }
    }
    Ok(())
}

fn build_ask_window(handle: &tauri::AppHandle) -> tauri::Result<tauri::WebviewWindow> {
    if let Some(config) = handle
        .config()
        .app
        .windows
        .iter()
        .find(|config| config.label == "ask")
    {
        return with_portable_profile(tauri::WebviewWindowBuilder::from_config(handle, config)?)
            .build();
    }

    with_portable_profile(tauri::WebviewWindowBuilder::new(
        handle,
        "ask",
        tauri::WebviewUrl::App("index.html#ask".into()),
    ))
    .title(format!("{APP_NAME} Ask"))
    .inner_size(452.0, 192.0)
    .resizable(false)
    .decorations(false)
    .transparent(true)
    .shadow(false)
    .always_on_top(true)
    .skip_taskbar(true)
    // Plan `ask-panel-above-pill`: a non-activating panel like the capsule. It never becomes
    // the key window, so the frontmost app keeps focus, and the first click reaches its buttons.
    .focused(false)
    .focusable(false)
    .accept_first_mouse(true)
    .visible_on_all_workspaces(true)
    .visible(false)
    .build()
}

pub fn ensure_ask_window(handle: &tauri::AppHandle) -> tauri::Result<tauri::WebviewWindow> {
    if let Some(window) = handle.get_webview_window("ask") {
        return Ok(window);
    }

    match build_ask_window(handle) {
        Ok(window) => {
            attach_ask_window_close_handler(handle, &window);
            overlay_window::make_overlay(&window);
            Ok(window)
        }
        Err(error) => {
            if let Some(window) = handle.get_webview_window("ask") {
                Ok(window)
            } else {
                Err(error)
            }
        }
    }
}

/// Shows the Ask panel above the pill without taking focus (plan `ask-panel-above-pill`).
/// The pill's window moves and resizes in one step (logical points). Called from the capsule
/// page: two separate calls from the page arrive one after the other, and macOS can draw the
/// window at its new size in the old place in between, so a centred pill would jump sideways.
/// Both run in the same turn of the main thread here, before macOS draws again.
#[tauri::command]
fn set_capsule_frame(window: tauri::WebviewWindow, x: f64, y: f64, width: f64, height: f64) {
    overlay_window::set_frame(&window, x, y, width, height);
}

pub fn show_ask_popup_window(handle: &tauri::AppHandle) -> tauri::Result<tauri::WebviewWindow> {
    ask_panel::show(handle)
}

#[tauri::command]
async fn show_ask_window(
    app: tauri::AppHandle,
    state: tauri::State<'_, commands::ask::AskDictationState>,
    config_state: tauri::State<'_, storage::ConfigManager>,
    client: tauri::State<'_, reqwest::Client>,
) -> Result<(), String> {
    commands::ask::start_ask_flow(app, state, config_state, client).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(all(feature = "relay-dev", debug_assertions))]
    #[test]
    fn isolated_desktop_restores_saved_holds_but_a_relay_host_stays_passive() {
        let mut keys = storage::AppConfig::new_install_default().hotkeys;
        let preview = concat!(env!("MUNIA_BUNDLE_ID"), ".ui-preview.field-test");
        assert!(!restore_shortcuts(preview, &keys));
        keys.hold_shortcuts[1].binding =
            Some(storage::ShortcutBinding::from_hotkey("LeftShift").unwrap());
        let saved = serde_json::to_vec(&keys).unwrap();
        let reloaded = serde_json::from_slice(&saved).unwrap();
        assert!(restore_shortcuts(preview, &reloaded));
        assert!(!restore_shortcuts(env!("MUNIA_BUNDLE_ID"), &reloaded));
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn disabled_shortcut_listener_retries_unless_capture_takes_over() {
        let supervisor = hotkey::HotkeySupervisor::default();
        let generation = supervisor.begin_registration_attempt();
        supervisor.record_registration_success(generation);
        check_shortcut_listener(&supervisor, || false);
        assert_eq!(supervisor.begin_retry_registration_attempt(), None);
        check_shortcut_listener(&supervisor, || true);
        assert_eq!(
            supervisor.begin_retry_registration_attempt(),
            Some(generation)
        );

        supervisor.record_registration_success(generation);
        check_shortcut_listener(&supervisor, || {
            supervisor.disable();
            true
        });
        check_shortcut_listener(&supervisor, || panic!("capture must stay paused"));
        assert_eq!(supervisor.begin_retry_registration_attempt(), None);
    }

    /// `package.json` is the one place the version is set (the UI and tauri.conf.json read it);
    /// Cargo needs its own copy, which must match.
    #[test]
    fn cargo_version_matches_package_json() {
        let package: serde_json::Value =
            serde_json::from_str(include_str!("../../package.json")).unwrap();
        assert_eq!(package["version"].as_str(), Some(env!("CARGO_PKG_VERSION")));
    }

    fn text_mentions(text: &str, keywords: &[&str]) -> bool {
        let normalized = text.to_ascii_lowercase();
        keywords.iter().any(|keyword| normalized.contains(keyword))
    }

    /// The pill's page can call its commands while `setup` is still running, so building the app
    /// alone must be enough for the state they read with the panicking `state()`.
    #[test]
    fn pill_page_state_exists_before_setup() {
        let app = manage_overlay_page_state(tauri::test::mock_builder())
            .build(tauri::test::mock_context(tauri::test::noop_assets()))
            .unwrap();
        assert!(app.try_state::<capsule_state::CapsuleState>().is_some());
        #[cfg(any(target_os = "windows", target_os = "macos"))]
        assert!(app
            .try_state::<overlay_window::CapsuleErrorVisibility>()
            .is_some());
    }

    #[test]
    fn dock_reopen_restores_main_window_when_no_windows_are_visible() {
        assert!(should_restore_main_window_on_reopen(false));
    }

    #[test]
    fn dock_reopen_restores_main_window_even_when_capsule_is_visible() {
        assert!(should_restore_main_window_on_reopen(true));
    }

    #[test]
    fn cli_action_parser_supports_first_and_later_instance_arguments() {
        let toggle = vec!["/usr/bin/fixture".to_string(), "toggle".to_string()];
        let ask = vec!["Fixture.exe".to_string(), "ask".to_string()];

        assert_eq!(parse_cli_action(&toggle), Some(CliAction::Toggle));
        assert_eq!(parse_cli_action(&ask), Some(CliAction::Ask));
    }

    #[test]
    fn cli_action_parser_does_not_hijack_urls_or_ambiguous_commands() {
        let url_arg = vec![
            "fixture".to_string(),
            "fixture://auth/callback?mode=toggle".to_string(),
        ];
        let ambiguous = vec![
            "fixture".to_string(),
            "toggle".to_string(),
            "ask".to_string(),
        ];

        assert_eq!(parse_cli_action(&url_arg), None);
        assert_eq!(parse_cli_action(&ambiguous), None);
    }

    #[test]
    fn cli_toggle_and_ask_are_gated_until_onboarding_is_finished() {
        // Plan `onboarding-shortcut-gate`: `munia toggle` is a dictation, `munia ask` is Ask.
        use shortcut_gate::{ShortcutGate, ShortcutGateRequest};
        let toggle = cli_action_role(CliAction::Toggle);
        let ask = cli_action_role(CliAction::Ask);
        assert_eq!(toggle, hotkey::HotkeyRole::Dictation);
        assert_eq!(ask, hotkey::HotkeyRole::Ask);

        let first_run = ShortcutGate::at_startup(false);
        assert!(!first_run.allows(toggle));
        assert!(!first_run.allows(ask));

        let ask_step =
            ShortcutGate::from_request(ShortcutGateRequest::Roles(vec!["ask".into()])).unwrap();
        assert!(!ask_step.allows(toggle));
        assert!(ask_step.allows(ask));

        let finished = ShortcutGate::at_startup(true);
        assert!(finished.allows(toggle));
        assert!(finished.allows(ask));
    }

    #[test]
    fn ask_window_close_keeps_popup_available_for_future_results() {
        assert!(should_preserve_auxiliary_window_on_close("ask"));
        assert!(!should_preserve_auxiliary_window_on_close("main"));
    }

    #[test]
    fn ask_window_fallback_uses_ask_route() {
        let url = tauri::WebviewUrl::App("index.html#ask".into());
        match url {
            tauri::WebviewUrl::App(path) => assert_eq!(path.to_string_lossy(), "index.html#ask"),
            _ => panic!("expected app url"),
        }
    }

    #[test]
    fn desktop_startup_creates_the_capsule_and_defers_ask_on_macos() {
        let context = desktop_context();
        let windows = &context.config().app.windows;
        let creates = |label| windows.iter().find(|w| w.label == label).unwrap().create;
        assert!(creates("capsule"));
        assert!(creates("main"));
        assert_eq!(
            creates("ask"),
            !cfg!(all(target_os = "macos", not(feature = "devtools")))
        );
    }

    #[test]
    fn ask_window_config_uses_floating_note_chrome() {
        let manifest_dir = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let tauri_config: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(manifest_dir.join("tauri.conf.json")).unwrap(),
        )
        .unwrap();
        let ask = tauri_config["app"]["windows"]
            .as_array()
            .unwrap()
            .iter()
            .find(|window| window["label"].as_str() == Some("ask"))
            .unwrap();

        assert_eq!(ask["decorations"].as_bool(), Some(false));
        assert_eq!(ask["transparent"].as_bool(), Some(true));
        assert_eq!(ask["shadow"].as_bool(), Some(false));
        assert_eq!(ask["resizable"].as_bool(), Some(false));
        // Plan `ask-panel-above-pill`: 420 pt panel plus 16 pt shadow room on each side, and a
        // non-activating panel like the capsule.
        assert_eq!(ask["width"].as_i64(), Some(452));
        assert_eq!(ask["focus"].as_bool(), Some(false));
        assert_eq!(ask["focusable"].as_bool(), Some(false));
        assert_eq!(ask["acceptFirstMouse"].as_bool(), Some(true));
        assert!(
            ask.get("minHeight").is_none(),
            "the window fits the panel's height"
        );
    }

    #[test]
    fn overlay_windows_are_the_non_focusable_pill_and_ask_windows() {
        // Plan `pill-over-full-screen`: these windows get the full-screen collection behavior
        // and level, and must stay non-activating.
        let manifest_dir = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let tauri_config: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(manifest_dir.join("tauri.conf.json")).unwrap(),
        )
        .unwrap();
        let windows = tauri_config["app"]["windows"].as_array().unwrap();
        for label in OVERLAY_WINDOW_LABELS {
            let window = windows
                .iter()
                .find(|window| window["label"].as_str() == Some(label))
                .unwrap_or_else(|| panic!("{label} is configured"));
            assert_eq!(window["focusable"].as_bool(), Some(false), "{label}");
            assert_eq!(window["focus"].as_bool(), Some(false), "{label}");
            assert_eq!(window["alwaysOnTop"].as_bool(), Some(true), "{label}");
            assert_eq!(
                window["visibleOnAllWorkspaces"].as_bool(),
                Some(true),
                "{label}"
            );
            // These windows show and place themselves from their own page
            // (`useCapsuleResize`). WebKit suspends a page that has been hidden for about
            // eight minutes; then the next run did its work without a pill.
            assert_eq!(
                window["backgroundThrottling"].as_str(),
                Some("disabled"),
                "{label}"
            );
        }
    }

    #[test]
    fn main_window_config_is_glass_without_title_bar() {
        let manifest_dir = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let tauri_config: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(manifest_dir.join("tauri.conf.json")).unwrap(),
        )
        .unwrap();
        let main = tauri_config["app"]["windows"]
            .as_array()
            .unwrap()
            .iter()
            .find(|window| window["label"].as_str() == Some("main"))
            .unwrap();

        // Plan `glass-main-window`: native window buttons over the sidebar, no title bar strip.
        assert_eq!(main["decorations"].as_bool(), Some(true));
        assert_eq!(main["titleBarStyle"].as_str(), Some("Overlay"));
        assert_eq!(main["hiddenTitle"].as_bool(), Some(true));
        // The desktop shows through, blurred by an NSVisualEffectView.
        assert_eq!(main["transparent"].as_bool(), Some(true));
        assert_eq!(
            main["windowEffects"]["state"].as_str(),
            Some("followsWindowActiveState")
        );
        assert!(!main["windowEffects"]["effects"]
            .as_array()
            .unwrap()
            .is_empty());
        assert_eq!(tauri_config["app"]["macOSPrivateApi"].as_bool(), Some(true));
    }

    #[test]
    fn linux_launch_env_detects_nvidia_wayland_only_for_matching_tuple() {
        let base = LinuxLaunchEnv {
            session_type: "wayland".to_string(),
            wayland_display: Some("wayland-0".to_string()),
            display: Some(":0".to_string()),
            gdk_backend: None,
            webkit_disable_dmabuf: None,
            webkit_disable_compositing: None,
            webkit_force_sandbox: None,
            libgl_always_software: None,
            glx_vendor: None,
            xdg_runtime_dir_present: true,
            systemd_seats_present: false,
            systemd_users_present: false,
            nvidia_driver_present: false,
            amd_driver_present: true,
            intel_driver_present: false,
        };

        assert!(!base.is_nvidia_wayland());

        let mut nvidia = base.clone();
        nvidia.glx_vendor = Some("nvidia".to_string());
        assert!(nvidia.is_nvidia_wayland());

        let mut x11_nvidia = nvidia;
        x11_nvidia.session_type = "x11".to_string();
        assert!(!x11_nvidia.is_nvidia_wayland());
    }

    #[test]
    fn linux_launch_env_builds_only_requested_safe_workarounds() {
        let base = LinuxLaunchEnv {
            session_type: "wayland".to_string(),
            wayland_display: Some("wayland-0".to_string()),
            display: Some(":0".to_string()),
            gdk_backend: None,
            webkit_disable_dmabuf: None,
            webkit_disable_compositing: None,
            webkit_force_sandbox: None,
            libgl_always_software: None,
            glx_vendor: None,
            xdg_runtime_dir_present: true,
            systemd_seats_present: false,
            systemd_users_present: false,
            nvidia_driver_present: false,
            amd_driver_present: true,
            intel_driver_present: false,
        };

        assert_eq!(
            linux_workaround_plan(&base, false, false, false, false),
            LinuxWorkaroundPlan::default()
        );
        assert_eq!(
            linux_workaround_plan(&base, true, true, true, true),
            LinuxWorkaroundPlan {
                disable_dmabuf: true,
                disable_compositing: true,
                force_software_gl: true,
                force_gdk_x11: true,
            }
        );

        let mut without_x11 = base;
        without_x11.display = None;
        assert!(!linux_workaround_plan(&without_x11, false, false, true, false).force_gdk_x11);
    }

    #[test]
    fn auto_start_sync_uses_actual_state_when_enable_fails() {
        let outcome = reconcile_auto_start_preference(true, Ok(false), false, |_| {
            Err("Login item failed".to_string())
        });

        assert!(!outcome.config_auto_start);
        assert_eq!(
            outcome.error.as_deref(),
            Some("Failed to enable launch at startup: Login item failed")
        );
    }

    #[test]
    fn auto_start_sync_keeps_preference_when_apply_succeeds() {
        let outcome = reconcile_auto_start_preference(true, Ok(false), false, |_| Ok(()));

        assert!(outcome.config_auto_start);
        assert_eq!(outcome.error, None);
    }

    #[test]
    fn auto_start_sync_is_noop_when_enabled_and_path_matches() {
        let plist = r#"<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
  <dict>
    <key>Label</key>
    <string>Munia</string>
    <key>ProgramArguments</key>
    <array><string>/Applications/Munia.app/Contents/MacOS/munia</string></array>
    <key>RunAtLoad</key>
    <true/>
  </dict>
</plist>"#;
        let current_exe = std::path::Path::new("/Applications/Munia.app/Contents/MacOS/munia");
        let needs_refresh = launch_agent_needs_refresh(plist, current_exe);
        assert!(!needs_refresh);

        let mut called = false;
        let outcome = reconcile_auto_start_preference(true, Ok(true), needs_refresh, |_| {
            called = true;
            Ok(())
        });

        assert!(!called);
        assert!(outcome.config_auto_start);
        assert_eq!(outcome.error, None);
    }

    #[test]
    fn auto_start_sync_refreshes_when_enabled_and_path_is_stale() {
        let current_exe = std::path::Path::new("/Applications/Munia.app/Contents/MacOS/munia");
        for stale_exe in [
            "/Applications/Munia.app/Contents/MacOS/previous-binary",
            "/Users/example/Downloads/Munia.app/Contents/MacOS/munia",
        ] {
            let plist = format!(
                r#"<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
  <dict>
    <key>Label</key>
    <string>Munia</string>
    <key>ProgramArguments</key>
    <array><string>{stale_exe}</string></array>
    <key>RunAtLoad</key>
    <true/>
  </dict>
</plist>"#
            );
            let needs_refresh = launch_agent_needs_refresh(&plist, current_exe);
            assert!(needs_refresh);

            let mut applied = None;
            let outcome =
                reconcile_auto_start_preference(true, Ok(true), needs_refresh, |enabled| {
                    applied = Some(enabled);
                    Ok(())
                });

            assert_eq!(applied, Some(true));
            assert!(outcome.config_auto_start);
            assert_eq!(outcome.error, None);
        }
    }

    #[test]
    fn launch_agent_needs_refresh_handles_multiline_escaped_and_malformed_plists() {
        let multiline_escaped = r#"<plist version="1.0">
  <dict>
    <key>Label</key>
    <string>Munia</string>
    <key>ProgramArguments</key>
    <array>
      <string>/Applications/R&amp;D/Munia.app/Contents/MacOS/munia</string>
      <string>--background</string>
    </array>
  </dict>
</plist>"#;
        assert!(!launch_agent_needs_refresh(
            multiline_escaped,
            std::path::Path::new("/Applications/R&D/Munia.app/Contents/MacOS/munia"),
        ));

        let missing_program_args =
            r#"<plist version="1.0"><dict><key>Label</key><string>Munia</string></dict></plist>"#;
        assert!(launch_agent_needs_refresh(
            missing_program_args,
            std::path::Path::new("/Applications/Munia.app/Contents/MacOS/munia"),
        ));

        let empty_program_args = r#"<plist version="1.0"><dict><key>ProgramArguments</key><array><string>   </string></array></dict></plist>"#;
        assert!(launch_agent_needs_refresh(
            empty_program_args,
            std::path::Path::new("/Applications/Munia.app/Contents/MacOS/munia"),
        ));
    }

    #[test]
    fn auto_start_sync_does_not_refresh_when_disabled() {
        let mut called = false;
        let outcome = reconcile_auto_start_preference(false, Ok(false), true, |_| {
            called = true;
            Ok(())
        });

        assert!(!called);
        assert!(!outcome.config_auto_start);
        assert_eq!(outcome.error, None);
    }

    #[test]
    fn macos_bundle_merges_info_plist_with_local_speech_permissions() {
        let manifest_dir = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let tauri_config: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(manifest_dir.join("tauri.conf.json")).unwrap(),
        )
        .unwrap();

        assert_eq!(
            tauri_config
                .pointer("/bundle/macOS/infoPlist")
                .and_then(serde_json::Value::as_str),
            Some("./Info.plist")
        );

        let info_plist = plist::Value::from_file(manifest_dir.join("Info.plist")).unwrap();
        let info_plist = info_plist.as_dictionary().unwrap();
        let microphone_usage = info_plist
            .get("NSMicrophoneUsageDescription")
            .and_then(plist::Value::as_string)
            .unwrap_or_default();

        assert!(text_mentions(
            microphone_usage,
            &["microphone", "voice", "speech"]
        ));
        // Speech recognition happens on a whisper server, so no speech-recognition permission.
        assert!(info_plist
            .get("NSSpeechRecognitionUsageDescription")
            .is_none());
    }

    #[cfg(feature = "relay-dev")]
    #[test]
    fn relay_dev_windows_isolation_uses_dev_app_name_log_path_and_bundle_id() {
        let manifest_dir = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let relay_dev_config: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(manifest_dir.join("tauri.relay-dev.conf.json")).unwrap(),
        )
        .unwrap();
        let prod_config: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(manifest_dir.join("tauri.conf.json")).unwrap(),
        )
        .unwrap();
        let windows_config: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(manifest_dir.join("tauri.windows.conf.json")).unwrap(),
        )
        .unwrap();

        assert_eq!(APP_NAME, "Munia Dev Relay");
        let local_app_data = std::path::Path::new("/mock/AppData/Local");
        assert_eq!(
            windows_log_file_path(local_app_data),
            local_app_data
                .join("Munia Dev")
                .join("Logs")
                .join("munia.log")
        );
        assert_ne!(
            windows_log_file_path(local_app_data),
            local_app_data.join("Munia").join("Logs").join("munia.log")
        );

        assert_eq!(
            macos_log_file_path(std::path::Path::new("/mock")),
            std::path::Path::new("/mock/Library/Logs/Munia Dev Relay/munia.log")
        );
        let relay_id = relay_dev_config["identifier"].as_str();
        assert_eq!(relay_id, Some(relay_host::BUNDLE_ID));
        assert_ne!(relay_id, prod_config["identifier"].as_str());
        assert_ne!(relay_id, windows_config["identifier"].as_str());
    }

    #[cfg(not(feature = "relay-dev"))]
    #[test]
    fn desktop_identity_and_log_paths_match_the_selected_app() {
        let (name, id) = if cfg!(feature = "cloud-staging") {
            ("Munia Staging", "dev.koelony.munia.staging")
        } else if cfg!(feature = "dev-build") {
            ("Munia Dev", "dev.koelony.munia.dev")
        } else {
            ("Munia", "dev.koelony.munia")
        };
        assert_eq!(APP_NAME, name);
        assert_eq!(env!("MUNIA_BUNDLE_ID"), id);
        let home = std::path::Path::new("/mock");
        assert_eq!(
            macos_log_file_path(home),
            home.join("Library/Logs").join(name).join("munia.log")
        );
        assert_eq!(
            windows_log_file_path(home),
            home.join(name).join("Logs/munia.log")
        );
    }

    #[cfg(feature = "cloud-production")]
    #[test]
    fn production_keeps_the_normal_log_without_field_diagnostics() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("munia.log");
        tracing::subscriber::with_default(logging_subscriber(Some(&path)), || {
            tracing::info!(target: "munia_lib::pipeline", "Pipeline ready");
            tracing::info!(target: "koel_relay", path = "relay", "KoelRelay session path");
            tracing::info!(target: "munia_lib::relay_host", "Relay host started");
            tracing::warn!(target: "iroh::endpoint", "private-peer-address");
        });
        let output = std::fs::read_to_string(path).unwrap();
        assert!(output.contains("Pipeline ready"));
        assert!(!output.contains("KoelRelay session path"));
        assert!(!output.contains("Relay host started"));
        assert!(!output.contains("private-peer-address"));
    }

    #[test]
    fn relay_dev_file_logging_keeps_standard_bundles_on_their_existing_path() {
        let normal = std::path::PathBuf::from("logs/munia.log");
        for identifier in ["dev.koelony.munia.relay-dev", "dev.koelony.munia"] {
            assert_eq!(
                bundle_log_file_path(identifier, || Some(normal.clone())),
                Some(normal.clone())
            );
        }
    }

    #[test]
    fn relay_dev_file_logging_gates_and_isolates_preview_bundles() {
        let default = std::path::PathBuf::from("logs/munia.log");
        for identifier in [
            "dev.koelony.munia.relay-dev.ui-preview",
            "dev.koelony.munia.relay-dev.ui-preview.field-test",
        ] {
            let expected = if !cfg!(all(feature = "relay-dev", debug_assertions)) {
                Some(default.clone())
            } else if cfg!(feature = "relay-dev-logs") {
                Some(
                    std::path::Path::new("logs")
                        .join(identifier)
                        .join("munia.log"),
                )
            } else {
                None
            };
            assert_eq!(
                bundle_log_file_path(identifier, || Some(default.clone())),
                expected
            );
        }
    }

    #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
    #[test]
    fn field_logging_captures_timing_paths_and_host_transitions() {
        let directory = tempfile::tempdir().unwrap();
        let default = directory.path().join("munia.log");
        let identifier = if cfg!(feature = "cloud-staging") {
            relay_host::BUNDLE_ID
        } else {
            "dev.koelony.munia.relay-dev.ui-preview.field-test"
        };
        let path = bundle_log_file_path(identifier, || Some(default.clone())).unwrap();
        #[cfg(feature = "relay-dev")]
        assert_eq!(
            bundle_log_file_path("dev.koelony.munia.relay-dev.ui-preview.bad/../path", || {
                Some(default.clone())
            }),
            None
        );
        tracing::subscriber::with_default(logging_subscriber(Some(&path)), || {
            tracing::info!(target: "munia_lib::relay_host", listener = "cloud", cause = "user_toggle", "Relay host started");
            tracing::info!(target: "munia_lib::relay_host::account", provider_ms = 7, "Relay speech");
            tracing::info!(target: "koel_relay", from = "relay", to = "direct", elapsed_ms = 16, "KoelRelay session path changed");
            tracing::info!(target: "munia_lib::relay_host", listener = "cloud", cause = "user_toggle", "Relay host stopped");
            let activity = stt::silence::VoiceActivity {
                duration_ms: 580,
                peak_db: -12.0,
                noise_floor_db: -52.0,
                voiced_ms: 220,
            };
            stt::silence::log_decision(
                "private-preset-name",
                &activity,
                Some(stt::silence::NoSpeechGuard::VoiceCheck),
            );
            assert!(stt::silence::accept_transcript(
                "private-preset-name",
                &activity,
                Some("我哋嘅生活。".into())
            )
            .is_none());
            tracing::info!(target: capsule_diagnostics::LOG_TARGET, ack = 7, "Capsule snapshot acknowledged");
            tracing::info!(target: "munia_lib::pipeline::hold", release_ms = 43, "Hold finished");
            tracing::info!(target: "munia_lib::pipeline", "Unrelated event");
        });
        let output = std::fs::read_to_string(path).unwrap();
        for expected in [
            "Capsule snapshot acknowledged",
            "ack=7",
            "release_ms=43",
            "Relay host started",
            "Relay host stopped",
            "provider_ms=7",
            "KoelRelay session path changed",
            "580 ms, peak -12 dBFS, noise floor -52 dBFS, voiced 220 ms",
            "no speech (voice check)",
            "no speech (hallucination guard)",
        ] {
            assert!(output.contains(expected), "missing {expected}");
        }
        assert!(!output.contains("Unrelated event"));
        assert!(!output.contains("我哋嘅生活"));
        assert!(!output.contains("private-preset-name"));
        assert_eq!(default.exists(), cfg!(feature = "cloud-staging"));
    }
}

/// Persisted window position and size.
#[derive(serde::Serialize, serde::Deserialize, Clone)]
struct WindowState {
    x: i32,
    y: i32,
    width: u32,
    height: u32,
}

#[tauri::command]
async fn start_recording(
    app: tauri::AppHandle,
    state: tauri::State<'_, pipeline::PipelineHandle>,
) -> Result<(), String> {
    // Plan `onboarding-shortcut-gate`: nothing starts a dictation during onboarding.
    if !shortcut_gate::allows(&app, hotkey::HotkeyRole::Dictation) {
        return Err("Finish setup first".to_string());
    }
    state.start().await.map_err(|e| e.to_string())
}

#[tauri::command]
async fn stop_recording(state: tauri::State<'_, pipeline::PipelineHandle>) -> Result<(), String> {
    state.stop().await.map_err(|e| e.to_string())
}

#[tauri::command]
fn abort_recording(state: tauri::State<'_, pipeline::PipelineHandle>) -> Result<(), String> {
    state.abort();
    Ok(())
}

/// Plan `copy-when-no-field`: the Copy pill's Copy button. Puts the held result on the clipboard.
#[tauri::command]
async fn copy_offer_to_clipboard(
    state: tauri::State<'_, pipeline::PipelineHandle>,
) -> Result<(), String> {
    state.copy_offer_to_clipboard().await
}

/// Plan `copy-when-no-field`: the Copy pill closed (its countdown ran out, or after "Copied").
#[tauri::command]
async fn resolve_translation_preview(
    state: tauri::State<'_, pipeline::PipelineHandle>,
    id: u64,
    apply: bool,
) -> Result<(), copy_pill::ApplyProblem> {
    state.resolve_translation_preview(id, apply).await
}

#[tauri::command]
async fn confirm_tutorial_selection_replacement(
    state: tauri::State<'_, pipeline::PipelineHandle>,
    id: u64,
    applied: bool,
) -> Result<(), String> {
    state
        .confirm_tutorial_selection_replacement(id, applied)
        .await;
    Ok(())
}

#[tauri::command]
fn dismiss_copy_offer(state: tauri::State<'_, pipeline::PipelineHandle>) {
    state.dismiss_copy_offer();
}

#[cfg(any(target_os = "linux", test))]
#[derive(Debug, Clone, PartialEq, Eq)]
struct LinuxLaunchEnv {
    session_type: String,
    wayland_display: Option<String>,
    display: Option<String>,
    gdk_backend: Option<String>,
    webkit_disable_dmabuf: Option<String>,
    webkit_disable_compositing: Option<String>,
    webkit_force_sandbox: Option<String>,
    libgl_always_software: Option<String>,
    glx_vendor: Option<String>,
    xdg_runtime_dir_present: bool,
    systemd_seats_present: bool,
    systemd_users_present: bool,
    nvidia_driver_present: bool,
    amd_driver_present: bool,
    intel_driver_present: bool,
}

#[cfg(any(target_os = "linux", test))]
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
struct LinuxWorkaroundPlan {
    disable_dmabuf: bool,
    disable_compositing: bool,
    force_software_gl: bool,
    force_gdk_x11: bool,
}

#[cfg(any(target_os = "linux", test))]
fn linux_workaround_plan(
    env: &LinuxLaunchEnv,
    disable_dmabuf: bool,
    disable_compositing: bool,
    force_gdk_x11: bool,
    force_software_gl: bool,
) -> LinuxWorkaroundPlan {
    LinuxWorkaroundPlan {
        disable_dmabuf: env.is_nvidia_wayland() || disable_dmabuf,
        disable_compositing,
        force_software_gl,
        force_gdk_x11: force_gdk_x11 && env.display.is_some(),
    }
}

#[cfg(any(target_os = "linux", test))]
impl LinuxLaunchEnv {
    #[cfg(target_os = "linux")]
    fn current() -> Self {
        Self {
            session_type: crate::platform::current_session_type(),
            wayland_display: std::env::var("WAYLAND_DISPLAY").ok(),
            display: std::env::var("DISPLAY").ok(),
            gdk_backend: std::env::var("GDK_BACKEND").ok(),
            webkit_disable_dmabuf: std::env::var("WEBKIT_DISABLE_DMABUF_RENDERER").ok(),
            webkit_disable_compositing: std::env::var("WEBKIT_DISABLE_COMPOSITING_MODE").ok(),
            webkit_force_sandbox: std::env::var("WEBKIT_FORCE_SANDBOX").ok(),
            libgl_always_software: std::env::var("LIBGL_ALWAYS_SOFTWARE").ok(),
            glx_vendor: std::env::var("__GLX_VENDOR_LIBRARY_NAME").ok(),
            xdg_runtime_dir_present: std::env::var("XDG_RUNTIME_DIR")
                .is_ok_and(|value| !value.trim().is_empty()),
            systemd_seats_present: std::path::Path::new("/run/systemd/seats").exists(),
            systemd_users_present: std::path::Path::new("/run/systemd/users").exists(),
            nvidia_driver_present: std::path::Path::new("/proc/driver/nvidia").exists()
                || linux_drm_vendor_present("0x10de"),
            amd_driver_present: linux_drm_vendor_present("0x1002"),
            intel_driver_present: linux_drm_vendor_present("0x8086"),
        }
    }

    fn is_nvidia_wayland(&self) -> bool {
        self.session_type == "wayland"
            && (self.nvidia_driver_present
                || self
                    .glx_vendor
                    .as_deref()
                    .is_some_and(|value| value.eq_ignore_ascii_case("nvidia")))
    }
}

#[cfg(target_os = "linux")]
fn linux_drm_vendor_present(expected_vendor: &str) -> bool {
    std::fs::read_dir("/sys/class/drm")
        .into_iter()
        .flatten()
        .flatten()
        .any(|entry| {
            std::fs::read_to_string(entry.path().join("device/vendor"))
                .is_ok_and(|vendor| vendor.trim().eq_ignore_ascii_case(expected_vendor))
        })
}

#[cfg(target_os = "linux")]
fn env_flag_enabled(name: &str) -> bool {
    std::env::var(name).is_ok_and(|value| matches!(value.as_str(), "1" | "true" | "TRUE" | "yes"))
}

/// Apply Linux WebKit/GTK environment workarounds before any WebView is created.
fn apply_linux_workarounds() {
    #[cfg(target_os = "linux")]
    {
        let env = LinuxLaunchEnv::current();
        let plan = linux_workaround_plan(
            &env,
            env_flag_enabled("MUNIA_DISABLE_WEBKIT_DMABUF"),
            env_flag_enabled("MUNIA_DISABLE_WEBKIT_COMPOSITING"),
            env_flag_enabled("MUNIA_FORCE_GDK_X11"),
            env_flag_enabled("MUNIA_FORCE_SOFTWARE_GL"),
        );

        if plan.disable_dmabuf {
            std::env::set_var("WEBKIT_DISABLE_DMABUF_RENDERER", "1");
        }
        if plan.disable_compositing {
            std::env::set_var("WEBKIT_DISABLE_COMPOSITING_MODE", "1");
        }
        if plan.force_software_gl {
            std::env::set_var("LIBGL_ALWAYS_SOFTWARE", "1");
        }
        if plan.force_gdk_x11 {
            std::env::set_var("GDK_BACKEND", "x11");
        }
    }
}

#[cfg(target_os = "linux")]
fn log_linux_launch_diagnostics(xinitthreads_status: linux_x11::XInitThreadsStatus) {
    let env = LinuxLaunchEnv::current();
    tracing::debug!(
        ?xinitthreads_status,
        session_type = %env.session_type,
        wayland_display_present = env.wayland_display.is_some(),
        display_present = env.display.is_some(),
        gdk_backend = ?env.gdk_backend,
        webkit_disable_dmabuf = ?env.webkit_disable_dmabuf,
        webkit_disable_compositing = ?env.webkit_disable_compositing,
        webkit_force_sandbox = ?env.webkit_force_sandbox,
        libgl_always_software = ?env.libgl_always_software,
        glx_vendor = ?env.glx_vendor,
        xdg_runtime_dir_present = env.xdg_runtime_dir_present,
        systemd_seats_present = env.systemd_seats_present,
        systemd_users_present = env.systemd_users_present,
        nvidia_driver_present = env.nvidia_driver_present,
        amd_driver_present = env.amd_driver_present,
        intel_driver_present = env.intel_driver_present,
        "Linux launch diagnostics"
    );
}

fn set_hotkey_registration_error_state(app: &tauri::AppHandle, message: Option<String>) {
    if let Some(state) = app.try_state::<HotkeyRegistrationError>() {
        *state.0.lock().unwrap_or_else(|e| e.into_inner()) = message;
    }
}

fn record_hotkey_registration_result(
    app: &tauri::AppHandle,
    supervisor: &hotkey::HotkeySupervisor,
    generation: u64,
    result: Result<(), String>,
) -> Result<(), String> {
    if !supervisor.is_current_generation(generation) {
        return Err(commands::misc::HOTKEY_REGISTRATION_SUPERSEDED_ERROR.to_string());
    }

    match result {
        Ok(()) => {
            supervisor.record_registration_success(generation);
            set_hotkey_registration_error_state(app, None);
            let _ = app.emit("hotkey:registration-recovered", ());
            Ok(())
        }
        Err(message) => {
            supervisor.record_registration_failure(generation, message.clone());
            set_hotkey_registration_error_state(app, Some(message.clone()));
            let _ = app.emit("hotkey:registration-failed", message.clone());
            Err(message)
        }
    }
}

/// Logs a failed retry: a warning the first time at each wait step (1 s, 2 s, 4 s, 8 s, 10 s),
/// debug after that, so a long outage (for example a stale Accessibility grant) does not flood
/// the log. Attempt 1 is the registration at start-up or after a settings change.
fn log_hotkey_retry_failure(supervisor: &hotkey::HotkeySupervisor, message: &str) {
    let failures = supervisor.snapshot().retry_attempts;
    let delay = hotkey::hotkey_retry_delay(failures);
    let secs = delay.as_secs();
    if !hotkey::hotkey_retry_failure_is_new_step(failures) {
        tracing::debug!("Hotkey supervisor: attempt {failures} failed: {message}");
    } else if delay == hotkey::HOTKEY_RETRY_MAX_DELAY {
        tracing::warn!(
            "Hotkey supervisor: attempt {failures} failed: {message}; trying again every {secs}s \
             until it works (later failures are logged at debug level)"
        );
    } else {
        tracing::warn!(
            "Hotkey supervisor: attempt {failures} failed: {message}; trying again in {secs}s"
        );
    }
}

// The tap tries to re-enable itself in the callback. If it is still disabled,
// retry through the usual generation guard, never during shortcut capture.
#[cfg(target_os = "macos")]
fn check_shortcut_listener(supervisor: &hotkey::HotkeySupervisor, disabled: impl FnOnce() -> bool) {
    let snapshot = supervisor.snapshot();
    if snapshot.state == hotkey::HotkeySupervisorState::Installed && disabled() {
        #[cfg(any(feature = "dev-build", feature = "cloud-staging"))]
        tracing::warn!(target: "munia_lib::pipeline::hold", "Reinstalling disabled macOS shortcut listener");
        supervisor.record_registration_failure(
            snapshot.generation,
            "macOS shortcut listener is no longer enabled".to_string(),
        );
    }
}

/// Retries a failed shortcut registration until it works (plan `typing-speed-and-nudge`: the
/// key listener cannot start while the Accessibility grant is missing or stale, and must start
/// as soon as it is fixed). The wait grows from 1 s to 10 s ([`hotkey::hotkey_retry_delay`]).
/// Ends when the app quits ([`hotkey::HotkeySupervisor::stop`]).
fn spawn_hotkey_supervisor(app_handle: tauri::AppHandle) {
    tauri::async_runtime::spawn(async move {
        loop {
            let delay = app_handle
                .state::<hotkey::HotkeySupervisor>()
                .next_retry_delay()
                .unwrap_or(hotkey::HOTKEY_SUPERVISOR_IDLE_POLL);
            tokio::time::sleep(delay).await;

            let supervisor = app_handle.state::<hotkey::HotkeySupervisor>();
            if supervisor.is_stopped() {
                tracing::debug!("Hotkey supervisor stopped");
                break;
            }
            #[cfg(target_os = "macos")]
            check_shortcut_listener(&supervisor, || {
                app_handle
                    .state::<hotkey::NativeHotkeyRuntime>()
                    .has_disabled_tap()
            });
            let Some(generation) = supervisor.begin_retry_registration_attempt() else {
                continue;
            };
            let failures_before = supervisor.snapshot().retry_attempts;

            let config = match app_handle.state::<storage::ConfigManager>().load().await {
                Ok(config) => config,
                Err(error) => {
                    if !supervisor.is_current_generation(generation) {
                        continue;
                    }
                    let message = format!("Failed to load hotkey config for retry: {error}");
                    supervisor.record_registration_failure(generation, message.clone());
                    set_hotkey_registration_error_state(&app_handle, Some(message.clone()));
                    log_hotkey_retry_failure(&supervisor, &message);
                    let _ = app_handle.emit("hotkey:registration-failed", message);
                    continue;
                }
            };

            if !supervisor.is_current_generation(generation) {
                continue;
            }

            let result = commands::misc::register_configured_shortcuts_for_generation(
                &app_handle,
                &config,
                &supervisor,
                generation,
            );
            match record_hotkey_registration_result(&app_handle, &supervisor, generation, result) {
                Ok(()) => tracing::info!(
                    "Hotkey supervisor recovered: shortcuts and key listener are running again \
                     after {failures_before} failed attempt(s)"
                ),
                Err(message) if message != commands::misc::HOTKEY_REGISTRATION_SUPERSEDED_ERROR => {
                    log_hotkey_retry_failure(&supervisor, &message)
                }
                // A settings change or a shortcut recording took over; it reports for itself.
                Err(_) => {}
            }
        }
    });
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum CliAction {
    Toggle,
    Ask,
}

fn parse_cli_action(args: &[String]) -> Option<CliAction> {
    let mut actions = args.iter().filter_map(|argument| match argument.as_str() {
        "toggle" => Some(CliAction::Toggle),
        "ask" => Some(CliAction::Ask),
        _ => None,
    });
    let action = actions.next()?;
    actions.next().is_none().then_some(action)
}

/// The shortcut role a command-line action stands for (plan `onboarding-shortcut-gate`):
/// `toggle` is a plain dictation, `ask` is Ask anything.
fn cli_action_role(action: CliAction) -> hotkey::HotkeyRole {
    match action {
        CliAction::Toggle => hotkey::HotkeyRole::Dictation,
        CliAction::Ask => hotkey::HotkeyRole::Ask,
    }
}

fn dispatch_cli_action(app: &tauri::AppHandle, action: CliAction) {
    if !shortcut_gate::allows(app, cli_action_role(action)) {
        return;
    }
    match action {
        CliAction::Toggle => {
            let app_handle = app.clone();
            tauri::async_runtime::spawn(async move {
                let Some(pipeline) = app_handle.try_state::<pipeline::PipelineHandle>() else {
                    tracing::warn!("Ignoring CLI toggle before the recording pipeline is ready");
                    return;
                };
                let result = if pipeline.current_state() == pipeline::PipelineState::Idle {
                    pipeline.start().await
                } else {
                    pipeline.stop().await
                };
                if let Err(error) = result {
                    tracing::error!("CLI toggle failed: {error}");
                }
            });
        }
        CliAction::Ask => {
            let app_handle = app.clone();
            tauri::async_runtime::spawn(async move {
                if app_handle
                    .try_state::<commands::ask::AskDictationState>()
                    .is_none()
                {
                    tracing::warn!("Ignoring CLI ask before Ask Anything is ready");
                    return;
                }
                let ask_state = app_handle.state::<commands::ask::AskDictationState>();
                let config_state = app_handle.state::<storage::ConfigManager>();
                let client = app_handle.state::<reqwest::Client>();
                if let Err(error) = commands::ask::start_ask_flow(
                    app_handle.clone(),
                    ask_state,
                    config_state,
                    client,
                )
                .await
                {
                    tracing::error!("CLI ask failed: {error}");
                }
            });
        }
    }
}

/// Matches the Tauri product name, including for direct Cargo tests.
pub(crate) const APP_NAME: &str = env!("MUNIA_APP_NAME");

#[cfg(any(target_os = "windows", test))]
fn windows_log_file_path(local_app_data: &std::path::Path) -> std::path::PathBuf {
    // Keep existing Windows Relay Dev collection scripts working.
    #[cfg(feature = "relay-dev")]
    let folder = env!("MUNIA_DEV_NAME");
    #[cfg(not(feature = "relay-dev"))]
    let folder = APP_NAME;
    local_app_data.join(folder).join("Logs").join("munia.log")
}

#[cfg(any(target_os = "macos", test))]
fn macos_log_file_path(home: &std::path::Path) -> std::path::PathBuf {
    home.join("Library/Logs").join(APP_NAME).join("munia.log")
}

/// Where the log file lives: `~/Library/Logs/Munia/munia.log` on macOS and
/// `%LOCALAPPDATA%\Munia\Logs\munia.log` on Windows. The log holds timings, sizes and
/// errors only, never dictated text. A portable copy keeps it in `userdata`.
fn log_file_path() -> Option<std::path::PathBuf> {
    if let Some(path) = data_location::portable_log_file() {
        return Some(path);
    }
    #[cfg(target_os = "macos")]
    {
        let home = std::env::var_os("HOME")?;
        Some(macos_log_file_path(std::path::Path::new(&home)))
    }
    #[cfg(target_os = "windows")]
    {
        let base = std::env::var_os("LOCALAPPDATA")
            .map(std::path::PathBuf::from)
            .unwrap_or_else(std::env::temp_dir);
        Some(windows_log_file_path(&base))
    }
    #[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
    {
        let folder = if cfg!(feature = "cloud-staging") {
            APP_NAME
        } else {
            "munia"
        };
        Some(std::env::temp_dir().join(folder).join("munia.log"))
    }
}

/// Keep one previous log: rename the current file to `munia.log.1` once it passes 5 MB.
#[cfg(not(any(feature = "dev-build", feature = "cloud-staging")))]
fn open_log_file(path: &std::path::Path) -> Option<std::fs::File> {
    const MAX_LOG_BYTES: u64 = 5 * 1024 * 1024;
    std::fs::create_dir_all(path.parent()?).ok()?;
    if std::fs::metadata(path)
        .map(|m| m.len() > MAX_LOG_BYTES)
        .unwrap_or(false)
    {
        let _ = std::fs::rename(path, path.with_extension("log.1"));
    }
    std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(path)
        .ok()
}

fn logging_subscriber(
    log_path: Option<&std::path::Path>,
) -> impl tracing::Subscriber + Send + Sync {
    use tracing_subscriber::layer::SubscriberExt;

    #[cfg(any(feature = "relay-dev", feature = "cloud-staging"))]
    let filter = EnvFilter::new(
        "off,munia_lib::relay_host=info,munia_lib::relay_client=info,munia_lib::stt::relay=info,munia_lib::stt::silence=info,koel_relay=info",
    );
    #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
    let filter = filter
        .add_directive("munia_lib::meeting=info".parse().unwrap())
        .add_directive("munia_lib::pipeline::hold=info".parse().unwrap())
        .add_directive("munia_lib::relay_account_http=info".parse().unwrap())
        .add_directive(
            format!("{}=info", capsule_diagnostics::LOG_TARGET)
                .parse()
                .unwrap(),
        );
    #[cfg(not(any(feature = "relay-dev", feature = "cloud-staging")))]
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| {
        EnvFilter::new("info,munia_lib=debug,hyper_util=warn,reqwest=warn,tao=warn,whisper_rs=warn")
    });
    // Transport internals can include socket addresses or peer IDs. Only the
    // restricted field-test filter above records route and account timings.
    #[cfg(feature = "cloud-production")]
    let filter = filter
        .add_directive("iroh=off".parse().unwrap())
        .add_directive("netwatch=off".parse().unwrap())
        .add_directive("noq=off".parse().unwrap())
        .add_directive("koel_relay=off".parse().unwrap())
        .add_directive("munia_lib::relay_host=warn".parse().unwrap())
        .add_directive("munia_lib::relay_client=warn".parse().unwrap());
    #[cfg(any(feature = "dev-build", feature = "cloud-staging"))]
    let log_writer = log_path.and_then(|path| dev_log::DevLog::open(path).ok());
    #[cfg(not(any(feature = "dev-build", feature = "cloud-staging")))]
    let log_writer = log_path.and_then(open_log_file);
    let file_layer = log_writer.map(|file| {
        tracing_subscriber::fmt::layer()
            .with_ansi(false)
            .with_writer(std::sync::Mutex::new(file))
    });

    tracing_subscriber::registry()
        .with(filter)
        .with(tracing_subscriber::fmt::layer())
        .with(file_layer)
}

/// Register console output and the log file selected for this bundle.
fn init_logging(log_path: Option<std::path::PathBuf>) {
    use tracing_subscriber::util::SubscriberInitExt;

    logging_subscriber(log_path.as_deref()).init();
}

fn desktop_context() -> tauri::Context<tauri::Wry> {
    let mut context = tauri::generate_context!();
    if cfg!(all(target_os = "macos", not(feature = "devtools"))) {
        // The Ask page reads the pending native answer after installing its listeners.
        if let Some(ask) = context
            .config_mut()
            .app
            .windows
            .iter_mut()
            .find(|w| w.label == "ask")
        {
            ask.create = false;
        }
    }
    if data_location::is_portable() {
        // `create_portable_windows` creates them: a config can't name a full profile path.
        for window in &mut context.config_mut().app.windows {
            window.create = false;
        }
    }
    context
}

#[cfg(all(feature = "relay-dev", debug_assertions))]
fn is_isolated_relay_preview(identifier: &str) -> bool {
    const PREVIEW: &str = concat!(env!("MUNIA_BUNDLE_ID"), ".ui-preview");
    identifier == PREVIEW
        || identifier
            .strip_prefix(PREVIEW)
            .and_then(|suffix| suffix.strip_prefix('.'))
            .is_some_and(|suffix| !suffix.is_empty())
}

// Dedicated relay hosts stay passive. A desktop field test with saved hold
// bindings needs the same listener and retry supervisor after every launch.
fn restore_shortcuts(_identifier: &str, _keys: &storage::HotkeyConfig) -> bool {
    #[cfg(all(feature = "relay-dev", debug_assertions))]
    if is_isolated_relay_preview(_identifier) {
        return _keys
            .hold_shortcuts
            .iter()
            .any(|slot| slot.binding.is_some());
    }
    !cfg!(feature = "relay-dev")
}

fn bundle_log_file_path(
    _identifier: &str,
    default_path: impl FnOnce() -> Option<std::path::PathBuf>,
) -> Option<std::path::PathBuf> {
    #[cfg(all(feature = "relay-dev", debug_assertions))]
    if is_isolated_relay_preview(_identifier) {
        #[cfg(feature = "relay-dev-logs")]
        {
            // The identifier is one directory component.
            if !_identifier
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'-'))
            {
                return None;
            }
            let path = default_path()?;
            return Some(path.parent()?.join(_identifier).join(path.file_name()?));
        }
        #[cfg(not(feature = "relay-dev-logs"))]
        return None;
    }
    default_path()
}

/// Registers the state the pill's page uses as soon as it loads. Tauri creates the windows in
/// `tauri.conf.json` before it runs `setup`, so a page can call a command while `setup` is still
/// working. `state()` panics for state that is not registered yet, and a panic inside a
/// WebView2 callback ends the app.
fn manage_overlay_page_state<R: tauri::Runtime>(builder: tauri::Builder<R>) -> tauri::Builder<R> {
    #[cfg(any(target_os = "windows", target_os = "macos"))]
    let builder = builder.manage(overlay_window::CapsuleErrorVisibility::default());
    builder.manage(capsule_state::CapsuleState::default())
}

pub fn run() {
    #[cfg(target_os = "linux")]
    let xinitthreads_status = linux_x11::init_xlib_threads();

    apply_linux_workarounds();

    // First, because the log file is in the same folder.
    #[cfg(target_os = "windows")]
    portable_setup::require_writable_user_data();

    let context = desktop_context();
    init_logging(bundle_log_file_path(
        &context.config().identifier,
        log_file_path,
    ));

    #[cfg(target_os = "linux")]
    log_linux_launch_diagnostics(xinitthreads_status);

    #[cfg(target_os = "linux")]
    match xinitthreads_status {
        linux_x11::XInitThreadsStatus::Enabled => {
            tracing::debug!("Initialized Xlib thread support with XInitThreads");
        }
        linux_x11::XInitThreadsStatus::Unavailable => {
            tracing::debug!("libX11 unavailable; skipping XInitThreads");
        }
        linux_x11::XInitThreadsStatus::Failed => {
            tracing::warn!("XInitThreads returned failure; Xlib thread support may be unavailable");
        }
    }

    capsule_diagnostics::start();
    let builder = manage_overlay_page_state(tauri::Builder::default());
    #[cfg(not(any(feature = "dev-build", feature = "cloud-staging")))]
    let builder = builder.plugin(tauri_plugin_updater::Builder::new().build());
    #[cfg(target_os = "macos")]
    let builder =
        builder.on_web_content_process_terminate(capsule_diagnostics::webcontent_terminated);
    let builder = builder
        .plugin(tauri_plugin_store::Builder::default().build())
        .plugin(tauri_plugin_clipboard_manager::init())
        // Register the login item under the current app name.
        .plugin(
            tauri_plugin_autostart::Builder::new()
                .app_name(login_item::name())
                .build(),
        )
        .plugin(tauri_plugin_process::init())
        .plugin(tauri_plugin_opener::init())
        // Plan `preset-sharing`: the save and open dialogs of preset Export and Import (used from Rust only).
        .plugin(tauri_plugin_dialog::init())
        .on_page_load(|_window, _payload| {
            #[cfg(feature = "relay-dev")]
            if _window.label() == "main"
                && _payload.event() == tauri::webview::PageLoadEvent::Finished
                && std::env::args_os().any(|arg| arg == "--open-relay")
            {
                let _ = _window.eval("window.location.hash = '#/relay'");
            }
        })
        .plugin(tauri_plugin_single_instance::init(|app, args, _cwd| {
            if let Some(action) = parse_cli_action(&args) {
                dispatch_cli_action(app, action);
                return;
            }
            restore_main_window(app);
        }));
    // After the single-instance check, before anything opens a store or a window.
    #[cfg(target_os = "windows")]
    let builder = builder.plugin(portable_setup::first_run_plugin());
    builder
        .setup(|app| {
            create_portable_windows(app.handle())?;
            #[cfg(feature = "cloud-integration")]
            if !relay_host::matches_bundle_id(&app.config().identifier) {
                return Err(anyhow::anyhow!("Cloud configuration does not match this app").into());
            }
            #[cfg(all(feature = "relay-dev", debug_assertions))]
            if is_isolated_relay_preview(&app.config().identifier)
                && !std::env::args_os().any(|arg| arg == "--reuse-relay-credentials")
            {
                credentials::isolate_preview_credentials();
            }
            // Open devtools only when the "devtools" feature is explicitly enabled
            #[cfg(feature = "devtools")]
            {
                if let Some(window) = app.get_webview_window("main") {
                    window.open_devtools();
                }
                if let Some(window) = app.get_webview_window("capsule") {
                    window.open_devtools();
                }
                if let Some(window) = app.get_webview_window("ask") {
                    window.open_devtools();
                }
            }

            let app_handle = app.handle().clone();

            // Tao keeps native resizing and the maximized work area for undecorated windows.
            #[cfg(target_os = "windows")]
            if let Some(main_window) = app.get_webview_window("main") {
                main_window.set_decorations(false)?;
                // The undecorated shadow reserves non-client insets inside Tao's minimum size.
                main_window.set_shadow(false)?;
            }

            // Initialize data directory and database
            let data_dir = data_location::app_data_dir(app.handle())?;
            std::fs::create_dir_all(&data_dir)?;
            let db_path = data_dir.join("munia.db");
            // Restores the sound if a previous run crashed while it held the mute.
            let mute_app = app_handle.clone();
            audio::output_mute::init(&data_dir, move || {
                audio::output_not_muted_warning(&mute_app)
            });

            // Initialize stores
            let config_manager = storage::ConfigManager::new(app_handle.clone());
            let dictionary_store = storage::DictionaryStore::new(db_path)
                .map_err(|e| anyhow::anyhow!("Failed to init dictionary store: {}", e))?;

            let shared_client = build_shared_http_client();

            let app_registry = app_detector::registry::AppRegistry::builtin()
                .map_err(|error| anyhow::anyhow!("Failed to init app registry: {error}"))?;
            let app_mapping_store = app_detector::user_mappings::UserAppMappingStore::new(
                app_handle.clone(),
                app_registry,
            );
            let context_detector =
                app_detector::ContextDetectorHandle::start_default(app_mapping_store.clone());
            let pipeline_handle = pipeline::PipelineHandle::new(
                app_handle.clone(),
                shared_client.clone(),
                context_detector.clone(),
            );

            // Plan `languages-in-general`: chosen languages without settings get their built-in
            // preset, before any window loads the config.
            tauri::async_runtime::block_on(
                commands::language_presets::give_bundled_presets_at_startup(
                    &app_handle,
                    &config_manager,
                ),
            );

            // Load initial config to get hotkey
            let mut initial_config =
                tauri::async_runtime::block_on(config_manager.load()).unwrap_or_default();
            if !cfg!(feature = "relay-dev") {
                sync_auto_start_preference(&app_handle, &config_manager, &mut initial_config);
            }
            #[cfg(target_os = "windows")]
            {
                let dark = initial_config.theme.eq_ignore_ascii_case("dark");
                windows_backdrop::apply_to_main_window(&app_handle, dark);
            }
            // Plan `onboarding-shortcut-gate`: until onboarding is finished no shortcut runs.
            // Set before any shortcut is registered, so nothing slips through before the
            // window loads and tells us which page it shows.
            let onboarding_completed = config_manager.onboarding_completed();
            app.manage(shortcut_gate::ShortcutGateState::new(
                shortcut_gate::ShortcutGate::at_startup(onboarding_completed),
            ));
            if !onboarding_completed {
                tracing::info!("Shortcut gate: none (onboarding not finished)");
            }
            // Windows start hidden, so the Dock choice applies before any window shows. It
            // also sets up the pill and the Ask panel for full-screen Spaces.
            apply_dock_visibility(&app_handle, initial_config.show_in_dock);
            #[cfg(target_os = "windows")]
            {
                apply_overlay_windows(&app_handle);
                window_shown::watch_main_window(&app_handle);
            }
            app.manage(config_manager);
            app.manage(dictionary_store);
            app.manage(app_mapping_store);
            app.manage(shared_client);
            app.manage(context_detector);
            app.manage(pipeline_handle);
            app.manage(meeting::State::default());
            // Plan `speed-by-preset`: run timings (durations only) are kept in the app data folder.
            app.manage(timing::RunTimingBuffer::load(
                data_dir.join(timing::RUN_TIMINGS_FILE),
            ));
            // Plan `typing-speed-and-nudge`: speaking and typing totals, and the nudge.
            let speed_stats =
                speed_stats::SpeedStats::load(Some(data_dir.join(speed_stats::STATS_FILE)));
            speed_stats.set_enabled(initial_config.measure_typing_speed);
            speed_stats::start_worker(app_handle.clone(), speed_stats.clone());
            app.manage(speed_stats);
            app.manage(commands::speech_setup::SpeechSetupState::default());
            // Plan `quick-speech-setup`: tell the built-in speech engine where models live, and
            // drop presets whose model file is gone.
            tauri::async_runtime::block_on(commands::speech_setup::init(&app_handle));
            // Plan `ai-polish-setup`: the same for Built-in AI, and start its server when it is in
            // use.
            app.manage(commands::ai_setup::AiSetupState::default());
            // Plan `warm-builtin-ai`: after the server starts, read each language's instructions
            // before the first dictation.
            let warm_up_app = app_handle.clone();
            llm::builtin::set_warm_up(move || {
                tauri::async_runtime::spawn(pipeline::warm_up_builtin_ai(warm_up_app.clone()));
            });
            tauri::async_runtime::block_on(commands::ai_setup::init(&app_handle));
            // Initialize Relay Host after built-in speech/AI setup so model paths and
            // reconciled presets are ready before the host binds.
            {
                let config = tauri::async_runtime::block_on(
                    app_handle.state::<storage::ConfigManager>().load(),
                )
                .unwrap_or_default();
                #[cfg(feature = "cloud-integration")]
                {
                    tauri::async_runtime::block_on(relay_host::init(
                        &app_handle,
                        data_dir.clone(),
                        &config,
                    ));
                    relay_client::init(&app_handle, data_dir.clone());
                }
                // Plan `searxng-setup`: where the Built-in search lives, and its start at launch.
                search_server::init(&app_handle, &config);
            }
            // Plan `auto-update`: the update status and the automatic checks.
            updates::start(&app_handle);
            app.manage(commands::ask::AskDictationState::default());
            // Plan `hands-free-mode`: the wake-phrase listener (started below, when it is on).
            app.manage(hands_free::runtime::HandsFreeState::default());
            app.manage(commands::hands_free::HandsFreeSetupState::default());
            app.manage(ask_panel::AskPanelState::default());
            #[cfg(not(target_os = "windows"))]
            app.manage(copy_pill_hit_test::CopyPillHitTest::default());
            app.manage(commands::audio::MicMonitorState::default());
            app.manage(HotkeyModeCache(Arc::new(Mutex::new(
                initial_config.hotkey_mode.clone(),
            ))));
            app.manage(AskHotkeyCache(Arc::new(Mutex::new(
                initial_config.ask_hotkey.clone(),
            ))));
            app.manage(HotkeyRoleCache(Arc::new(Mutex::new(
                hotkey::hotkey_registration_plan_from_config(&initial_config.hotkeys)
                    .unwrap_or_default(),
            ))));
            app.manage(hotkey::NativeHotkeyRuntime::default());
            let hotkey_registration_error = Arc::new(Mutex::new(None));
            app.manage(HotkeyRegistrationError(hotkey_registration_error.clone()));
            let hotkey_supervisor = hotkey::HotkeySupervisor::default();
            app.manage(hotkey_supervisor.clone());
            app.manage(CloseToTrayCache(Arc::new(Mutex::new(
                initial_config.close_to_tray,
            ))));
            // Register global shortcut from config
            let handler = hotkey::build_shortcut_handler(app_handle.clone());
            app.handle().plugin(
                tauri_plugin_global_shortcut::Builder::new()
                    .with_handler(handler)
                    .build(),
            )?;
            if restore_shortcuts(&app.config().identifier,&initial_config.hotkeys) {
                tracing::info!(target:"munia_lib::pipeline::hold", "Restoring configured shortcuts at startup");
                let generation = hotkey_supervisor.begin_registration_attempt();
                if let Err(message) = record_hotkey_registration_result(
                    &app_handle,
                    &hotkey_supervisor,
                    generation,
                    commands::misc::register_configured_shortcuts(&app_handle, &initial_config),
                ) {
                    tracing::warn!("Initial global shortcut registration failed: {message}");
                }
                spawn_hotkey_supervisor(app_handle.clone());
            }

            // System tray
            let tray_menu = tray::build_tray_menu(&app_handle, false, true)
                .map_err(|e| anyhow::anyhow!("Failed to build tray menu: {}", e))?;

            // macOS: a black-on-transparent "template image" (from
            // icons/source/munia-tray.svg). macOS then tints it itself, so it reads
            // correctly on light and dark menu bars. Other platforms keep the app icon.
            // The development build adds a dot (icons/dev/tray.svg), since a template image
            // has no colour to tell the two apps apart.
            #[cfg(all(
                target_os = "macos",
                not(any(feature = "dev-build", feature = "cloud-staging"))
            ))]
            let tray_builder = TrayIconBuilder::new()
                .icon(tauri::include_image!("icons/tray-template.png"))
                .icon_as_template(true);
            #[cfg(all(
                target_os = "macos",
                any(feature = "dev-build", feature = "cloud-staging")
            ))]
            let tray_builder = TrayIconBuilder::new()
                .icon(tauri::include_image!("icons/dev/tray-template.png"))
                .icon_as_template(true);
            #[cfg(not(target_os = "macos"))]
            let tray_builder = TrayIconBuilder::new().icon(
                app.default_window_icon()
                    .expect("default window icon missing")
                    .clone(),
            );

            let tray = tray_builder
                .menu(&tray_menu)
                .tooltip(APP_NAME)
                .on_menu_event(move |app, event| {
                    use tray::MenuAction::*;
                    let window = app.get_webview_window("main");
                    let visible = || {
                        window
                            .as_ref()
                            .is_some_and(|win| win.is_visible().unwrap_or(false))
                    };
                    for action in tray::menu_actions(event.id.as_ref(), visible) {
                        match action {
                            Quit => app.exit(0),
                            Show => {
                                if let Some(win) = &window {
                                    let _ = win.show();
                                }
                            }
                            Hide => {
                                if let Some(win) = &window {
                                    let _ = win.hide();
                                }
                            }
                            Focus => {
                                if let Some(win) = &window {
                                    let _ = win.set_focus();
                                }
                            }
                            Emit(name) => {
                                if let Some(win) = &window {
                                    let _ = win.emit(name, ());
                                }
                            }
                            Refresh => {
                                if window.is_some() {
                                    refresh_tray(app);
                                }
                            }
                            ToggleRecording
                                if !shortcut_gate::allows(app, hotkey::HotkeyRole::Dictation) => {}
                            ToggleRecording => {
                                let handle = app.clone();
                                tauri::async_runtime::spawn(async move {
                                    let pipeline = handle.state::<pipeline::PipelineHandle>();
                                    if pipeline.current_state() == pipeline::PipelineState::Idle {
                                        if let Err(e) = pipeline.start().await {
                                            tracing::error!("Tray start recording failed: {}", e);
                                        }
                                    } else if pipeline.current_state()
                                        == pipeline::PipelineState::Recording
                                    {
                                        if let Err(e) = pipeline.stop().await {
                                            tracing::error!("Tray stop recording failed: {}", e);
                                        }
                                    }
                                });
                            }
                            ToggleHandsFree => {
                                tauri::async_runtime::spawn(hands_free::runtime::toggle_from_tray(
                                    app.clone(),
                                ));
                            }
                        }
                    }
                })
                .on_tray_icon_event(|tray, event| {
                    let should_show = matches!(
                        event,
                        TrayIconEvent::Click {
                            button: MouseButton::Left,
                            button_state: MouseButtonState::Up,
                            ..
                        } | TrayIconEvent::DoubleClick {
                            button: MouseButton::Left,
                            ..
                        }
                    );
                    if should_show {
                        let app = tray.app_handle();
                        if let Some(window) = app.get_webview_window("main") {
                            let _ = window.show();
                            let _ = window.set_focus();
                            refresh_tray(app);
                        }
                    }
                })
                .build(app)?;

            app.manage(TrayHandle {
                tray: Mutex::new(tray),
            });

            // Close-to-tray: intercept window close
            if let Some(main_window) = app.get_webview_window("main") {
                let handle = app.handle().clone();
                main_window.on_window_event(move |event| {
                    #[cfg(feature = "cloud-integration")]
                    if matches!(event, tauri::WindowEvent::Focused(true)) {
                        let app = handle.clone();
                        tauri::async_runtime::spawn(async move {
                            relay_host::refresh_network(&app).await;
                        });
                    }
                    if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                        let close_to_tray = *handle
                            .state::<CloseToTrayCache>()
                            .0
                            .lock()
                            .unwrap_or_else(|e| e.into_inner());
                        if close_to_tray {
                            api.prevent_close();
                            // Save window state before hiding (skip if minimized)
                            if let Some(w) = handle.get_webview_window("main") {
                                if let (Ok(pos), Ok(size)) = (w.outer_position(), w.outer_size()) {
                                    if pos.x > -1000
                                        && pos.y > -1000
                                        && size.width >= 720
                                        && size.height >= 480
                                    {
                                        let ws = WindowState {
                                            x: pos.x,
                                            y: pos.y,
                                            width: size.width,
                                            height: size.height,
                                        };
                                        if let Ok(store) = handle.store(data_location::store_path(
                                            storage::SETTINGS_FILE,
                                        )) {
                                            if let Ok(val) = serde_json::to_value(&ws) {
                                                store.set("window_state", val);
                                                let _ = store.save();
                                            }
                                        }
                                    }
                                }
                                let _ = w.hide();
                            }
                            refresh_tray(&handle);
                        }
                    }
                });
            }

            if let Some(ask_window) = app.get_webview_window("ask") {
                attach_ask_window_close_handler(app.handle(), &ask_window);
            }

            // Restore window state from previous session
            if let Ok(store) = app
                .handle()
                .store(data_location::store_path(storage::SETTINGS_FILE))
            {
                if let Some(val) = store.get("window_state") {
                    if let Ok(ws) = serde_json::from_value::<WindowState>(val.clone()) {
                        // Validate: skip if coordinates are off-screen (e.g. -32000 from minimized
                        // state)
                        if ws.x > -1000 && ws.y > -1000 && ws.width >= 720 && ws.height >= 480 {
                            if let Some(window) = app.get_webview_window("main") {
                                let _ = window.set_position(tauri::Position::Physical(
                                    tauri::PhysicalPosition::new(ws.x, ws.y),
                                ));
                                let _ = window.set_size(tauri::Size::Physical(
                                    tauri::PhysicalSize::new(ws.width, ws.height),
                                ));
                            }
                        }
                    }
                }
            }

            // Start minimized: only show window if not configured to start minimized
            if !initial_config.start_minimized {
                if let Some(window) = app.get_webview_window("main") {
                    let _ = window.show();
                    let _ = window.set_focus();
                }
            }

            tracing::info!("{APP_NAME} started");

            // Plan `language-prompt-library`: the daily check for languages with auto-update on.
            commands::language_presets::start_auto_updates(app_handle.clone());

            // P1-2: Pre-warm HTTP connection pool in background
            let warm_handle = app_handle.clone();
            tauri::async_runtime::spawn(async move {
                let pipeline = warm_handle.state::<pipeline::PipelineHandle>();
                pipeline.pre_warm().await;
            });

            // Plan `hands-free-mode`: start listening if Hands-free mode is on. Off the setup
            // thread: opening the microphone and loading the wake model take a moment.
            {
                let handle = app_handle.clone();
                tauri::async_runtime::spawn(async move {
                    commands::hands_free::apply_saved(&handle).await;
                });
            }

            let startup_args = std::env::args().collect::<Vec<_>>();
            if let Some(action) = parse_cli_action(&startup_args) {
                dispatch_cli_action(&app_handle, action);
            }

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            meeting::meeting_status,
            meeting::meeting_control,
            meeting::meeting_configure,
            meeting::export_meeting_recording,
            data_location::settings_store_path,
            #[cfg(feature = "cloud-integration")]
            relay_host::refresh_relay_network,
            #[cfg(feature = "cloud-integration")]
            relay_host::account::cloud_account,
            #[cfg(feature = "cloud-integration")]
            relay_client::select_cloud_host,
            #[cfg(feature = "cloud-integration")]
            relay_client::clear_expired_cloud_host,
            #[cfg(feature = "cloud-integration")]
            relay_host::relay_status,
            #[cfg(feature = "cloud-integration")]
            relay_host::set_relay_enabled,
            #[cfg(feature = "cloud-integration")]
            relay_host::remove_relay_client,
            #[cfg(feature = "cloud-integration")]
            relay_host::refresh_relay_pairing,
            #[cfg(feature = "cloud-integration")]
            relay_host::stop_relay_pairing,
            #[cfg(feature = "cloud-integration")]
            relay_host::relay_pairing_prompt,
            #[cfg(feature = "cloud-integration")]
            relay_host::decide_relay_pairing,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_status,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_capabilities,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_register,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_request_pairing,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_pair_local,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_check_pairing,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_set_force_relay,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_test_connection,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_use_for_speech,
            #[cfg(feature = "cloud-integration")]
            relay_client::relay_client_clear,
            start_recording,
            stop_recording,
            abort_recording,
            copy_offer_to_clipboard,
            dismiss_copy_offer,
            resolve_translation_preview,
            confirm_tutorial_selection_replacement,
            commands::hands_free::get_hands_free_status,
            commands::hands_free::download_hands_free_model,
            commands::hands_free::cancel_hands_free_model_download,
            commands::ask::ask_anything,
            commands::ask::start_ask_dictation,
            commands::ask::stop_ask_dictation,
            commands::ask::start_ask_flow,
            commands::ask::stop_ask_flow,
            commands::ask::abort_ask_dictation,
            commands::ask::take_pending_ask_message,
            commands::ask::answer_ask_anyway,
            commands::ask::open_ask_source,
            commands::web_search::get_web_search_status,
            commands::web_search::save_web_search,
            commands::web_search::remove_web_search,
            commands::web_search::test_web_search,
            search_server::builtin_search_status,
            search_server::install_builtin_search,
            search_server::check_builtin_search_update,
            search_server::update_builtin_search,
            search_server::remove_builtin_search,
            ask_panel::close_ask_panel,
            ask_panel::focus_ask_panel,
            ask_panel::set_ask_cursor,
            ask_panel::resize_ask_panel,
            ask_panel::set_ask_panel_hit_rect,
            ask_panel::ask_panel_limits,
            updates::update_status,
            updates::check_for_update,
            updates::install_update,
            updates::restart_to_update,
            set_capsule_frame,
            copy_pill_hit_test::set_copy_pill_hit_rect,
            overlay_window::set_overlay_visible,
            overlay_window::set_capsule_error_visible,
            capsule_state::get_capsule_snapshot,
            capsule_state::report_capsule_show_failure,
            capsule_diagnostics::report_capsule_visibility,
            capsule_state::dismiss_snapshot_error,
            ask_panel::copy_ask_text,
            ask_panel::insert_ask_text,
            commands::audio::list_input_devices,
            commands::audio::start_mic_level_monitor,
            commands::audio::stop_mic_level_monitor,
            commands::translation::set_active_translation_target,
            commands::translation::get_translation_language_defaults,
            commands::language_presets::list_language_presets,
            commands::language_presets::download_language_preset,
            commands::language_presets::load_language_preset,
            commands::language_presets::get_language_library_status,
            commands::translation::cycle_translation_target,
            commands::app_mappings::get_latest_mapping_candidate,
            commands::app_mappings::list_custom_app_mappings,
            commands::app_mappings::save_custom_app_mapping,
            commands::app_mappings::update_custom_app_mapping,
            commands::app_mappings::set_custom_app_mapping_enabled,
            commands::app_mappings::delete_custom_app_mapping,
            commands::app_mappings::reset_custom_app_mappings,
            commands::app_mappings::set_family_scene_assignment,
            show_ask_window,
            commands::misc::check_accessibility_permission,
            commands::misc::request_accessibility_permission,
            commands::permissions::get_microphone_permission,
            commands::permissions::request_microphone_permission,
            commands::permissions::get_automation_permission,
            commands::permissions::request_automation_permission,
            commands::permissions::open_privacy_settings,
            commands::misc::request_browser_access,
            commands::config::get_config,
            commands::config::update_config,
            commands::credentials::get_credential_status,
            commands::credentials::read_credential,
            commands::credentials::set_credential,
            commands::credentials::clear_credential,
            commands::stt::test_speech_preset,
            commands::speech_setup::get_speech_setup_status,
            commands::speech_setup::get_builtin_backend_info,
            window_shown::main_window_shown,
            windows_backdrop::sync_main_window_backdrop,
            commands::speech_setup::start_speech_setup,
            commands::speech_setup::cancel_speech_setup,
            commands::speech_setup::list_speech_models,
            commands::language_setup::set_your_languages,
            commands::language_setup::dismiss_language_setup,
            commands::speech_setup::delete_speech_model,
            commands::speech_setup::get_speech_hardware,
            commands::llm::test_ai_preset,
            commands::ai_setup::get_ai_setup_status,
            commands::ai_setup::start_ai_setup,
            commands::ai_setup::cancel_ai_setup,
            commands::ai_setup::list_ai_models,
            commands::ai_setup::delete_ai_model,
            commands::ai_setup::get_ai_hardware,
            commands::preset_share::list_exportable_presets,
            commands::preset_share::export_presets,
            commands::preset_share::pick_preset_import,
            commands::preset_share::apply_preset_import,
            commands::preset_share::cancel_preset_import,
            #[cfg(feature = "cloud-integration")]
            relay_host::account::dictionary::dictionary_sync,
            commands::dictionary::dictionary_presets,
            commands::dictionary::edit_dictionary_preset,
            commands::dictionary::get_dictionary,
            commands::dictionary::add_dictionary_entry,
            commands::dictionary::update_dictionary_entry,
            commands::dictionary::remove_dictionary_entry,
            commands::dictionary::get_correction_rules,
            commands::dictionary::add_correction_rule,
            commands::dictionary::update_correction_rule,
            commands::dictionary::remove_correction_rule,
            commands::dictionary::set_correction_rule_enabled,
            commands::dictionary::preview_dictionary_import,
            commands::dictionary::commit_dictionary_import,
            commands::dictionary::export_dictionary_json,
            commands::dictionary::export_dictionary_csv,
            commands::misc::update_hotkey,
            commands::misc::update_ask_hotkey,
            commands::misc::pause_hotkey,
            commands::misc::resume_hotkey,
            commands::misc::set_shortcut_gate,
            commands::misc::refresh_tray_labels,
            commands::misc::get_platform_capabilities,
            commands::misc::get_hotkey_registration_error,
            commands::misc::get_hotkey_status,
            commands::misc::get_system_diagnostics,
            commands::misc::start_shortcut_capture,
            commands::misc::stop_shortcut_capture,
            commands::config::set_auto_start,
            commands::config::set_shortcut_tour_state,
            readiness::open_settings_pane,
            timing::get_run_timings,
            timing::clear_run_timings,
            speed_stats::get_speed_stats,
            speed_stats::reset_speed_stats,
            speed_stats::dismiss_typing_nudge,
        ])
        .build(context)
        .expect("error while building tauri application")
        .run(|_app, _event| {
            if let tauri::RunEvent::Exit = _event {
                // First, so nothing below can leave the user without sound.
                audio::output_mute::quit();
                // Delete any temporary meeting recording WAV before process exit.
                meeting::cleanup(_app);
                #[cfg(feature = "cloud-integration")]
                relay_host::stop(_app);
                // No more shortcut retries while the app quits.
                if let Some(supervisor) = _app.try_state::<hotkey::HotkeySupervisor>() {
                    supervisor.stop();
                }
                // Plan `typing-speed-and-nudge`: count the burst in progress and save the totals.
                if let Some(stats) = _app.try_state::<speed_stats::SpeedStats>() {
                    stats.finish();
                    stats.save();
                }
                // Plan `hands-free-mode`: release the microphone and free the wake model (same
                // Metal reason as below).
                if let Some(hands_free) = _app.try_state::<hands_free::runtime::HandsFreeState>() {
                    hands_free.stop();
                }
                // Plan `quick-speech-setup`: free the built-in speech model before exit, or GGML's
                // Metal cleanup aborts the process.
                stt::builtin::engine().unload();
                // Plan `ai-polish-setup`: the built-in AI server is a separate program; stop it
                // too.
                llm::builtin::server().stop();
                // Plan `language-model-suggestions`: and the built-in speech server.
                llm::builtin::speech_server().stop();
                // Plan `searxng-setup`: the Built-in search server runs only while Munia runs.
                search_server::server().stop();
            }
            #[cfg(target_os = "macos")]
            if let tauri::RunEvent::Reopen {
                has_visible_windows,
                ..
            } = _event
            {
                if should_restore_main_window_on_reopen(has_visible_windows) {
                    restore_main_window(_app);
                    refresh_tray(_app);
                }
            }
        });
}
