//! JNI bridge for `dev.munia.android.RelayNative`.
//!
//! Each `open` binds a KoelRelay node on the phone's persistent identity and authenticates the
//! pinned Munia Host over direct LAN QUIC. `request` sends one complete WAV and returns the Host's
//! UTF-8 transcript. Failures are thrown as `dev.munia.android.RelayException` with a stable
//! `kind:` prefix that Kotlin maps to user-facing states. Audio, transcripts and keys are never
//! logged.

mod pair;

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
use koel_relay::{EndpointAddr, EndpointId, Error, Node, Path, SecretKey, Session, Transport};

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

    fn relay(error: Error, unreachable: &'static str) -> Self {
        let kind = match &error {
            Error::Unauthorized => "not-approved",
            Error::Busy => "busy",
            Error::Timeout => "timeout",
            Error::TooLarge => "too-large",
            Error::HandlerFailed => "host-failed",
            Error::InvalidTarget | Error::InvalidRelayUrl => "invalid-pairing",
            Error::InvalidFrame => "protocol",
            Error::SessionClosed => "closed",
            Error::Transport(_) => unreachable,
        };
        Self::new(kind, error)
    }
}

impl From<jni::errors::Error> for Failure {
    fn from(error: jni::errors::Error) -> Self {
        Self::new("internal", error)
    }
}

/// One authenticated session to the pinned Host, driven by its own single-thread runtime.
struct Link {
    runtime: tokio::runtime::Runtime,
    node: Option<Node>,
    session: Option<Session>,
}

impl Drop for Link {
    fn drop(&mut self) {
        drop(self.session.take());
        if let Some(node) = self.node.take() {
            self.runtime.block_on(node.close());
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
        let host: EndpointId = String::from(env.get_string(&host)?)
            .parse()
            .map_err(|error| Failure::new("invalid-pairing", error))?;
        let locator: SocketAddr = String::from(env.get_string(&locator)?)
            .parse()
            .map_err(|error| Failure::new("invalid-pairing", error))?;
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|error| Failure::new("internal", error))?;
        let bind = if locator.is_ipv4() { "0.0.0.0:0" } else { "[::]:0" };
        let transport = Transport::Lan { bind: bind.parse().expect("static bind address") };
        let node = runtime
            .block_on(Node::bind(key, transport))
            .map_err(|error| Failure::relay(error, "network"))?;
        let mut link = Link { runtime, node: Some(node), session: None };
        let peer = EndpointAddr::new(host).with_ip_addr(locator);
        let node = link.node.as_ref().expect("node is bound");
        let session = link
            .runtime
            .block_on(node.connect(peer))
            .map_err(|error| Failure::relay(error, "unreachable"))?;
        link.session = Some(session);
        Ok(Box::into_raw(Box::new(link)) as jlong)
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
        let path = match link.session.as_ref().and_then(Session::selected_path) {
            Some(Path::Direct) => "direct",
            Some(Path::Relay) => "relay",
            None => "unknown",
        };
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
        let reply = link
            .runtime
            .block_on(session.request(&wave))
            .map_err(|error| Failure::relay(error, "network"))?;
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
        let host: EndpointId = String::from(env.get_string(&host)?)
            .parse()
            .map_err(|error| Failure::new("invalid-pairing", error))?;
        let locator: SocketAddr = String::from(env.get_string(&locator)?)
            .parse()
            .map_err(|error| Failure::new("invalid-pairing", error))?;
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
        let pairing = pair::open(cancel, key, host, locator, &request)?;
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
