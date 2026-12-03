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
