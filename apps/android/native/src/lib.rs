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
    sys::{jbyteArray, jlong, jstring},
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

#[cfg(feature = "cloud-dev")]
#[unsafe(no_mangle)]
extern "system" fn Java_dev_munia_android_RelayNative_openCloud(
    mut env: JNIEnv, _class: JClass, seed: JByteArray, host: JString, locator: JString, ca: JByteArray,
) -> jlong {
    guarded(&mut env, 0, |env| {
        let key = secret(env, &seed)?;
        let host: EndpointId = String::from(env.get_string(&host)?).parse().map_err(|e| Failure::new("invalid-pairing", e))?;
        let url: iroh::RelayUrl = String::from(env.get_string(&locator)?).parse().map_err(|e| Failure::new("invalid-pairing", e))?;
        if url.scheme() != "https" || !url.username().is_empty() || url.password().is_some() || url.query().is_some() || url.fragment().is_some() {
            return Err(Failure::new("invalid-pairing", "Invalid HTTPS relay URL"));
        }
        let tls = if ca.is_null() {
            iroh::tls::CaTlsConfig::default()
        } else {
            iroh::tls::CaTlsConfig::custom_roots([env.convert_byte_array(ca)?.into()])
        };
        let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().map_err(|e|Failure::new("internal",e))?;
        let endpoint = runtime.block_on(iroh::Endpoint::builder(iroh::endpoint::presets::Minimal)
            .secret_key(key).transport_config(speech::transport_config()).clear_address_lookup()
            .clear_ip_transports().portmapper_config(iroh::endpoint::PortmapperConfig::Disabled)
            .ca_tls_config(tls)
            .relay_mode(iroh::RelayMode::Custom(iroh::RelayConfig::new(url.clone(), None).into())).bind())
            .map_err(|e|Failure::new("network",e))?;
        let session=runtime.block_on(speech::connect(&endpoint,EndpointAddr::new(host).with_relay_url(url)))?;
        Ok(Box::into_raw(Box::new(Link {runtime, endpoint:Some(endpoint), session:Some(session)})) as jlong)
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
extern "system" fn Java_dev_munia_android_RelayNative_request(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    wave: JByteArray,
) -> jstring {
    guarded(&mut env, std::ptr::null_mut(), |env| {
        let wave = env.convert_byte_array(&wave)?;
        let link = link(handle)?;
        let session = link.session.as_mut().ok_or_else(|| Failure::new("closed", "no session"))?;
        let reply = link.runtime.block_on(session.request(&wave))?;
        let text = String::from_utf8(reply).map_err(|_| Failure::new("bad-response", "reply is not UTF-8"))?;
        Ok(env.new_string(text)?.into_raw())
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
