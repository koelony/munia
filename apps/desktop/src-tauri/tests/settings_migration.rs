use oratype_lib::{parse_hotkey, storage::AppConfig};
use serde_json::json;

#[test]
fn custom_shortcuts_and_language_choices_survive_migration_and_a_second_load() {
    let legacy = json!({
        "hotkey": "Ctrl+Shift+J",
        "ask_hotkey": "Ctrl+Shift+K",
        "target_lang": "ja",
        "translate_enabled": true,
        "ui_language": "fr"
    });
    let migrated = AppConfig::from_stored_value_with_onboarding(legacy, true).unwrap();
    let saved = serde_json::to_value(migrated).unwrap();
    let restored = AppConfig::from_stored_value_with_onboarding(saved.clone(), true).unwrap();
    assert_eq!(restored.ui_language, "fr");
    assert_eq!(restored.translation.active_target, "ja");
    assert!(!restored.translate_enabled);
    for (binding, shortcut) in [
        (&restored.hotkeys.dictation_bindings[0], "Ctrl+Shift+J"),
        (&restored.hotkeys.ask_bindings[0], "Ctrl+Shift+K"),
    ] {
        let actual = binding.to_hotkey_string().unwrap();
        assert_eq!(
            parse_hotkey(&actual).unwrap(),
            parse_hotkey(shortcut).unwrap()
        );
    }
    assert_eq!(serde_json::to_value(restored).unwrap(), saved);
}
