//! Exercise the provider adapters, routing and generated chat request together.
use super::*;
use crate::stt::{silence::pcm_tone, whisper_compat::WhisperCompatConfig, SttConfig};
use crate::voice_intent::VoiceMode;
use serde_json::json;
use wiremock::{
    matchers::{method, path},
    Mock, MockServer, ResponseTemplate,
};

#[tokio::test]
async fn recorded_audio_reaches_the_translation_engine_with_the_configured_target() {
    let server = MockServer::start().await;
    Mock::given(method("POST"))
        .and(path("/v1/audio/transcriptions"))
        .respond_with(
            ResponseTemplate::new(200)
                .set_body_json(json!({"text":"open the window", "language":"en"})),
        )
        .expect(1)
        .mount(&server)
        .await;
    Mock::given(method("POST"))
        .and(path("/v1/chat/completions"))
        .respond_with(ResponseTemplate::new(200).set_body_json(
            json!({"choices":[{"message":{"role":"assistant","content":"窓を開けて"}}]}),
        ))
        .expect(1)
        .mount(&server)
        .await;

    let client = reqwest::Client::builder().no_proxy().build().unwrap();
    let mut speech = crate::stt::create_provider(
        WhisperCompatConfig {
            provider_name: "fixture".into(),
            endpoint: format!("{}/v1/audio/transcriptions", server.uri()),
            model: "speech-fixture".into(),
            verbose_json: true,
            builtin_llama_server: false,
        },
        Some(client.clone()),
    );
    speech
        .connect(&SttConfig {
            mvad_enabled: false,
            ..SttConfig::default()
        })
        .await
        .unwrap();
    let mut pcm = vec![0; 16_000];
    pcm.extend(pcm_tone(0.3, 1.0, 16_000));
    pcm.extend(vec![0; 16_000]);
    speech.send_audio(&pcm).await.unwrap();
    let transcript = speech.disconnect().await.unwrap().unwrap();
    assert_eq!(transcript, "open the window");

    let config = apply_pipeline_start_options(
        storage::AppConfig::from_stored_value(json!({"target_lang":"ja"})).unwrap(),
        PipelineStartOptions {
            force_translate: true,
        },
    );
    let intent = route_pipeline_voice_intent(VoiceMode::Translate, &transcript, None, &config);
    let (translate, target) = request_translation(&intent, &transcript, &config);
    let language = language_parts(
        &config,
        None,
        translate,
        &target,
        false,
        &transcript,
        speech.detected_language().as_deref(),
    );
    let request = polish_request(
        &config,
        app_detector::types::ContextProfile::general_native().summary(),
        String::new(),
        vec![],
        vec![],
        &transcript,
        language,
        translate,
        target,
        None,
        &intent,
        None,
    );
    let preset = storage::AiPreset::server(
        "fixture",
        "Translation fixture",
        &format!("{}/v1", server.uri()),
        "ai-fixture",
    );
    let reply = llm::create_provider(Some(client))
        .polish(
            &llm::LlmConfig::from_preset(&preset, String::new()),
            &request,
            None,
        )
        .await
        .unwrap();
    assert_eq!(reply.polished_text, "窓を開けて");
    let requests = server.received_requests().await.unwrap();
    let chat: serde_json::Value = requests[1].body_json().unwrap();
    assert_eq!(chat["model"], "ai-fixture");
    assert!(chat["messages"][0]["content"]
        .as_str()
        .unwrap()
        .contains("Japanese"));
    assert_eq!(
        chat["messages"][1]["content"],
        "<transcription>\nopen the window\n</transcription>"
    );
}
