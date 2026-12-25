//! The words in the boxes a portable copy shows before Munia has a window. The interface's own
//! string tables belong to the pages, which aren't running yet.

use std::path::Path;

pub struct PortableText {
    /// Followed by the size, such as " (2.3 GB)", and `copy_details`. Windows labels the Yes, No
    /// and Cancel buttons in its own language, so the text doesn't name them.
    pub copy_question: &'static str,
    pub copy_details: &'static str,
    pub copying: &'static str,
    pub copy_failed: &'static str,
    pub no_space: &'static str,
    pub setup_failed: &'static str,
    pub not_writable: &'static str,
}

pub fn portable_text(language: &str) -> PortableText {
    match language {
        "zh-Hant" => PortableText {
            copy_question: "要將現有的 {app} 設定和模型複製到這個資料夾嗎？",
            copy_details: "這個可攜版現在會將所有內容放在 munia.exe 旁邊的「userdata」資料夾。原本的檔案會保留在原處。\n\n如果不複製，{app} 會以全新設定開始。",
            copying: "正在複製設定和模型",
            copy_failed: "{app} 無法複製你的設定和模型。原本的檔案沒有變更。",
            no_space: "可用空間不足：需要 {needed}，目前剩餘 {free}。",
            setup_failed: "{app} 無法設定它的資料夾。",
            not_writable: "{app} 無法在它的資料夾內儲存檔案。\n\n這個可攜版會將所有內容放在 munia.exe 旁邊的「userdata」資料夾。請將整個資料夾移到可以儲存檔案的位置，例如「文件」，然後重新啟動。",
        },
        "zh" => PortableText {
            copy_question: "要将现有的 {app} 设置和模型复制到这个文件夹吗？",
            copy_details: "这个便携版现在会将所有内容放在 munia.exe 旁边的“userdata”文件夹中。原来的文件会保留在原处。\n\n如果不复制，{app} 会以全新设置开始。",
            copying: "正在复制设置和模型",
            copy_failed: "{app} 无法复制你的设置和模型。原来的文件没有更改。",
            no_space: "可用空间不足：需要 {needed}，目前剩余 {free}。",
            setup_failed: "{app} 无法设置它的文件夹。",
            not_writable: "{app} 无法在它的文件夹中保存文件。\n\n这个便携版会将所有内容放在 munia.exe 旁边的“userdata”文件夹中。请将整个文件夹移到可以保存文件的位置，例如“文档”，然后重新启动。",
        },
        "es" => PortableText {
            copy_question: "¿Copiar tus ajustes y modelos actuales de {app} a esta carpeta?",
            copy_details: "Esta copia portátil ahora guarda todo en la carpeta «userdata», junto a munia.exe. Los archivos originales se quedan donde están.\n\nSi no los copias, {app} empieza con ajustes nuevos.",
            copying: "Copiando ajustes y modelos",
            copy_failed: "{app} no pudo copiar tus ajustes y modelos. Los archivos originales no han cambiado.",
            no_space: "No hay suficiente espacio libre: se necesitan {needed} y quedan {free}.",
            setup_failed: "{app} no pudo preparar su carpeta.",
            not_writable: "{app} no puede guardar archivos en su carpeta.\n\nEsta copia portátil guarda todo en la carpeta «userdata», junto a munia.exe. Mueve la carpeta completa a un lugar donde puedas guardar archivos, como Documentos, y vuelve a abrir {app}.",
        },
        "fr" => PortableText {
            copy_question: "Copier vos réglages et modèles {app} existants dans ce dossier ?",
            copy_details: "Cette copie portable conserve désormais tout dans le dossier « userdata », à côté de munia.exe. Les fichiers d’origine restent à leur place.\n\nSi vous ne les copiez pas, {app} démarre avec de nouveaux réglages.",
            copying: "Copie des réglages et des modèles",
            copy_failed: "{app} n’a pas pu copier vos réglages et modèles. Les fichiers d’origine n’ont pas changé.",
            no_space: "Espace libre insuffisant : {needed} nécessaires, {free} disponibles.",
            setup_failed: "{app} n’a pas pu préparer son dossier.",
            not_writable: "{app} ne peut pas enregistrer de fichiers dans son dossier.\n\nCette copie portable conserve tout dans le dossier « userdata », à côté de munia.exe. Déplacez le dossier entier vers un emplacement où vous pouvez enregistrer des fichiers, comme Documents, puis relancez {app}.",
        },
        "de" => PortableText {
            copy_question: "Deine vorhandenen Einstellungen und Modelle von {app} in diesen Ordner kopieren?",
            copy_details: "Diese portable Kopie speichert jetzt alles im Ordner „userdata“ neben munia.exe. Die Originale bleiben, wo sie sind.\n\nWenn du sie nicht kopierst, startet {app} mit neuen Einstellungen.",
            copying: "Einstellungen und Modelle werden kopiert",
            copy_failed: "{app} konnte deine Einstellungen und Modelle nicht kopieren. Die Originale sind unverändert.",
            no_space: "Nicht genug freier Speicherplatz: {needed} benötigt, {free} frei.",
            setup_failed: "{app} konnte seinen Ordner nicht einrichten.",
            not_writable: "{app} kann in seinem Ordner keine Dateien speichern.\n\nDiese portable Kopie speichert alles im Ordner „userdata“ neben munia.exe. Verschiebe den ganzen Ordner an einen Ort, an dem du Dateien speichern kannst, zum Beispiel „Dokumente“, und starte {app} erneut.",
        },
        "ja" => PortableText {
            copy_question: "現在の {app} の設定とモデルをこのフォルダーにコピーしますか？",
            copy_details: "このポータブル版は、すべてのデータを munia.exe と同じ場所の「userdata」フォルダーに保存するようになりました。元のファイルはそのまま残ります。\n\nコピーしない場合、{app} は新しい設定で起動します。",
            copying: "設定とモデルをコピーしています",
            copy_failed: "{app} は設定とモデルをコピーできませんでした。元のファイルは変更されていません。",
            no_space: "空き容量が足りません。必要な容量は {needed}、空き容量は {free} です。",
            setup_failed: "{app} はフォルダーを準備できませんでした。",
            not_writable: "{app} は自分のフォルダーにファイルを保存できません。\n\nこのポータブル版は、すべてのデータを munia.exe と同じ場所の「userdata」フォルダーに保存します。フォルダー全体を「ドキュメント」など、ファイルを保存できる場所に移動してから、もう一度起動してください。",
        },
        _ => PortableText {
            copy_question: "Copy your existing {app} settings and models into this folder?",
            copy_details: "This portable copy now keeps everything in the \"userdata\" folder next to munia.exe. The originals stay where they are.\n\nIf you don't copy them, {app} starts with new settings.",
            copying: "Copying settings and models",
            copy_failed: "{app} couldn't copy your settings and models. The originals haven't changed.",
            no_space: "There isn't enough free space: {needed} needed, {free} free.",
            setup_failed: "{app} couldn't set up its folder.",
            not_writable: "{app} can't save files in its folder.\n\nThis portable copy keeps everything in the \"userdata\" folder next to munia.exe. Move the whole folder to a place where you can save files, such as Documents, then start it again.",
        },
    }
}

/// The interface language saved in the settings file in `data`.
pub fn saved_language(data: &Path) -> Option<String> {
    let settings = std::fs::read(data.join(crate::storage::SETTINGS_FILE)).ok()?;
    let settings: serde_json::Value = serde_json::from_slice(&settings).ok()?;
    Some(settings["app_config"]["ui_language"].as_str()?.to_string())
}

/// The interface language closest to the first of Windows' display languages, such as `zh-HK`.
pub fn interface_language(windows: &str) -> &'static str {
    let windows = windows.to_ascii_lowercase();
    let mut parts = windows.split('-');
    match parts.next() {
        Some("zh") if parts.any(|part| matches!(part, "hant" | "hk" | "mo" | "tw")) => "zh-Hant",
        Some("zh") => "zh",
        Some("es") => "es",
        Some("fr") => "fr",
        Some("de") => "de",
        Some("ja") => "ja",
        _ => "en",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_interface_language_has_its_own_text() {
        let languages = include_str!("../../src/i18n/languages.ts");
        let codes: Vec<_> = languages
            .lines()
            .filter_map(|line| line.trim().strip_prefix("{ value: '")?.split('\'').next())
            .collect();
        assert!(codes.contains(&"en") && codes.len() >= 7, "{codes:?}");

        let all = |code: &str| {
            let text = portable_text(code);
            [
                text.copy_question,
                text.copy_details,
                text.copying,
                text.copy_failed,
                text.no_space,
                text.setup_failed,
                text.not_writable,
            ]
        };
        let english = all("en");
        for code in codes {
            for (text, english) in all(code).iter().zip(english) {
                assert!(code == "en" || *text != english, "{code}: {english}");
                for part in ["{app}", "{needed}", "{free}", "userdata", "munia.exe"] {
                    assert_eq!(
                        text.contains(part),
                        english.contains(part),
                        "{code}: {text}"
                    );
                }
            }
        }
    }

    #[test]
    fn windows_languages_map_to_interface_languages() {
        for (windows, expected) in [
            ("zh-HK", "zh-Hant"),
            ("zh-TW", "zh-Hant"),
            ("zh-Hant-MO", "zh-Hant"),
            ("zh-CN", "zh"),
            ("zh-Hans-SG", "zh"),
            ("de-AT", "de"),
            ("fr-CA", "fr"),
            ("es-MX", "es"),
            ("ja-JP", "ja"),
            ("en-GB", "en"),
            ("ko-KR", "en"),
            ("", "en"),
        ] {
            assert_eq!(interface_language(windows), expected, "{windows}");
        }
    }

    #[test]
    fn the_saved_language_is_read_from_the_settings_file() {
        let data = tempfile::tempdir().unwrap();
        assert_eq!(saved_language(data.path()), None);
        let settings = data.path().join(crate::storage::SETTINGS_FILE);
        std::fs::write(&settings, "not json").unwrap();
        assert_eq!(saved_language(data.path()), None);
        std::fs::write(&settings, r#"{"app_config":{"ui_language":"zh-Hant"}}"#).unwrap();
        assert_eq!(saved_language(data.path()).as_deref(), Some("zh-Hant"));
    }
}
