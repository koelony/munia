use super::state::*;
use super::{run, Message};
use std::cell::{Cell, RefCell};
use std::collections::BTreeMap;
use std::rc::Rc;
use std::sync::mpsc::channel;

const MAIN_MUTE: Control = Control {
    kind: ControlKind::Mute,
    channel: 0,
};
const MAIN_VOLUME: Control = Control {
    kind: ControlKind::Volume,
    channel: 0,
};

fn mute(channel: u32) -> Control {
    Control {
        kind: ControlKind::Mute,
        channel,
    }
}

fn volume(channel: u32) -> Control {
    Control {
        kind: ControlKind::Volume,
        channel,
    }
}

struct FakeControl {
    control: Control,
    value: f32,
    /// A written value the output has not applied yet, and how many pauses it still needs.
    late: Option<(f32, u32)>,
}

#[derive(Default)]
struct FakeOutput {
    connected: bool,
    controls: Vec<FakeControl>,
    read_only: bool,
    write_error: Option<Control>,
    /// Pauses before a written value reads back.
    delay: u32,
}

#[derive(Default)]
struct System {
    outputs: RefCell<BTreeMap<String, FakeOutput>>,
    defaults: RefCell<Vec<String>>,
    writes: Cell<usize>,
    watching: Cell<bool>,
    stored: RefCell<Vec<Change>>,
    stored_by_old_version: Cell<bool>,
}

/// The fake outputs and the fake crash record, shared by the test and the state it checks.
#[derive(Clone, Default)]
struct Fake(Rc<System>);

impl Fake {
    /// A connected output with two channels and these controls. The first one is the default.
    fn with(self, name: &str, controls: &[(Control, f32)]) -> Self {
        let output = FakeOutput {
            connected: true,
            controls: controls
                .iter()
                .map(|&(control, value)| FakeControl {
                    control,
                    value,
                    late: None,
                })
                .collect(),
            ..FakeOutput::default()
        };
        self.0.outputs.borrow_mut().insert(name.into(), output);
        if self.0.defaults.borrow().is_empty() {
            self.set_defaults(&[name]);
        }
        self
    }

    fn set_defaults(&self, names: &[&str]) {
        *self.0.defaults.borrow_mut() = names.iter().map(|name| name.to_string()).collect();
    }

    fn edit(&self, name: &str, edit: impl FnOnce(&mut FakeOutput)) {
        edit(self.0.outputs.borrow_mut().get_mut(name).unwrap());
    }

    /// The user changes a control in the system's sound settings.
    fn user_sets(&self, name: &str, control: Control, value: f32) {
        self.edit(name, |output| {
            let fake = output.controls.iter_mut().find(|c| c.control == control);
            fake.unwrap().value = value;
        });
    }

    fn value(&self, name: &str, control: Control) -> f32 {
        self.0.outputs.borrow()[name]
            .controls
            .iter()
            .find(|c| c.control == control)
            .unwrap()
            .value
    }

    fn has_record(&self) -> bool {
        !self.0.stored.borrow().is_empty()
    }

    fn state(&self) -> OutputMute<Fake, Fake> {
        OutputMute::new(self.clone(), self.clone())
    }

    /// A new run of the app after the last one crashed.
    fn restart(&self) -> OutputMute<Fake, Fake> {
        let mut state = self.state();
        state.load();
        state.outputs_changed();
        state
    }
}

impl Outputs for Fake {
    fn defaults(&self) -> Vec<String> {
        self.0.defaults.borrow().clone()
    }

    fn is_connected(&self, output: &str) -> bool {
        self.0.outputs.borrow()[output].connected
    }

    fn channels(&self, _output: &str) -> Vec<u32> {
        vec![1, 2]
    }

    fn read(&self, output: &str, control: Control) -> Option<f32> {
        let outputs = self.0.outputs.borrow();
        let output = outputs.get(output).filter(|output| output.connected)?;
        let fake = output.controls.iter().find(|c| c.control == control)?;
        Some(fake.value)
    }

    fn can_write(&self, output: &str, _control: Control) -> bool {
        !self.0.outputs.borrow()[output].read_only
    }

    fn write(&self, output: &str, control: Control, value: f32) -> Result<(), ControlError> {
        assert!(
            self.has_record(),
            "an output is only changed while a crash record exists"
        );
        self.0.writes.set(self.0.writes.get() + 1);
        let mut result = Ok(());
        self.edit(output, |output| {
            if output.write_error == Some(control) {
                result = Err(ControlError::Status(-50));
                return;
            }
            let fake = output.controls.iter_mut().find(|c| c.control == control);
            let fake = fake.unwrap();
            match output.delay {
                0 => (fake.value, fake.late) = (value, None),
                delay => fake.late = Some((value, delay)),
            }
        });
        result
    }

    fn watch(&mut self, _changed: Box<dyn Fn() + Send + Sync>) -> Result<(), ControlError> {
        self.0.watching.set(true);
        Ok(())
    }

    fn pause(&self) {
        for output in self.0.outputs.borrow_mut().values_mut() {
            for fake in &mut output.controls {
                match fake.late {
                    Some((value, 1)) => (fake.value, fake.late) = (value, None),
                    Some((value, left)) => fake.late = Some((value, left - 1)),
                    None => {}
                }
            }
        }
    }
}

impl Store for Fake {
    fn load(&self) -> Stored {
        if self.0.stored_by_old_version.get() {
            return Stored::DefaultMuted;
        }
        match self.0.stored.borrow().clone() {
            changed if changed.is_empty() => Stored::Nothing,
            changed => Stored::Changes(changed),
        }
    }

    fn save(&self, changed: &[Change]) {
        self.0.stored_by_old_version.set(false);
        *self.0.stored.borrow_mut() = changed.to_vec();
    }
}

#[test]
fn mutes_the_output_and_restores_it() {
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 0.0), (MAIN_VOLUME, 0.6)]);
    let mut state = fake.state();

    assert!(state.recording_started());
    assert_eq!(fake.value("a", MAIN_MUTE), 1.0);
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.6, "one control is enough");
    assert!(fake.has_record());

    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0);
    assert!(!fake.has_record());
}

#[test]
fn without_a_main_mute_every_channel_is_muted_and_restored() {
    // Channel 2 was muted before, so it stays muted.
    let fake = Fake::default().with("a", &[(mute(1), 0.0), (mute(2), 1.0), (MAIN_VOLUME, 0.5)]);
    let mut state = fake.state();

    assert!(state.recording_started());
    assert_eq!(fake.value("a", mute(1)), 1.0);
    state.recording_ended();
    assert_eq!(fake.value("a", mute(1)), 0.0);
    assert_eq!(fake.value("a", mute(2)), 1.0);
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.5);
}

#[test]
fn without_a_mute_the_volume_goes_to_zero_and_back() {
    let fake = Fake::default().with("a", &[(MAIN_VOLUME, 0.37)]);
    let mut state = fake.state();
    assert!(state.recording_started());
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.0);
    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.37);

    let fake = Fake::default().with("a", &[(volume(1), 0.4), (volume(2), 0.6)]);
    let mut state = fake.state();
    assert!(state.recording_started());
    assert_eq!(fake.value("a", volume(2)), 0.0);
    state.recording_ended();
    assert_eq!(fake.value("a", volume(1)), 0.4);
    assert_eq!(fake.value("a", volume(2)), 0.6);
}

#[test]
fn a_mute_on_only_some_channels_does_not_count() {
    let fake = Fake::default().with("a", &[(mute(1), 0.0), (MAIN_VOLUME, 0.5)]);
    let mut state = fake.state();
    assert!(state.recording_started());
    assert_eq!(fake.value("a", mute(1)), 0.0);
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.0);
}

#[test]
fn an_output_that_cannot_be_muted_is_reported_and_left_alone() {
    let fake = Fake::default().with("a", &[]);
    assert!(!fake.state().recording_started());

    let fake = Fake::default().with("a", &[(MAIN_MUTE, 0.0), (MAIN_VOLUME, 0.5)]);
    fake.edit("a", |output| output.read_only = true);
    let mut state = fake.state();
    assert!(!state.recording_started());
    state.recording_ended();
    assert_eq!(fake.0.writes.get(), 0);
    assert!(!fake.has_record());
}

#[test]
fn a_failing_control_is_undone_before_the_next_one_is_tried() {
    let fake = Fake::default().with("a", &[(mute(1), 0.0), (mute(2), 0.0), (MAIN_VOLUME, 0.5)]);
    fake.edit("a", |output| output.write_error = Some(mute(2)));
    let mut state = fake.state();

    assert!(state.recording_started());
    assert_eq!(fake.value("a", mute(1)), 0.0);
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.0);
    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.5);

    // Nothing else to try: the user is told and nothing stays behind.
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 0.0)]);
    fake.edit("a", |output| output.write_error = Some(MAIN_MUTE));
    assert!(!fake.state().recording_started());
    assert!(!fake.has_record());
}

#[test]
fn sound_the_user_muted_stays_muted() {
    for controls in [
        &[(MAIN_MUTE, 1.0), (MAIN_VOLUME, 0.5)][..],
        &[(mute(1), 1.0), (mute(2), 1.0)],
        &[(MAIN_VOLUME, 0.0)],
    ] {
        let fake = Fake::default().with("a", controls);
        let mut state = fake.state();
        assert!(state.recording_started());
        state.recording_ended();
        assert_eq!(fake.0.writes.get(), 0);
    }
}

#[test]
fn a_new_default_output_is_muted_and_both_are_restored() {
    let fake = Fake::default()
        .with("a", &[(MAIN_MUTE, 0.0)])
        .with("b", &[(MAIN_VOLUME, 0.8)]);
    let mut state = fake.state();
    state.recording_started();
    fake.set_defaults(&["b"]);
    assert!(state.outputs_changed());
    assert_eq!(fake.value("a", MAIN_MUTE), 1.0);
    assert_eq!(fake.value("b", MAIN_VOLUME), 0.0);

    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0);
    assert_eq!(fake.value("b", MAIN_VOLUME), 0.8);
    assert!(!fake.has_record());
}

#[test]
fn a_new_default_output_the_user_had_muted_stays_muted() {
    let fake = Fake::default()
        .with("a", &[(MAIN_MUTE, 0.0)])
        .with("b", &[(MAIN_MUTE, 1.0)]);
    let mut state = fake.state();
    state.recording_started();
    fake.set_defaults(&["b"]);
    state.outputs_changed();
    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0);
    assert_eq!(fake.value("b", MAIN_MUTE), 1.0);
}

#[test]
fn a_new_default_output_that_cannot_be_muted_is_reported() {
    let fake = Fake::default()
        .with("a", &[(MAIN_MUTE, 0.0)])
        .with("b", &[]);
    let mut state = fake.state();
    assert!(state.recording_started());
    fake.set_defaults(&["b"]);
    assert!(!state.outputs_changed());
}

#[test]
fn several_defaults_are_each_changed_once() {
    // Windows has a default per purpose, often the same output.
    let fake = Fake::default()
        .with("speakers", &[(MAIN_MUTE, 0.0)])
        .with("headset", &[(MAIN_MUTE, 0.0)]);
    fake.set_defaults(&["speakers", "speakers", "headset"]);
    let mut state = fake.state();
    state.recording_started();
    assert_eq!(fake.0.writes.get(), 2);
    assert_eq!(fake.value("headset", MAIN_MUTE), 1.0);
    state.recording_ended();
    assert_eq!(fake.value("speakers", MAIN_MUTE), 0.0);
    assert_eq!(fake.value("headset", MAIN_MUTE), 0.0);
}

#[test]
fn an_unplugged_output_is_restored_when_it_returns() {
    let fake = Fake::default()
        .with("headphones", &[(MAIN_MUTE, 0.0)])
        .with("speakers", &[(MAIN_MUTE, 0.0)]);
    let mut state = fake.state();
    state.recording_started();
    fake.edit("headphones", |output| output.connected = false);
    fake.set_defaults(&["speakers"]);
    state.outputs_changed();
    state.recording_ended();
    assert_eq!(fake.value("speakers", MAIN_MUTE), 0.0);
    assert!(fake.has_record(), "the headphones are still muted");

    fake.edit("headphones", |output| output.connected = true);
    state.outputs_changed();
    assert_eq!(fake.value("headphones", MAIN_MUTE), 0.0);
    assert!(!fake.has_record());
}

#[test]
fn an_output_that_returns_with_sound_is_muted_again() {
    let fake = Fake::default().with("a", &[(MAIN_VOLUME, 0.5)]);
    let mut state = fake.state();
    state.recording_started();
    fake.edit("a", |output| output.connected = false);
    fake.set_defaults(&[]);
    state.outputs_changed();
    fake.edit("a", |output| output.connected = true);
    fake.user_sets("a", MAIN_VOLUME, 0.7);
    fake.set_defaults(&["a"]);
    state.outputs_changed();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.0);
    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.7);
}

#[test]
fn a_change_by_the_user_during_the_recording_wins() {
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 0.0)]);
    let mut state = fake.state();
    state.recording_started();
    fake.user_sets("a", MAIN_MUTE, 0.0);
    state.outputs_changed();
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0, "not muted a second time");
    state.recording_ended();
    assert_eq!(fake.0.writes.get(), 1);
    assert!(!fake.has_record());

    let fake = Fake::default().with("a", &[(MAIN_VOLUME, 0.5)]);
    let mut state = fake.state();
    state.recording_started();
    fake.user_sets("a", MAIN_VOLUME, 0.2);
    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.2);

    // Muted when the recording started, then unmuted by the user.
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 1.0)]);
    let mut state = fake.state();
    state.recording_started();
    fake.user_sets("a", MAIN_MUTE, 0.0);
    state.outputs_changed();
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0);
}

#[test]
fn overlapping_recordings_restore_after_the_last_one() {
    let fake = Fake::default().with("a", &[(MAIN_VOLUME, 0.5)]);
    let mut state = fake.state();
    state.recording_started();
    state.recording_started();
    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.0);
    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.5);
}

#[test]
fn quick_recordings_keep_the_real_volume_when_the_output_reacts_late() {
    let fake = Fake::default().with("a", &[(MAIN_VOLUME, 0.5)]);
    fake.edit("a", |output| output.delay = 5);
    let mut state = fake.state();
    for _ in 0..3 {
        assert!(state.recording_started());
        assert_eq!(fake.value("a", MAIN_VOLUME), 0.0);
        state.recording_ended();
        assert_eq!(fake.value("a", MAIN_VOLUME), 0.5);
    }
}

#[test]
fn an_output_that_ignores_the_mute_is_reported_and_never_muted_late() {
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 0.0)]);
    fake.edit("a", |output| output.delay = 1000);
    assert!(!fake.state().recording_started());
    for _ in 0..2000 {
        fake.pause();
    }
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0);
}

#[test]
fn a_failed_restore_is_kept_and_tried_again() {
    let fake = Fake::default().with("a", &[(MAIN_VOLUME, 0.5)]);
    let mut state = fake.state();
    state.recording_started();
    fake.edit("a", |output| output.write_error = Some(MAIN_VOLUME));
    state.recording_ended();
    assert!(fake.has_record());

    // The next recording must not take the silent level for the user's.
    state.recording_started();
    fake.edit("a", |output| output.write_error = None);
    state.recording_ended();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.5);
    assert!(!fake.has_record());
}

#[test]
fn quitting_restores_whatever_is_still_recording() {
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 0.0)]);
    let mut state = fake.state();
    state.recording_started();
    state.recording_started();
    state.quit();
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0);
}

#[test]
fn a_crash_is_repaired_on_the_output_that_was_changed() {
    let fake = Fake::default()
        .with("a", &[(MAIN_VOLUME, 0.5)])
        .with("b", &[(MAIN_MUTE, 1.0)]);
    fake.state().recording_started();

    // The user's own mute on the output that is the default now is not touched.
    fake.set_defaults(&["b"]);
    fake.restart();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.5);
    assert_eq!(fake.value("b", MAIN_MUTE), 1.0);
    assert!(!fake.has_record());
}

#[test]
fn after_a_crash_an_output_changed_by_the_user_is_left_alone() {
    let fake = Fake::default().with("a", &[(MAIN_VOLUME, 0.5)]);
    fake.state().recording_started();
    fake.user_sets("a", MAIN_VOLUME, 0.3);
    fake.restart();
    assert_eq!(fake.value("a", MAIN_VOLUME), 0.3);
    assert!(!fake.has_record());
}

#[test]
fn a_crash_record_waits_for_a_disconnected_output() {
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 0.0)]);
    fake.state().recording_started();
    fake.edit("a", |output| output.connected = false);
    fake.set_defaults(&[]);
    let mut state = fake.restart();
    assert!(fake.has_record());
    fake.edit("a", |output| output.connected = true);
    state.outputs_changed();
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0);
}

#[test]
fn the_crash_marker_of_older_versions_unmutes_the_default_output() {
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 1.0)]);
    fake.0.stored_by_old_version.set(true);
    fake.restart();
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0);
    assert!(!fake.0.stored_by_old_version.get());

    let fake = Fake::default().with("a", &[(MAIN_VOLUME, 0.5)]);
    fake.0.stored_by_old_version.set(true);
    fake.restart();
    assert_eq!(fake.0.writes.get(), 0);
    assert!(!fake.0.stored_by_old_version.get());
}

#[test]
fn a_normal_start_leaves_a_muted_output_alone() {
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 1.0)]);
    fake.restart();
    assert_eq!(fake.0.writes.get(), 0);
}

#[test]
fn the_worker_follows_messages_and_restores_on_quit() {
    let fake = Fake::default().with("a", &[(MAIN_MUTE, 0.0)]);
    let (sender, messages) = channel();
    let (ended, wait_ended) = channel();
    let (quit, wait_quit) = channel();
    for message in [
        Message::RecordingStarted,
        Message::RecordingEnded(ended),
        Message::RecordingStarted,
        Message::OutputsChanged,
        Message::Quit(quit),
        // After quitting nothing is muted any more.
        Message::RecordingStarted,
    ] {
        sender.send(message).unwrap();
    }
    run(fake.state(), sender, messages, || panic!("it can be muted"));

    assert_eq!(fake.0.writes.get(), 4);
    assert_eq!(fake.value("a", MAIN_MUTE), 0.0);
    assert!(fake.0.watching.get());
    // Both callers stop waiting, because their senders are gone.
    assert!(wait_ended.recv().is_err());
    assert!(wait_quit.recv().is_err());
}

#[test]
fn the_worker_reports_an_output_it_cannot_mute() {
    let fake = Fake::default().with("a", &[]);
    let (sender, messages) = channel();
    let (quit, _wait) = channel();
    sender.send(Message::RecordingStarted).unwrap();
    sender.send(Message::Quit(quit)).unwrap();
    let reports = Cell::new(0);
    run(fake.state(), sender, messages, || {
        reports.set(reports.get() + 1)
    });
    assert_eq!(reports.get(), 1);
}

#[test]
fn the_crash_record_round_trips_on_disk() {
    let folder = std::env::temp_dir().join(format!("munia-mute-{}", uuid::Uuid::new_v4()));
    std::fs::create_dir(&folder).unwrap();
    let store = FileStore::new(&folder);
    assert_eq!(store.load(), Stored::Nothing);

    let changed = vec![Change {
        output: "output".into(),
        control: volume(2),
        previous: 0.37,
    }];
    store.save(&changed);
    assert_eq!(store.load(), Stored::Changes(changed));
    store.save(&[]);
    store.save(&[]);
    assert_eq!(store.load(), Stored::Nothing);

    // What Munia 1.4.0 and older wrote.
    std::fs::write(folder.join("muted-by-munia"), b"1").unwrap();
    assert_eq!(store.load(), Stored::DefaultMuted);
    std::fs::remove_dir_all(&folder).unwrap();
}
