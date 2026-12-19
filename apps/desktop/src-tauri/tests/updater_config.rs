use serde_json::Value;

#[test]
fn release_bundle_produces_signed_artifacts_for_the_configured_https_feed() {
    let base: Value = serde_json::from_str(include_str!("../tauri.conf.json")).unwrap();
    let release: Value = serde_json::from_str(include_str!("../tauri.release.conf.json")).unwrap();
    assert_eq!(base["bundle"]["createUpdaterArtifacts"], false);
    assert_eq!(release["bundle"]["createUpdaterArtifacts"], true);
    let updater = &base["plugins"]["updater"];
    let endpoints = updater["endpoints"].as_array().unwrap();
    assert!(!endpoints.is_empty());
    for endpoint in endpoints {
        let url = url::Url::parse(endpoint.as_str().unwrap()).unwrap();
        assert_eq!(url.scheme(), "https");
        assert!(url.path().ends_with("/latest.json"));
    }
    use base64::Engine;
    let key = base64::engine::general_purpose::STANDARD
        .decode(updater["pubkey"].as_str().unwrap())
        .unwrap();
    let key = String::from_utf8(key).unwrap();
    let packet = base64::engine::general_purpose::STANDARD
        .decode(key.lines().nth(1).unwrap())
        .unwrap();
    assert_eq!(packet.len(), 42); // algorithm, key id, and Ed25519 public key
    assert_eq!(&packet[..2], b"Ed");
}

#[test]
fn desktop_identities_and_windows_bundle_metadata_use_the_munia_brand() {
    let base: Value = serde_json::from_str(include_str!("../tauri.conf.json")).unwrap();
    let dev: Value = serde_json::from_str(include_str!("../tauri.dev-build.conf.json")).unwrap();
    let windows: Value = serde_json::from_str(include_str!("../tauri.windows.conf.json")).unwrap();
    let release: Value = serde_json::from_str(include_str!("../tauri.release.conf.json")).unwrap();
    let installer: Value = serde_json::from_str(include_str!("../tauri.bundle.conf.json")).unwrap();
    assert_eq!(base["productName"], "Munia");
    assert_eq!(dev["productName"], "Munia Dev");
    assert_eq!(base["identifier"], "dev.koelony.munia");
    assert_eq!(dev["identifier"], "dev.koelony.munia.dev");
    assert_eq!(windows["identifier"], base["identifier"]);
    for config in [base.clone(), dev.clone(), windows.clone()] {
        assert_eq!(config["mainBinaryName"], "munia");
    }
    for overlay in [dev, windows, release, installer] {
        for (field, expected) in [
            ("publisher", "Koelony"),
            ("copyright", "Copyright © Koelony"),
        ] {
            assert_eq!(
                overlay["bundle"]
                    .get(field)
                    .unwrap_or(&base["bundle"][field]),
                expected
            );
        }
    }
}

#[test]
fn staging_removes_the_production_feed_and_cannot_produce_update_packages() {
    let staging: Value = serde_json::from_str(include_str!("../tauri.staging.conf.json")).unwrap();
    let production: Value =
        serde_json::from_str(include_str!("../tauri.production.conf.json")).unwrap();

    // Tauri merges the overlay with the base config. Null removes a field.
    assert_eq!(staging["plugins"].get("updater"), Some(&Value::Null));
    assert_eq!(staging["bundle"]["createUpdaterArtifacts"], false);
    assert!(production["plugins"].get("updater").is_none());
    assert!(production.get("identifier").is_none());
    assert!(production.get("productName").is_none());
}
