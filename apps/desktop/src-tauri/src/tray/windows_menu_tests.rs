use super::*;
use tauri::menu::MenuItemKind;

#[test]
fn unattached_menu_contains_every_enabled_command_and_reflects_live_state() {
    let app = tauri::test::mock_app();
    for active in [false, true] {
        let items = tray_items("en", active, active, active);
        let menu = build_menu_from_items(app.handle(), items).unwrap();
        let mut items = vec![];
        for item in menu.items().unwrap() {
            match item {
                MenuItemKind::MenuItem(command) => {
                    assert!(command.is_enabled().unwrap());
                    items.push((command.id().as_ref().to_owned(), command.text().unwrap()));
                }
                MenuItemKind::Check(check) => {
                    assert!(check.is_enabled().unwrap());
                    assert_eq!(check.is_checked().unwrap(), active);
                    items.push((check.id().as_ref().to_owned(), check.text().unwrap()));
                }
                MenuItemKind::Predefined(_) => {}
                _ => panic!("unexpected tray item"),
            }
        }
        assert_eq!(
            items,
            [
                (
                    "show_hide",
                    if active { "Hide Window" } else { "Show Window" }
                ),
                (
                    "record",
                    if active {
                        "Stop Recording"
                    } else {
                        "Start Recording"
                    }
                ),
                ("hands_free", "Hands-free Mode"),
                ("settings", "Settings"),
                ("about", &format!("About {}", crate::APP_NAME)),
                ("quit", "Quit")
            ]
            .map(|(id, label)| (id.to_owned(), label.to_owned()))
        );
    }
}

#[test]
fn tray_clicks_route_each_command_and_focus_only_after_showing_the_window() {
    use MenuAction::*;
    for (id, expected) in [
        (
            "settings",
            &[Emit("tray:settings"), Show, Focus, Refresh][..],
        ),
        ("about", &[Emit("tray:about"), Show, Focus, Refresh]),
        ("record", &[ToggleRecording]),
        ("hands_free", &[ToggleHandsFree]),
        ("quit", &[Quit]),
        ("unknown", &[]),
    ] {
        assert_eq!(
            menu_actions(id, || panic!("visibility only affects show/hide")),
            expected
        );
    }
    assert_eq!(menu_actions("show_hide", || true), &[Hide, Refresh]);
    assert_eq!(menu_actions("show_hide", || false), &[Show, Focus, Refresh]);
}
