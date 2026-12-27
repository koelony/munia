//! A fake CoreAudio with two microphones.
//!
//! The linker prefers a function defined in the test binary to the one with the same name in
//! Apple's frameworks, so `cpal` calls the functions at the end of this file. An "audio unit" is
//! CoreAudio's object for one open stream; a "property" is a value read from or set on an audio
//! unit or a device.
// Apple's names.
#![allow(non_snake_case, non_upper_case_globals)]

use coreaudio_sys::*;
use std::collections::BTreeMap;
use std::ffi::c_void;
use std::ptr::null;
use std::sync::{Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const BUILT_IN_MIC: &str = "Built-in mic";
pub const DESK_MIC: &str = "Desk mic";
/// Device ids, with the system default first.
const DEVICES: [(u32, &str); 2] = [(1, BUILT_IN_MIC), (2, DESK_MIC)];

const FORMAT: AudioStreamBasicDescription = AudioStreamBasicDescription {
    mSampleRate: 48_000.0,
    mFormatID: kAudioFormatLinearPCM,
    mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked,
    mBytesPerPacket: 4,
    mFramesPerPacket: 1,
    mBytesPerFrame: 4,
    mChannelsPerFrame: 1,
    mBitsPerChannel: 32,
    mReserved: 0,
};

// Audio unit properties. `coreaudio-sys` has them only with a feature Munia does not need.
const UNIT_STREAM_FORMAT: u32 = 8;
const REFUSED: OSStatus = -1;

/// How long the capture thread may take to open or close a microphone.
const WAIT: Duration = Duration::from_secs(5);

#[derive(Default)]
struct State {
    /// Open audio units and whether they are running.
    units: BTreeMap<usize, bool>,
    last_unit: usize,
    /// "The device is gone" listeners: device, function and its data.
    listeners: Vec<(u32, AudioObjectPropertyListenerProc, usize)>,
    refuse_to_start: bool,
}

static STATE: Mutex<State> = Mutex::new(State {
    units: BTreeMap::new(),
    last_unit: 0,
    listeners: Vec::new(),
    refuse_to_start: false,
});
static ONE_TEST_AT_A_TIME: Mutex<()> = Mutex::new(());

fn state() -> MutexGuard<'static, State> {
    STATE.lock().unwrap_or_else(|e| e.into_inner())
}

pub struct CoreAudio(#[allow(dead_code)] MutexGuard<'static, ()>);

impl CoreAudio {
    /// A CoreAudio with nothing open. Other tests wait until it is dropped.
    pub fn lock() -> Self {
        let guard = ONE_TEST_AT_A_TIME.lock().unwrap_or_else(|e| e.into_inner());
        let mut state = state();
        // Unit numbers go on, so a late call for an old unit never meets a new one.
        *state = State {
            last_unit: state.last_unit,
            ..State::default()
        };
        Self(guard)
    }

    pub fn running(&self) -> usize {
        state().units.values().filter(|running| **running).count()
    }

    /// How many microphone streams were ever opened.
    pub fn opened(&self) -> usize {
        state().last_unit
    }

    pub fn wait_until_opened(&self, count: usize) {
        let deadline = Instant::now() + WAIT;
        while self.opened() < count {
            assert!(Instant::now() < deadline, "the microphone was not opened");
            std::thread::sleep(Duration::from_millis(2));
        }
    }

    pub fn refuse_to_start(&self, refuse: bool) {
        state().refuse_to_start = refuse;
    }

    /// Tells the listeners that the microphone is gone, as CoreAudio does.
    pub fn unplug(&self, microphone: &str) {
        let (id, _) = DEVICES
            .iter()
            .find(|(_, name)| *name == microphone)
            .unwrap();
        // Called without the lock: a listener stops its audio unit.
        let listeners = state().listeners.clone();
        for (device, listener, data) in listeners {
            if device == *id {
                // SAFETY: the listener was registered with this data and not removed since.
                unsafe { listener.unwrap()(device, 0, null(), data as *mut c_void) };
            }
        }
    }

    /// The capture thread closes the microphone shortly after the recording has ended.
    pub fn assert_all_closed(&self, recording: &str) {
        let deadline = Instant::now() + WAIT;
        loop {
            let (running, open, listeners) = {
                let running = self.running();
                let state = state();
                (running, state.units.len(), state.listeners.len())
            };
            if (running, open, listeners) == (0, 0, 0) {
                return;
            }
            assert!(
                Instant::now() < deadline,
                "{recording}: {open} microphone streams left open ({running} running) and \
                 {listeners} device listeners"
            );
            std::thread::sleep(Duration::from_millis(2));
        }
    }
}

/// Writes a property's value.
///
/// # Safety
/// `out` must have room for a `T`.
unsafe fn give<T>(value: T, out: *mut c_void) -> OSStatus {
    out.cast::<T>().write_unaligned(value);
    0
}

#[no_mangle]
unsafe extern "C" fn AudioObjectGetPropertyDataSize(
    _object: AudioObjectID,
    address: *const AudioObjectPropertyAddress,
    _qualifier_size: u32,
    _qualifier: *const c_void,
    size: *mut u32,
) -> OSStatus {
    let bytes = match (*address).mSelector {
        kAudioHardwarePropertyDevices => size_of::<[AudioDeviceID; DEVICES.len()]>(),
        kAudioDevicePropertyStreamConfiguration => size_of::<AudioBufferList>(),
        kAudioDevicePropertyAvailableNominalSampleRates => size_of::<AudioValueRange>(),
        _ => return REFUSED,
    };
    give(bytes as u32, size.cast())
}

#[no_mangle]
unsafe extern "C" fn AudioObjectGetPropertyData(
    object: AudioObjectID,
    address: *const AudioObjectPropertyAddress,
    _qualifier_size: u32,
    _qualifier: *const c_void,
    _size: *mut u32,
    out: *mut c_void,
) -> OSStatus {
    match (*address).mSelector {
        kAudioHardwarePropertyDevices => give(DEVICES.map(|(id, _)| id), out),
        kAudioHardwarePropertyDefaultInputDevice => give(DEVICES[0].0, out),
        kAudioDevicePropertyDeviceNameCFString => {
            let Some((_, name)) = DEVICES.iter().find(|(id, _)| *id == object) else {
                return REFUSED;
            };
            let (bytes, length) = (name.as_ptr(), name.len() as CFIndex);
            let name = CFStringCreateWithBytes(null(), bytes, length, kCFStringEncodingUTF8, 0);
            give(name, out)
        }
        kAudioDevicePropertyStreamConfiguration => {
            let mut buffers = AudioBufferList::default();
            buffers.mNumberBuffers = 1;
            buffers.mBuffers[0].mNumberChannels = FORMAT.mChannelsPerFrame;
            give(buffers, out)
        }
        kAudioDevicePropertyAvailableNominalSampleRates => {
            let (mMinimum, mMaximum) = (FORMAT.mSampleRate, FORMAT.mSampleRate);
            give(AudioValueRange { mMinimum, mMaximum }, out)
        }
        kAudioDevicePropertyNominalSampleRate => give(FORMAT.mSampleRate, out),
        kAudioDevicePropertyStreamFormat => give(FORMAT, out),
        _ => REFUSED,
    }
}

#[no_mangle]
extern "C" fn AudioObjectAddPropertyListener(
    object: AudioObjectID,
    _address: *const AudioObjectPropertyAddress,
    listener: AudioObjectPropertyListenerProc,
    data: *mut c_void,
) -> OSStatus {
    state().listeners.push((object, listener, data as usize));
    0
}

#[no_mangle]
extern "C" fn AudioObjectRemovePropertyListener(
    object: AudioObjectID,
    _address: *const AudioObjectPropertyAddress,
    _listener: AudioObjectPropertyListenerProc,
    data: *mut c_void,
) -> OSStatus {
    let registered =
        |(device, _, known): &(u32, _, usize)| (*device, *known) == (object, data as usize);
    state().listeners.retain(|listener| !registered(listener));
    0
}

#[no_mangle]
extern "C" fn AudioComponentFindNext(_after: *mut c_void, _wanted: *const c_void) -> *mut c_void {
    // Any address will do: it only comes back to `AudioComponentInstanceNew`.
    (&raw const STATE).cast_mut().cast()
}

#[no_mangle]
unsafe extern "C" fn AudioComponentInstanceNew(
    _component: *mut c_void,
    unit: *mut usize,
) -> OSStatus {
    let mut state = state();
    state.last_unit += 1;
    let new = state.last_unit;
    state.units.insert(new, false);
    unit.write(new);
    0
}

#[no_mangle]
extern "C" fn AudioComponentInstanceDispose(unit: usize) -> OSStatus {
    state().units.remove(&unit);
    0
}

#[no_mangle]
extern "C" fn AudioUnitInitialize(_unit: usize) -> OSStatus {
    0
}

#[no_mangle]
extern "C" fn AudioUnitUninitialize(_unit: usize) -> OSStatus {
    0
}

#[no_mangle]
extern "C" fn AudioUnitSetProperty(
    _unit: usize,
    _property: u32,
    _scope: u32,
    _element: u32,
    _value: *const c_void,
    _size: u32,
) -> OSStatus {
    0
}

#[no_mangle]
unsafe extern "C" fn AudioUnitGetProperty(
    _unit: usize,
    property: u32,
    _scope: u32,
    _element: u32,
    out: *mut c_void,
    _size: *mut u32,
) -> OSStatus {
    match property {
        UNIT_STREAM_FORMAT => give(FORMAT, out),
        kAudioDevicePropertyBufferFrameSize => give(512u32, out),
        kAudioDevicePropertyBufferFrameSizeRange => {
            let (mMinimum, mMaximum) = (15.0, 4096.0);
            give(AudioValueRange { mMinimum, mMaximum }, out)
        }
        _ => REFUSED,
    }
}

#[no_mangle]
extern "C" fn AudioOutputUnitStart(unit: usize) -> OSStatus {
    let mut state = state();
    if state.refuse_to_start {
        return REFUSED;
    }
    state.units.insert(unit, true);
    0
}

#[no_mangle]
extern "C" fn AudioOutputUnitStop(unit: usize) -> OSStatus {
    if let Some(running) = state().units.get_mut(&unit) {
        *running = false;
    }
    0
}
