use std::{
    collections::HashSet,
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};

use anyhow::{anyhow, ensure, Context, Result};
use koel_connect::{EndpointId, HandlerError, Host, Node, Transport};
use serde::Deserialize;
use tauri::Manager;

use crate::{
    credentials::{resolve_stt_config_secret, SystemCredentialVault},
    relay_wav::{canonical_pcm, read_identity, SAMPLE_RATE},
    storage::{AppConfig, SpeechProviderKind},
    stt::{provider_for_preset, SttConfig},
    timing::UploadProbe,
};

pub const BUNDLE_ID: &str = "dev.oratype.mac.relay-dev";

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Settings {
    bind: SocketAddr,
    identity: PathBuf,
    allowed_client: EndpointId,
    speech_preset_id: String,
}

struct RunningHost(Mutex<Option<Host>>);

pub async fn start(app: &tauri::AppHandle, data_dir: &Path, config: &AppConfig) -> Result<()> {
    ensure!(
        app.config().identifier == BUNDLE_ID,
        "Relay Dev requires its own bundle ID"
    );
    let settings: Settings = serde_json::from_slice(
        &std::fs::read(data_dir.join("relay-host.json")).context("read Relay Dev pairing")?,
    )
    .context("parse Relay Dev pairing")?;
    let ip = settings.bind.ip();
    ensure!(
        !ip.is_unspecified() && !ip.is_multicast() && settings.bind.port() != 0,
        "Relay Dev requires a concrete LAN address and port"
    );
    let secret = read_identity(&settings.identity)?;
    let preset = config.active_speech_preset().clone();
    ensure!(
        preset.id == config.active_speech_preset_id
            && preset.id == settings.speech_preset_id
            && preset.kind == SpeechProviderKind::OpenaiCompatible,
        "The copied PC Speech preset must be active"
    );
    crate::stt::config::build_whisper_config(&preset)
        .map_err(|_| anyhow!("Invalid PC Speech preset"))?;
    let stt_config = SttConfig {
        api_key: resolve_stt_config_secret(config, &SystemCredentialVault)
            .map_err(|_| anyhow!("Unable to read the Relay Dev Speech credential"))?,
        language: config.speech_language().map(str::to_owned),
        sample_rate: SAMPLE_RATE,
        vocabulary: Vec::new(),
    };
    let client = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|_| anyhow!("Unable to prepare PC Speech HTTP client"))?;
    let node = Node::bind(
        secret,
        Transport::Lan {
            bind: settings.bind,
        },
    )
    .await
    .map_err(|_| anyhow!("Unable to bind the Relay Dev LAN socket"))?;
    let preset = Arc::new(preset);
    let stt_config = Arc::new(stt_config);
    let inference = Arc::new(tokio::sync::Semaphore::new(1));
    let host = node.serve(HashSet::from([settings.allowed_client]), move |peer, wav| {
        let preset = Arc::clone(&preset);
        let stt_config = Arc::clone(&stt_config);
        let inference = Arc::clone(&inference);
        let client = client.clone();
        async move {
            let pcm = canonical_pcm(&wav).ok_or(HandlerError)?;
            let _permit = inference.acquire().await.map_err(|_| HandlerError)?;
            let probe = UploadProbe::default();
            let mut provider =
                provider_for_preset(&preset, Some(client)).map_err(|_| HandlerError)?;
            provider.set_upload_probe(probe.clone());
            provider.connect(&stt_config).await.map_err(|_| HandlerError)?;
            provider.send_audio(pcm).await.map_err(|_| HandlerError)?;
            let answer = provider.disconnect().await;
            let marks = probe.snapshot();
            if let (Some(start), Some(end)) = (marks.started_at, marks.finished_at) {
                tracing::info!(
                    %peer,
                    wav_bytes = marks.wav_bytes,
                    upload_ms = end.saturating_duration_since(start).as_millis(),
                    success = answer.is_ok(),
                    transcript_bytes = answer.as_ref().ok().and_then(Option::as_ref).map_or(0, String::len),
                    "PC Speech response"
                );
            }
            answer.map(|text| text.unwrap_or_default().into_bytes()).map_err(|_| HandlerError)
        }
    });
    tracing::info!(host = %host.addr().id, bind = %settings.bind, "Relay Dev LAN ready");
    app.manage(RunningHost(Mutex::new(Some(host))));
    Ok(())
}

pub fn stop(app: &tauri::AppHandle) {
    if let Some(state) = app.try_state::<RunningHost>() {
        let host = state.0.lock().unwrap_or_else(|e| e.into_inner()).take();
        if let Some(host) = host {
            let _ = tauri::async_runtime::block_on(host.shutdown());
        }
    }
}
