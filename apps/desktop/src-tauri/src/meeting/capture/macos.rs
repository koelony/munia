//! ScreenCaptureKit's delegate borrows the session only while attached.
use super::Session;
use std::ffi::c_void;
use std::sync::Arc;
use std::time::{Duration, Instant};

extern "C" {
    fn munia_meeting_start(
        context: *const c_void,
        receive: unsafe extern "C" fn(*const c_void, *const f32, usize, u64),
        output: *mut *mut c_void,
    ) -> i32;
    fn munia_meeting_stop(output: *mut c_void);
}

pub(super) struct Output {
    handle: *mut c_void,
    _session: Arc<Session>,
}

pub(super) fn start(session: Arc<Session>) -> Result<Output, String> {
    let mut handle = std::ptr::null_mut();
    // SAFETY: the Arc keeps the allocation alive through stop. Failed starts
    // detach the callback synchronously before returning.
    let status = unsafe { munia_meeting_start(Arc::as_ptr(&session).cast(), receive, &mut handle) };
    match status {
        0 if !handle.is_null() => Ok(Output { handle, _session: session }),
        1 => Err("Meeting audio requires macOS 13 or later.".into()),
        2 => Err("Allow Munia in Screen & System Audio Recording under Privacy & Security, then reopen Munia.".into()),
        _ => Err("Could not start system audio. Check the display and audio output, then try again.".into()),
    }
}

impl Drop for Output {
    fn drop(&mut self) {
        // SAFETY: consumes the one retained handle and detaches the callback
        // before this struct releases its Arc, even if the OS stops later.
        unsafe { munia_meeting_stop(self.handle) };
    }
}

unsafe extern "C" fn receive(context: *const c_void, data: *const f32, len: usize, age_ns: u64) {
    // SAFETY: all delegate calls and detachment serialize on the same monitor.
    let session = unsafe { &*context.cast::<Session>() };
    if data.is_null() || len > 16_000 {
        session.fail();
        return;
    }
    let now = Instant::now();
    let first = now.checked_sub(Duration::from_nanos(age_ns)).unwrap_or(now);
    // SAFETY: the bridge checks the mono float format, alignment and byte
    // count, and retains the backing block until this call returns.
    let pcm = unsafe { std::slice::from_raw_parts(data, len) };
    if pcm.iter().all(|sample| sample.is_finite()) {
        session.samples(false, pcm.to_vec(), first);
    } else {
        session.fail();
    }
}
