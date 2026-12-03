mod support;

use oratype_lib::{commands::dictionary, commands::translation, storage::DictionaryStore};
use serde_json::json;
use support::invoke;
use tauri::test::{mock_builder, mock_context, noop_assets, MockRuntime};
use tauri::{App, WebviewWindow, WebviewWindowBuilder};

fn desktop() -> (App<MockRuntime>, WebviewWindow<MockRuntime>) {
    let app = mock_builder()
        .manage(DictionaryStore::new(":memory:".into()).unwrap())
        .invoke_handler(tauri::generate_handler![
            dictionary::add_dictionary_entry,
            dictionary::get_dictionary,
            dictionary::update_dictionary_entry,
            dictionary::remove_dictionary_entry,
            dictionary::add_correction_rule,
            dictionary::get_correction_rules,
            dictionary::set_correction_rule_enabled,
            translation::get_translation_language_defaults,
        ])
        .build(mock_context(noop_assets()))
        .unwrap();
    let window = WebviewWindowBuilder::new(&app, "main", Default::default())
        .build()
        .unwrap();
    (app, window)
}

#[test]
fn dictionary_edits_validate_before_changing_stored_rows() {
    let (_app, window) = desktop();
    let call = |cmd, body| invoke(&window, cmd, body);
    call(
        "add_dictionary_entry",
        json!({"word":"  cedar  ", "pronunciation":null}),
    )
    .unwrap();
    let entries = call("get_dictionary", json!({})).unwrap();
    let id = &entries[0]["id"];
    assert_eq!(entries[0]["word"], "cedar");
    assert!(call("add_dictionary_entry", json!({"word":"cedar"})).is_err());
    assert!(call("update_dictionary_entry", json!({"id":id, "word":"  "})).is_err());
    assert_eq!(call("get_dictionary", json!({})).unwrap(), entries);
    call(
        "update_dictionary_entry",
        json!({"id":id, "word":"pine", "pronunciation":"  " }),
    )
    .unwrap();
    assert_eq!(
        call("get_dictionary", json!({})).unwrap(),
        json!([{"id":id, "word":"pine", "pronunciation":null}])
    );
    call("remove_dictionary_entry", json!({"id":id})).unwrap();
    assert_eq!(call("get_dictionary", json!({})).unwrap(), json!([]));
}

#[test]
fn correction_switch_rejects_a_mistyped_payload_without_mutating_the_rule() {
    let (_app, window) = desktop();
    invoke(
        &window,
        "add_correction_rule",
        json!({"pattern":"see der", "replacement":"cedar"}),
    )
    .unwrap();
    let list = || invoke(&window, "get_correction_rules", json!({})).unwrap();
    let id = list()[0]["id"].clone();
    assert!(invoke(
        &window,
        "set_correction_rule_enabled",
        json!({"id":id, "enabled":"false"})
    )
    .is_err());
    assert_eq!(list()[0]["enabled"], true);
    invoke(
        &window,
        "set_correction_rule_enabled",
        json!({"id":id, "enabled":false}),
    )
    .unwrap();
    assert_eq!(list()[0]["enabled"], false);
}

#[test]
fn translation_settings_receive_distinct_nonempty_language_prompts() {
    let (_app, window) = desktop();
    let prompts = invoke(&window, "get_translation_language_defaults", json!({})).unwrap();
    for language in ["en", "ja"] {
        assert!(!prompts[language].as_str().unwrap().trim().is_empty());
    }
    assert_ne!(prompts["en"], prompts["ja"]);
}
