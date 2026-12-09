//! JNI bridge for `dev.munia.android.RelayNative`.
//!
//! Each `open` binds a direct-LAN QUIC endpoint on the phone's persistent identity and admits the
//! pinned Munia Host on KoelRelay's speech ALPN (see `speech`, which mirrors koel-relay 2ac02de's
//! client with UDP segmentation offload off). `request` sends one complete WAV and returns the
//! Host's UTF-8 transcript. Failures are thrown as `dev.munia.android.RelayException` with a
//! stable `kind:` prefix that Kotlin maps to user-facing states. Audio, transcripts and keys are
//! never logged.

mod pair;
mod speech;
mod short_pairing;

use std::{
    net::SocketAddr,
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{Arc, Mutex},
};

use jni::{
    JNIEnv,
    objects::{GlobalRef, JByteArray, JClass, JObject, JString},
    sys::{jbyteArray, jboolean, jlong, jstring},
};
use tokio::sync::Notify;
use iroh::{Endpoint, EndpointAddr, EndpointId, SecretKey};

const EXCEPTION: &str = "dev/munia/android/RelayException";

static APP_CONTEXT: Mutex<Option<GlobalRef>> = Mutex::new(None);

/// A failure with a stable kind for Kotlin and a short detail for diagnostics.
pub(crate) struct Failure {
    kind: &'static str,
    detail: String,
}

impl Failure {
    pub(crate) fn new(kind: &'static str, detail: impl ToString) -> Self {
        Self { kind, detail: detail.to_string() }
    }
}

impl From<jni::errors::Error> for Failure {
    fn from(error: jni::errors::Error) -> Self {
        Self::new("internal", error)
    }
}

/// One admitted speech session to the pinned Host, driven by its own runtime.
struct Link {
    runtime: tokio::runtime::Runtime,
    endpoint: Option<Endpoint>,
    session: Option<speech::Session>,
}

impl Drop for Link {
    fn drop(&mut self) {
        drop(self.session.take());
        if let Some(endpoint) = self.endpoint.take() {
            self.runtime.block_on(endpoint.close());
        }
    }
}

fn guarded<T>(env: &mut JNIEnv, fallback: T, body: impl FnOnce(&mut JNIEnv) -> Result<T, Failure>) -> T {
    let result = catch_unwind(AssertUnwindSafe(|| body(env)))
        .unwrap_or_else(|_| Err(Failure::new("internal", "native panic")));
    match result {
        Ok(value) => value,
        Err(failure) => {
            if !env.exception_check().unwrap_or(false) {
                let _ = env.throw_new(EXCEPTION, format!("{}: {}", failure.kind, failure.detail));
            }
            fallback
        }
    }
}

fn secret(env: &JNIEnv, seed: &JByteArray) -> Result<SecretKey, Failure> {
    let bytes: [u8; 32] = env
        .convert_byte_array(seed)?
        .try_into()
        .map_err(|_| Failure::new("identity", "expected a 32-byte Ed25519 seed"))?;
    Ok(SecretKey::from_bytes(&bytes))
}

/// The Kotlin parser provides canonical IPv4 sockets separated by commas.
fn peer_addr(env: &mut JNIEnv, host: &JString, locators: &JString) -> Result<EndpointAddr, Failure> {
    let host: EndpointId = String::from(env.get_string(host)?).parse()
        .map_err(|error| Failure::new("invalid-pairing", error))?;
    let mut peer = EndpointAddr::new(host);
    for locator in String::from(env.get_string(locators)?).split(',') {
        let addr: SocketAddr = locator.parse().map_err(|error| Failure::new("invalid-pairing", error))?;
        peer = peer.with_ip_addr(addr);
    }
    Ok(peer)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_init(
    mut env: JNIEnv,
    _class: JClass,
    application: JObject,
) {
    guarded(&mut env, (), |env| {
        let mut initialized = APP_CONTEXT.lock().map_err(|_| Failure::new("internal", "lock"))?;
        if initialized.is_some() {
            return Ok(());
        }
        let vm = env.get_java_vm()?;
        let context = env.new_global_ref(application)?;
        // The JVM and the retained global reference stay valid for the app process.
        #[cfg(target_os = "android")]
        unsafe {
            iroh::dns::install_android_jni_context(
                vm.get_java_vm_pointer().cast(),
                context.as_obj().as_raw().cast(),
            );
        }
        #[cfg(not(target_os = "android"))]
        let _ = vm;
        *initialized = Some(context);
        Ok(())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_endpointId(
    mut env: JNIEnv,
    _class: JClass,
    seed: JByteArray,
) -> jstring {
    guarded(&mut env, std::ptr::null_mut(), |env| {
        let id = secret(env, &seed)?.public().to_string();
        Ok(env.new_string(id)?.into_raw())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_open(
    mut env: JNIEnv,
    _class: JClass,
    seed: JByteArray,
    host: JString,
    locator: JString,
) -> jlong {
    guarded(&mut env, 0, |env| {
        let key = secret(env, &seed)?;
        let peer = peer_addr(env, &host, &locator)?;
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|error| Failure::new("internal", error))?;
        let endpoint = runtime.block_on(speech::bind(key))?;
        let mut link = Link { runtime, endpoint: Some(endpoint), session: None };
        let endpoint = link.endpoint.as_ref().expect("endpoint is bound");
        link.session = Some(link.runtime.block_on(speech::connect(endpoint, peer))?);
        Ok(Box::into_raw(Box::new(link)) as jlong)
    })
}

struct PendingEndpoint(Option<Endpoint>);

impl Drop for PendingEndpoint {
    fn drop(&mut self) {
        if let Some(endpoint) = self.0.take() {
            tokio::spawn(async move { endpoint.close().await });
        }
    }
}

async fn admit(endpoint: Endpoint, peer: EndpointAddr) -> Result<(Endpoint, speech::Session), Failure> {
    let mut pending = PendingEndpoint(Some(endpoint));
    let session = speech::connect(pending.0.as_ref().expect("pending endpoint"), peer).await?;
    Ok((pending.0.take().expect("admitted endpoint"), session))
}

// Race admission only. The caller sends its one payload on the winning session.
#[cfg(feature = "cloud-dev")]
async fn prefer_direct<T>(
    direct: impl std::future::Future<Output = Result<T, Failure>>,
    relay: impl std::future::Future<Output = Result<T, Failure>>,
    head_start: std::time::Duration,
) -> Result<T, Failure> {
    tokio::pin!(direct, relay);
    if let Ok(result) = tokio::time::timeout(head_start, &mut direct).await {
        return match result {
            Err(error) if error.kind != "not-approved" => relay.await,
            other => other,
        };
    }
    tokio::select! {
        biased;
        result = &mut direct => match result {
            Err(error) if error.kind != "not-approved" => relay.await,
            other => other,
        },
        result = &mut relay => match result {
            Err(error) if error.kind != "not-approved" => direct.await,
            other => other,
        },
    }
}

#[cfg(feature = "cloud-dev")]
#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_openCloud(
    mut env: JNIEnv, _class: JClass, seed: JByteArray, host: JString, locator: JString, ca: JByteArray, direct: JString,
) -> jlong {
    guarded(&mut env, 0, |env| {
        let key = secret(env, &seed)?;
        let (host, url, tls, direct) = cloud_route(env, &host, &locator, &ca, &direct)?;
        open_cloud_link(cloud_session(key, host, url, tls, direct))
    })
}

#[cfg(feature = "cloud-dev")]
fn open_cloud_link(
    connect: impl std::future::Future<Output = Result<(Endpoint, speech::Session), Failure>>,
) -> Result<jlong, Failure> {
    // Keep QUIC timers and network events running between foreground requests.
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()
        .map_err(|e| Failure::new("internal", e))?;
    let (endpoint, session) = runtime.block_on(connect)?;
    Ok(Box::into_raw(Box::new(Link {
        runtime,
        endpoint: Some(endpoint),
        session: Some(session),
    })) as jlong)
}

#[cfg(feature = "cloud-dev")]
#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_openCloudDirect(
    mut env: JNIEnv, _class: JClass, seed: JByteArray, host: JString, direct: JString,
) -> jlong {
    guarded(&mut env, 0, |env| {
        let key = secret(env, &seed)?;
        let peer = peer_addr(env, &host, &direct)?;
        open_cloud_link(async {
            tokio::time::timeout(std::time::Duration::from_millis(750), direct_admission(key, peer))
                .await.map_err(|_| Failure::new("timeout", "direct admission timed out"))?
        })
    })
}

#[cfg(feature = "cloud-dev")]
async fn direct_admission(key: SecretKey, peer: EndpointAddr) -> Result<(Endpoint, speech::Session), Failure> {
    admit(speech::bind_direct(key, speech::cloud_transport_config()).await?, peer).await
}

#[cfg(feature = "cloud-dev")]
fn cloud_route(env: &mut JNIEnv, host: &JString, locator: &JString, ca: &JByteArray, direct: &JString)
    -> Result<(EndpointId, iroh::RelayUrl, iroh::tls::CaTlsConfig, Option<EndpointAddr>), Failure> {
    let direct_peer = if direct.is_null() { None } else { Some(peer_addr(env, host, direct)?) };
    let host: EndpointId = String::from(env.get_string(host)?).parse().map_err(|e| Failure::new("invalid-pairing", e))?;
    let url: iroh::RelayUrl = String::from(env.get_string(locator)?).parse().map_err(|e| Failure::new("invalid-pairing", e))?;
    if url.scheme() != "https" || !url.username().is_empty() || url.password().is_some() || url.query().is_some() || url.fragment().is_some() {
        return Err(Failure::new("invalid-pairing", "Invalid HTTPS relay URL"));
    }
    let tls = if ca.is_null() {
        iroh::tls::CaTlsConfig::default()
    } else {
        iroh::tls::CaTlsConfig::custom_roots([env.convert_byte_array(ca)?.into()])
    };
    Ok((host, url, tls, direct_peer))
}

#[cfg(feature = "cloud-dev")]
async fn cloud_session(
    key: SecretKey, host: EndpointId, url: iroh::RelayUrl, tls: iroh::tls::CaTlsConfig,
    direct_peer: Option<EndpointAddr>,
) -> Result<(Endpoint, speech::Session), Failure> {
    let relay_key = key.clone();
    let relay = async move {
        let endpoint = iroh::Endpoint::builder(iroh::endpoint::presets::Minimal)
            .secret_key(relay_key).transport_config(speech::cloud_transport_config()).clear_address_lookup()
            .clear_ip_transports().portmapper_config(iroh::endpoint::PortmapperConfig::Disabled)
            .ca_tls_config(tls)
            .relay_mode(iroh::RelayMode::Custom(iroh::RelayConfig::new(url.clone(), None).into()))
            .bind().await.map_err(|e| Failure::new("network", e))?;
        admit(endpoint, EndpointAddr::new(host).with_relay_url(url)).await
    };
    if let Some(peer) = direct_peer {
        let direct = direct_admission(key, peer);
        prefer_direct(direct, relay, std::time::Duration::from_millis(750)).await
    } else {
        relay.await
    }
}

async fn probe_session(
    cancel: &Notify,
    connect: impl std::future::Future<Output = Result<(Endpoint, speech::Session), Failure>>,
    millis: u64,
    locators: bool,
    explicit: bool,
) -> Result<String, Failure> {
    use std::time::Duration;
    tokio::select! {
        biased;
        _ = cancel.notified() => Err(Failure::new("closed", "probe cancelled")),
        result = async {
            let (endpoint, mut session) = if millis == 0 {
                connect.await?
            } else {
                tokio::time::timeout(Duration::from_millis(millis), connect)
                    .await.map_err(|_| Failure::new("timeout", "probe admission timed out"))??
            };
            let path = session.path();
            let request: &[u8] = if locators { br#"{"v":1,"kind":"locators"}"# }
                else { br#"{"v":1,"kind":"capabilities"}"# };
            let response = if explicit {
                session.request(request).await.ok()
            } else {
                tokio::time::timeout(Duration::from_secs(if locators { 3 } else { 4 }), session.request(request)).await
                    .ok().and_then(Result::ok)
            };
            // Admission succeeded even when an older host rejects the optional request.
            let health = response.and_then(|data| String::from_utf8(data).ok()).unwrap_or_default();
            drop(session);
            // Give the transport a chance to unregister without delaying the result.
            let _ = tokio::time::timeout(Duration::from_millis(100), endpoint.close()).await;
            Ok(serde_json::json!({"path": path, "reply": health}).to_string())
        } => result,
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_probe(
    mut env: JNIEnv, _class: JClass, token: jlong, seed: JByteArray, host: JString,
    locator: JString, ca: JByteArray, direct: JString, millis: jlong, locators: jboolean, explicit: jboolean,
) -> jstring {
    guarded(&mut env, std::ptr::null_mut(), |env| {
        // SAFETY: the caller keeps its token reference until this synchronous call returns.
        let cancel = unsafe { (token as *const Notify).as_ref() }
            .ok_or_else(|| Failure::new("closed", "no probe token"))?;
        let key = secret(env, &seed)?;
        let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build()
            .map_err(|e| Failure::new("internal", e))?;
        #[cfg(feature = "cloud-dev")]
        if String::from(env.get_string(&locator)?).starts_with("https://") {
            let (host, url, tls, direct) = cloud_route(env, &host, &locator, &ca, &direct)?;
            let health = runtime.block_on(probe_session(cancel, cloud_session(key, host, url, tls, direct), millis as u64, locators != 0, explicit != 0))?;
            return Ok(env.new_string(health)?.into_raw());
        }
        #[cfg(not(feature = "cloud-dev"))]
        let _ = (ca, direct);
        let peer = peer_addr(env, &host, &locator)?;
        let health = runtime.block_on(probe_session(cancel, async { admit(speech::bind(key).await?, peer).await }, millis as u64, locators != 0, explicit != 0))?;
        Ok(env.new_string(health)?.into_raw())
    })
}

fn link<'a>(handle: jlong) -> Result<&'a mut Link, Failure> {
    // SAFETY: Kotlin only passes handles returned by `open` and not yet passed to `close`, from
    // one worker thread at a time.
    unsafe { (handle as *mut Link).as_mut() }.ok_or_else(|| Failure::new("closed", "no session"))
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_path(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    guarded(&mut env, std::ptr::null_mut(), |env| {
        let link = link(handle)?;
        let path = link.session.as_ref().map_or("unknown", speech::Session::path);
        Ok(env.new_string(path)?.into_raw())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_isOpen(
    mut env: JNIEnv, _class: JClass, handle: jlong,
) -> jboolean {
    guarded(&mut env, 0, |_| Ok(u8::from(
        link(handle)?.session.as_ref().is_some_and(speech::Session::is_open),
    )))
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_uploadMillis(
    mut env: JNIEnv, _class: JClass, handle: jlong,
) -> jlong {
    guarded(&mut env, -1, |_| Ok(link(handle)?.session.as_ref()
        .and_then(|session| session.last_upload)
        .map_or(-1, |duration| duration.as_millis() as jlong)))
}

fn request_text(
    env: &mut JNIEnv, handle: jlong, payload: JByteArray, timeout_ms: Option<u64>,
) -> Result<jstring, Failure> {
    let payload = env.convert_byte_array(&payload)?;
    let link = link(handle)?;
    let session = link.session.as_mut().ok_or_else(|| Failure::new("closed", "no session"))?;
    let reply = link.runtime.block_on(async {
        if let Some(ms) = timeout_ms {
            tokio::time::timeout(std::time::Duration::from_millis(ms), session.request(&payload))
                .await
                .map_err(|_| Failure::new("timeout", "request timed out"))?
        } else {
            session.request(&payload).await
        }
    })?;
    let text = String::from_utf8(reply).map_err(|_| Failure::new("bad-response", "reply is not UTF-8"))?;
    Ok(env.new_string(text)?.into_raw())
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_request(
    mut env: JNIEnv, _class: JClass, handle: jlong, payload: JByteArray,
) -> jstring {
    guarded(&mut env, std::ptr::null_mut(), |env| request_text(env, handle, payload, None))
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_requestTimed(
    mut env: JNIEnv, _class: JClass, handle: jlong, payload: JByteArray, timeout_ms: jlong,
) -> jstring {
    guarded(&mut env, std::ptr::null_mut(), |env| {
        let timeout_ms = u64::try_from(timeout_ms).map_err(|_| Failure::new("timeout", "request timed out"))?;
        request_text(env, handle, payload, Some(timeout_ms))
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_close(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    guarded(&mut env, (), |_| {
        if handle != 0 {
            // SAFETY: see `link`; ownership returns here exactly once.
            drop(unsafe { Box::from_raw(handle as *mut Link) });
        }
        Ok(())
    })
}

// Request-to-connect pairing. A cancel token outlives its pairing so the UI thread can cancel
// without touching the worker's handle.

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_resolveShortCode(
    mut env: JNIEnv, _class: JClass, seed: JByteArray, locator: JString, code: JString,
) -> jstring {
    guarded(&mut env, std::ptr::null_mut(), |env| {
        let key = secret(env, &seed)?;
        let addr = String::from(env.get_string(&locator)?).parse()
            .map_err(|_| Failure::new("invalid-pairing", "invalid device address"))?;
        let code = String::from(env.get_string(&code)?);
        let rt = tokio::runtime::Builder::new_current_thread().enable_all().build()
            .map_err(|e| Failure::new("internal", e))?;
        let offer = rt.block_on(short_pairing::resolve(&code, addr, key))?;
        Ok(env.new_string(offer)?.into_raw())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_pairToken(mut env: JNIEnv, _class: JClass) -> jlong {
    guarded(&mut env, 0, |_| Ok(Arc::into_raw(Arc::new(Notify::new())) as jlong))
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_pairCancel(mut env: JNIEnv, _class: JClass, token: jlong) {
    guarded(&mut env, (), |_| {
        // SAFETY: Kotlin passes a live token from `pairToken` until `pairDropToken`.
        if let Some(notify) = unsafe { (token as *const Notify).as_ref() } {
            notify.notify_one();
        }
        Ok(())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_pairDropToken(mut env: JNIEnv, _class: JClass, token: jlong) {
    guarded(&mut env, (), |_| {
        if token != 0 {
            // SAFETY: ownership of the `pairToken` reference returns here exactly once.
            drop(unsafe { Arc::from_raw(token as *const Notify) });
        }
        Ok(())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_pairOpen(
    mut env: JNIEnv,
    _class: JClass,
    token: jlong,
    seed: JByteArray,
    host: JString,
    locator: JString,
    request: JByteArray,
) -> jlong {
    guarded(&mut env, 0, |env| {
        let key = secret(env, &seed)?;
        let peer = peer_addr(env, &host, &locator)?;
        let request = env.convert_byte_array(&request)?;
        let notify = token as *const Notify;
        if notify.is_null() {
            return Err(Failure::new("internal", "no cancel token"));
        }
        // SAFETY: the token is live (see `pairCancel`); take one more strong reference.
        let cancel = unsafe {
            Arc::increment_strong_count(notify);
            Arc::from_raw(notify)
        };
        let pairing = pair::open(cancel, key, peer, &request)?;
        Ok(Box::into_raw(Box::new(pairing)) as jlong)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_pairAwait(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    guarded(&mut env, std::ptr::null_mut(), |env| {
        // SAFETY: Kotlin passes a live `pairOpen` handle from its worker thread only.
        let pairing = unsafe { (handle as *mut pair::Pairing).as_mut() }
            .ok_or_else(|| Failure::new("closed", "no pairing"))?;
        let reply = pair::await_reply(pairing)?;
        Ok(env.byte_array_from_slice(&reply)?.into_raw())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_pairClose(mut env: JNIEnv, _class: JClass, handle: jlong) {
    guarded(&mut env, (), |_| {
        if handle != 0 {
            // SAFETY: ownership of the `pairOpen` handle returns here exactly once.
            drop(unsafe { Box::from_raw(handle as *mut pair::Pairing) });
        }
        Ok(())
    })
}

#[cfg(all(test, feature = "cloud-dev"))]
mod cloud_path_tests {
    use super::*;
    use std::{future::pending, time::Duration};

    #[tokio::test]
    async fn direct_admission_wins_without_starting_relay() {
        let route = prefer_direct(
            async { Ok("direct") },
            async { panic!("relay started before direct completed") },
            Duration::from_millis(750),
        ).await;
        assert_eq!(route.ok(), Some("direct"));
    }

    #[tokio::test]
    async fn stalled_or_failed_direct_admission_falls_back_to_relay() {
        let stalled = prefer_direct(pending(), async { Ok("relay") }, Duration::ZERO).await;
        assert_eq!(stalled.ok(), Some("relay"));
        let failed = prefer_direct(
            async { Err(Failure::new("network", "direct unavailable")) },
            async { Ok("relay") },
            Duration::from_millis(750),
        ).await;
        assert_eq!(failed.ok(), Some("relay"));
    }

    #[tokio::test]
    async fn direct_denial_is_not_retried_over_relay() {
        let route = prefer_direct::<()>(
            async { Err(Failure::new("not-approved", "denied")) },
            async { panic!("relay started after an authenticated denial") },
            Duration::from_millis(750),
        ).await;
        assert_eq!(route.err().map(|e| e.kind), Some("not-approved"));
    }
}
