use crate::{dictionary_io, storage};

fn validate_dictionary_inputs(
    word: String,
    pronunciation: Option<String>,
) -> Result<(String, Option<String>), String> {
    let word = word.trim().to_string();
    if word.is_empty() {
        return Err("Word cannot be empty".to_string());
    }
    if word.chars().count() > 100 {
        return Err("Word is too long (max 100 characters)".to_string());
    }
    let pronunciation = pronunciation
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty());
    if pronunciation
        .as_ref()
        .is_some_and(|value| value.chars().count() > 100)
    {
        return Err("Pronunciation is too long (max 100 characters)".to_string());
    }
    Ok((word, pronunciation))
}

#[tauri::command]
pub async fn get_dictionary(
    preset: Option<String>,
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
) -> Result<Vec<storage::DictionaryEntry>, String> {
    let state = state.book(cloud_scope.as_deref())?;
    state
        .list_in(preset.as_deref().unwrap_or_default())
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn add_dictionary_entry(
    preset: Option<String>,
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    word: String,
    pronunciation: Option<String>,
) -> Result<(), String> {
    let state = state.book(cloud_scope.as_deref())?;
    let (word, pronunciation) = validate_dictionary_inputs(word, pronunciation)?;
    state
        .add_in(
            preset.as_deref().unwrap_or_default(),
            &word,
            pronunciation.as_deref(),
        )
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn update_dictionary_entry(
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    id: i64,
    word: String,
    pronunciation: Option<String>,
) -> Result<(), String> {
    let state = state.book(cloud_scope.as_deref())?;
    let (word, pronunciation) = validate_dictionary_inputs(word, pronunciation)?;
    state
        .update(id, &word, pronunciation.as_deref())
        .await
        .map_err(|error| error.to_string())
}

#[tauri::command]
pub async fn remove_dictionary_entry(
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    id: i64,
) -> Result<(), String> {
    let state = state.book(cloud_scope.as_deref())?;
    state.remove(id).await.map_err(|e| e.to_string())
}

fn validate_correction_inputs(
    pattern: String,
    replacement: String,
) -> Result<(String, String), String> {
    let pattern = pattern.trim().to_string();
    let replacement = replacement.trim().to_string();
    if pattern.is_empty() {
        return Err("Wrong phrase cannot be empty".to_string());
    }
    if replacement.is_empty() {
        return Err("Correct phrase cannot be empty".to_string());
    }
    if pattern.chars().count() > 120 {
        return Err("Wrong phrase is too long (max 120 characters)".to_string());
    }
    if replacement.chars().count() > 120 {
        return Err("Correct phrase is too long (max 120 characters)".to_string());
    }
    Ok((pattern, replacement))
}

#[tauri::command]
pub async fn get_correction_rules(
    preset: Option<String>,
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
) -> Result<Vec<storage::CorrectionRule>, String> {
    let state = state.book(cloud_scope.as_deref())?;
    state
        .rules_in(preset.as_deref().unwrap_or_default())
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn add_correction_rule(
    preset: Option<String>,
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    pattern: String,
    replacement: String,
    enabled: Option<bool>,
) -> Result<(), String> {
    let state = state.book(cloud_scope.as_deref())?;
    let (pattern, replacement) = validate_correction_inputs(pattern, replacement)?;
    state
        .insert_correction(
            preset.as_deref().unwrap_or_default(),
            &pattern,
            &replacement,
            enabled.unwrap_or(true),
        )
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn remove_correction_rule(
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    id: i64,
) -> Result<(), String> {
    let state = state.book(cloud_scope.as_deref())?;
    state.remove_correction(id).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn set_correction_rule_enabled(
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    id: i64,
    enabled: bool,
) -> Result<(), String> {
    let state = state.book(cloud_scope.as_deref())?;
    state
        .set_correction_enabled(id, enabled)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn update_correction_rule(
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    id: i64,
    pattern: String,
    replacement: String,
    enabled: bool,
) -> Result<(), String> {
    let state = state.book(cloud_scope.as_deref())?;
    let (pattern, replacement) = validate_correction_inputs(pattern, replacement)?;
    state
        .update_correction(id, &pattern, &replacement, enabled)
        .await
        .map_err(|error| error.to_string())
}

#[tauri::command]
pub async fn preview_dictionary_import(
    preset: Option<String>,
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    bytes: Vec<u8>,
    format: dictionary_io::ImportFormat,
) -> Result<dictionary_io::DictionaryImportReport, String> {
    let state = state.book(cloud_scope.as_deref())?;
    let parsed = dictionary_io::parse_dictionary_import(&bytes, format)
        .map_err(|error| error.to_string())?;
    dictionary_io::preview_dictionary_import_in(
        &state,
        &parsed,
        preset.as_deref().unwrap_or_default(),
    )
    .await
    .map_err(|error| error.to_string())
}

#[tauri::command]
pub async fn commit_dictionary_import(
    preset: Option<String>,
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    bytes: Vec<u8>,
    format: dictionary_io::ImportFormat,
) -> Result<dictionary_io::DictionaryImportReport, String> {
    let state = state.book(cloud_scope.as_deref())?;
    let parsed = dictionary_io::parse_dictionary_import(&bytes, format)
        .map_err(|error| error.to_string())?;
    dictionary_io::commit_dictionary_import_in(
        &state,
        parsed,
        preset.as_deref().unwrap_or_default(),
    )
    .await
    .map_err(|error| error.to_string())
}

#[tauri::command]
pub async fn export_dictionary_json(
    preset: Option<String>,
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
) -> Result<String, String> {
    let state = state.book(cloud_scope.as_deref())?;
    let dictionary = state
        .list_in(preset.as_deref().unwrap_or_default())
        .map_err(|error| error.to_string())?;
    let corrections = state
        .rules_in(preset.as_deref().unwrap_or_default())
        .map_err(|error| error.to_string())?;
    dictionary_io::export_dictionary_json(&dictionary, &corrections)
        .map_err(|error| error.to_string())
}

#[tauri::command]
pub async fn export_dictionary_csv(
    preset: Option<String>,
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
) -> Result<String, String> {
    let state = state.book(cloud_scope.as_deref())?;
    let dictionary = state
        .list_in(preset.as_deref().unwrap_or_default())
        .map_err(|error| error.to_string())?;
    let corrections = state
        .rules_in(preset.as_deref().unwrap_or_default())
        .map_err(|error| error.to_string())?;
    dictionary_io::export_dictionary_csv(&dictionary, &corrections)
        .map_err(|error| error.to_string())
}

#[tauri::command]
pub async fn dictionary_presets(
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
) -> Result<Vec<storage::dictionaries::Preset>, String> {
    let state = state.book(cloud_scope.as_deref())?;
    state.presets().map_err(|_| "dictionary_read".to_string())
}

#[derive(serde::Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum PresetEdit {
    Create { name: String, copy: Option<String> },
    Rename { id: String, name: String },
    Enable { id: String, enabled: bool },
    Delete { id: String },
}

#[tauri::command]
pub async fn edit_dictionary_preset(
    state: tauri::State<'_, storage::DictionaryStore>,
    cloud_scope: Option<String>,
    edit: PresetEdit,
) -> Result<String, String> {
    let state = state.book(cloud_scope.as_deref())?;
    match edit {
        PresetEdit::Create { name, copy } => state.create_preset(&name, copy.as_deref()),
        PresetEdit::Rename { id, name } => state.rename_preset(&id, &name).map(|_| id),
        PresetEdit::Enable { id, enabled } => state.set_preset_enabled(&id, enabled).map(|_| id),
        PresetEdit::Delete { id } => state.delete_preset(&id).map(|_| String::new()),
    }
    .map_err(|_| "dictionary_edit".to_string())
}

#[cfg(test)]
mod tests {
    use super::{validate_correction_inputs, validate_dictionary_inputs};

    #[test]
    fn validate_dictionary_inputs_counts_unicode_scalars_and_normalizes_optional_value() {
        let (word, pronunciation) =
            validate_dictionary_inputs("  Seabryn  ".to_string(), Some("  sea brin  ".to_string()))
                .unwrap();
        assert_eq!(word, "Seabryn");
        assert_eq!(pronunciation.as_deref(), Some("sea brin"));

        assert!(validate_dictionary_inputs("你".repeat(100), None).is_ok());
        assert!(validate_dictionary_inputs("你".repeat(101), None).is_err());
        assert!(validate_dictionary_inputs("Seabryn".to_string(), Some(" ".to_string())).is_ok());
    }

    #[test]
    fn validate_correction_inputs_trims_valid_values() {
        let (pattern, replacement) =
            validate_correction_inputs("  拓肯  ".to_string(), "  Token  ".to_string())
                .expect("valid correction");

        assert_eq!(pattern, "拓肯");
        assert_eq!(replacement, "Token");
    }

    #[test]
    fn validate_correction_inputs_rejects_empty_values() {
        assert!(validate_correction_inputs("".to_string(), "Token".to_string()).is_err());
        assert!(validate_correction_inputs("拓肯".to_string(), "  ".to_string()).is_err());
    }

    #[test]
    fn validate_correction_inputs_rejects_overlong_values() {
        let too_long = "a".repeat(121);

        assert!(validate_correction_inputs(too_long.clone(), "Token".to_string()).is_err());
        assert!(validate_correction_inputs("拓肯".to_string(), too_long).is_err());
    }
}
