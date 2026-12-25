use crate::pipeline;
use std::sync::Mutex;
use tauri::menu::{CheckMenuItem, Menu, MenuItem, PredefinedMenuItem};
use tauri::Manager;
use tauri_plugin_store::StoreExt;

/// Managed tray icon handle for dynamic menu/tooltip updates.
pub struct TrayHandle {
    pub tray: Mutex<tauri::tray::TrayIcon>,
}

struct TrayLabels {
    show_window: &'static str,
    hide_window: &'static str,
    start_recording: &'static str,
    stop_recording: &'static str,
    /// Plan `hands-free-mode`: the on/off item.
    hands_free: &'static str,
    settings: &'static str,
    about: &'static str,
    quit: &'static str,
}

fn get_tray_labels(lang: &str) -> TrayLabels {
    match lang {
        "zh-Hant" => TrayLabels {
            show_window: "顯示視窗",
            hide_window: "隱藏視窗",
            start_recording: "開始錄音",
            stop_recording: "停止錄音",
            hands_free: "免提模式",
            settings: "設定",
            about: "關於 {app}",
            quit: "結束",
        },
        "es" => TrayLabels {
            show_window: "Mostrar ventana",
            hide_window: "Ocultar ventana",
            start_recording: "Empezar a grabar",
            stop_recording: "Detener grabación",
            hands_free: "Modo manos libres",
            settings: "Ajustes",
            about: "Acerca de {app}",
            quit: "Salir",
        },
        "fr" => TrayLabels {
            show_window: "Afficher la fenêtre",
            hide_window: "Masquer la fenêtre",
            start_recording: "Démarrer l’enregistrement",
            stop_recording: "Arrêter l’enregistrement",
            hands_free: "Mode mains libres",
            settings: "Réglages",
            about: "À propos de {app}",
            quit: "Quitter",
        },
        "de" => TrayLabels {
            show_window: "Fenster anzeigen",
            hide_window: "Fenster ausblenden",
            start_recording: "Aufnahme starten",
            stop_recording: "Aufnahme beenden",
            hands_free: "Freihändiger Modus",
            settings: "Einstellungen",
            about: "Über {app}",
            quit: "Beenden",
        },
        "ja" => TrayLabels {
            show_window: "ウインドウを表示",
            hide_window: "ウインドウを隠す",
            start_recording: "録音を開始",
            stop_recording: "録音を停止",
            hands_free: "ハンズフリーモード",
            settings: "設定",
            about: "{app} について",
            quit: "終了",
        },
        "zh" => TrayLabels {
            show_window: "显示窗口",
            hide_window: "隐藏窗口",
            start_recording: "开始录音",
            stop_recording: "停止录音",
            hands_free: "免提模式",
            settings: "设置",
            about: "关于 {app}",
            quit: "退出",
        },
        _ => TrayLabels {
            show_window: "Show Window",
            hide_window: "Hide Window",
            start_recording: "Start Recording",
            stop_recording: "Stop Recording",
            hands_free: "Hands-free Mode",
            settings: "Settings",
            about: "About {app}",
            quit: "Quit",
        },
    }
}

fn app_config_value(app: &tauri::AppHandle) -> Option<serde_json::Value> {
    app.store(crate::data_location::store_path(
        crate::storage::SETTINGS_FILE,
    ))
    .ok()
    .and_then(|store| store.get("app_config"))
}

/// Plan `hands-free-mode`: whether Hands-free mode is on, for the tray's check mark.
fn hands_free_enabled(app: &tauri::AppHandle) -> bool {
    app_config_value(app)
        .and_then(|config| {
            config
                .get("hands_free")
                .and_then(|value| value.get("enabled"))
                .and_then(|value| value.as_bool())
        })
        .unwrap_or(false)
}

fn tray_language(app: &tauri::AppHandle) -> String {
    app_config_value(app)
        .and_then(|config| {
            config
                .get("ui_language")
                .and_then(|value| value.as_str())
                .map(String::from)
        })
        .unwrap_or_else(|| "en".to_string())
}

/// Menu contents before Tauri creates platform menu objects.
#[derive(Debug, PartialEq)]
enum TrayItem {
    Action(&'static str, String),
    Check(&'static str, &'static str, bool),
    Separator,
}

fn tray_items(lang: &str, recording: bool, visible: bool, hands_free: bool) -> [TrayItem; 9] {
    use TrayItem::*;
    let labels = get_tray_labels(lang);
    [
        Action(
            "show_hide",
            if visible {
                labels.hide_window
            } else {
                labels.show_window
            }
            .into(),
        ),
        Separator,
        Action(
            "record",
            if recording {
                labels.stop_recording
            } else {
                labels.start_recording
            }
            .into(),
        ),
        Check("hands_free", labels.hands_free, hands_free),
        Separator,
        Action("settings", labels.settings.into()),
        Separator,
        Action("about", labels.about.replace("{app}", crate::APP_NAME)),
        Action("quit", labels.quit.into()),
    ]
}

/// Build (or rebuild) the system tray menu based on current state.
pub fn build_tray_menu(
    app: &tauri::AppHandle,
    is_recording: bool,
    window_visible: bool,
) -> Result<Menu<tauri::Wry>, Box<dyn std::error::Error>> {
    let items = tray_items(
        &tray_language(app),
        is_recording,
        window_visible,
        hands_free_enabled(app),
    );
    build_menu_from_items(app, items)
}

fn build_menu_from_items<R: tauri::Runtime>(
    app: &tauri::AppHandle<R>,
    items: [TrayItem; 9],
) -> Result<Menu<R>, Box<dyn std::error::Error>> {
    let menu = Menu::new(app)?;
    for item in items {
        match item {
            TrayItem::Action(id, label) => {
                menu.append(&MenuItem::with_id(app, id, label, true, None::<&str>)?)?
            }
            TrayItem::Check(id, label, checked) => menu.append(&CheckMenuItem::with_id(
                app,
                id,
                label,
                true,
                checked,
                None::<&str>,
            )?)?,
            TrayItem::Separator => menu.append(&PredefinedMenuItem::separator(app)?)?,
        }
    }
    Ok(menu)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum MenuAction {
    Hide,
    Show,
    Focus,
    Refresh,
    Emit(&'static str),
    ToggleRecording,
    ToggleHandsFree,
    Quit,
}

pub(crate) fn menu_actions(id: &str, visible: impl FnOnce() -> bool) -> &'static [MenuAction] {
    use MenuAction::*;
    match id {
        "show_hide" if visible() => &[Hide, Refresh],
        "show_hide" => &[Show, Focus, Refresh],
        "settings" => &[Emit("tray:settings"), Show, Focus, Refresh],
        "about" => &[Emit("tray:about"), Show, Focus, Refresh],
        "record" => &[ToggleRecording],
        "hands_free" => &[ToggleHandsFree],
        "quit" => &[Quit],
        _ => &[],
    }
}

/// Rebuild the tray menu and update tooltip based on pipeline state.
pub fn refresh_tray(app: &tauri::AppHandle) {
    let is_recording = app
        .try_state::<pipeline::PipelineHandle>()
        .map(|p| p.current_state() == pipeline::PipelineState::Recording)
        .unwrap_or(false);
    let window_visible = app
        .get_webview_window("main")
        .and_then(|w| w.is_visible().ok())
        .unwrap_or(false);

    if let Some(tray_handle) = app.try_state::<TrayHandle>() {
        if let Ok(tray) = tray_handle.tray.lock() {
            if let Ok(menu) = build_tray_menu(app, is_recording, window_visible) {
                let _ = tray.set_menu(Some(menu));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(target_os = "macos")]
    #[test]
    fn menu_bar_items_track_the_window_recorder_and_hands_free_listener() {
        use TrayItem::*;
        for visible in [false, true] {
            for recording in [false, true] {
                for listening in [false, true] {
                    let items = tray_items("en", recording, visible, listening);
                    assert_eq!(
                        items,
                        [
                            Action(
                                "show_hide",
                                if visible {
                                    "Hide Window"
                                } else {
                                    "Show Window"
                                }
                                .into()
                            ),
                            Separator,
                            Action(
                                "record",
                                if recording {
                                    "Stop Recording"
                                } else {
                                    "Start Recording"
                                }
                                .into()
                            ),
                            Check("hands_free", "Hands-free Mode", listening),
                            Separator,
                            Action("settings", "Settings".into()),
                            Separator,
                            Action("about", format!("About {}", crate::APP_NAME)),
                            Action("quit", "Quit".into()),
                        ]
                    );
                }
            }
        }
    }

    /// The idle capsule is always hidden, so everything its right-click menu offers
    /// (open the main window, Settings, quit) must be in the tray menu too.
    #[test]
    fn tray_labels_cover_the_capsule_menu_actions() {
        for lang in ["en", "zh", "zh-Hant", "es", "fr", "de", "ja"] {
            let labels = get_tray_labels(lang);
            assert!(!labels.show_window.is_empty());
            assert!(!labels.settings.is_empty());
            assert!(!labels.hands_free.is_empty());
            assert!(!labels.quit.is_empty());
        }
    }
}

#[cfg(all(test, target_os = "windows"))]
mod windows_menu_tests;
