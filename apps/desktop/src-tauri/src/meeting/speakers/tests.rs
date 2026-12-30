use super::*;

const MS: usize = 16;

#[test]
fn separate_voices_rejoin_and_uncertain_matches_are_not_forced() {
    let mut speakers = Clusters::default();
    assert_eq!(speakers.assign(vec![1., 0., 0.]), Some(1));
    assert_eq!(speakers.assign(vec![0., 1., 0.]), Some(2));
    assert_eq!(speakers.assign(vec![1., 0., 0.]), Some(1));
    assert_eq!(speakers.assign(vec![0.36, 0., 0.933]), None);
    assert!(normalize(vec![0., 0.]).is_none());
    assert!(normalize(vec![f32::NAN]).is_none());
}

// Give each level a different unit vector so the offline tests exercise the
// actual pause detector and clustering without needing an installed model.
fn synthetic_voice(window: &[f32]) -> Option<Vec<f32>> {
    let level = window.iter().copied().find(|&x| x > 0.)?;
    let mut voice = vec![0.; 5];
    voice[(level * 10.).round() as usize - 1] = 1.;
    Some(voice)
}

fn synthetic_turns(levels: &[f32]) -> Vec<f32> {
    let mut pcm = Vec::new();
    for &level in levels {
        if !pcm.is_empty() {
            pcm.extend(std::iter::repeat_n(0., 160 * MS));
        }
        pcm.extend(std::iter::repeat_n(level, 2000 * MS));
    }
    pcm
}

#[test]
fn five_voices_and_a_repeat_partition_every_sample_including_the_tail() {
    let mut pcm = synthetic_turns(&[0.1, 0.2, 0.3, 0.4, 0.5, 0.1]);
    pcm.extend([0.01, 0.02, 0.03]);
    let cuts = split::detect(&pcm, synthetic_voice);
    assert_eq!(cuts, [2080, 4240, 6400, 8560, 10720].map(|ms| ms * MS));
    let mut clusters = Clusters::default();
    let mut labels = Vec::new();
    let mut joined = Vec::new();
    for end in cuts.into_iter().chain([pcm.len()]) {
        let turn = &pcm[joined.len()..end];
        assert!(turn.len() >= 1000 * MS);
        labels.push(clusters.assign(synthetic_voice(turn).unwrap()));
        joined.extend_from_slice(turn);
    }
    assert_eq!(joined, pcm);
    assert_eq!(labels, [1, 2, 3, 4, 5, 1].map(Some));
}

#[test]
fn pauses_need_distinct_voices_and_reliable_audio_on_both_sides() {
    let pcm = synthetic_turns(&[0.1, 0.1, 0.1]);
    assert!(split::detect(&pcm, synthetic_voice).is_empty());
    let pcm = synthetic_turns(&[0.1, 0.2]);
    assert!(split::detect(&pcm, |_| None).is_empty());
    assert!(split::detect(&pcm, |window| {
        if window[0] > 0. {
            Some(vec![1., 0.])
        } else {
            normalize(vec![0.35, 0.94])
        }
    })
    .is_empty());
    for short in [&pcm[1100 * MS..], &pcm[..3060 * MS], &pcm[..1000 * MS]] {
        assert!(split::detect(short, synthetic_voice).is_empty());
    }
    for level in [0., 0.1, f32::NAN] {
        assert!(split::detect(&vec![level; 4000 * MS], |_| panic!("no usable gap")).is_empty());
    }
}

#[test]
fn rapid_changes_have_a_bounded_transcription_cost() {
    let pcm = synthetic_turns(&[0.1, 0.2, 0.1, 0.2, 0.1, 0.2, 0.1, 0.2]);
    let cuts = split::detect(&pcm, synthetic_voice);
    assert_eq!(cuts.len(), 5);
    assert!(cuts.windows(2).all(|pair| pair[1] >= pair[0] + 1000 * MS));
}

fn fixture(id: u8) -> Vec<f32> {
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../../evals/speech/yue/audio/common-voice")
        .join(format!("sp-yue-cv-{id:03}.wav"));
    let wav = std::fs::read(path).unwrap();
    let (bytes, rate) = mvad::parse_wav_pcm16_mono(&wav).unwrap();
    mvad::pcm_le_to_int16_scale_16k(&bytes, rate)
        .iter()
        .map(|s| (*s / 32768.) as f32)
        .collect()
}

#[test]
#[ignore = "requires the optional local WeSpeaker model"]
fn onnx_turn_matches_itself() {
    let mut speakers = Speakers::from_env().unwrap();
    let pcm = fixture(1);
    for _ in 0..2 {
        let vector = speakers.embed(&pcm).unwrap();
        assert_eq!(speakers.assign(vector, false), Some(1));
    }
    let repeat = [&pcm[1460 * MS..4410 * MS], &[0.; 160 * MS]]
        .concat()
        .repeat(4);
    assert!(speakers.split(&repeat).is_empty());
}

#[test]
#[ignore = "requires the optional local WeSpeaker model"]
fn onnx_five_voices_rejoin_with_independent_numbering_per_source() {
    let mut speakers = Speakers::from_env().unwrap();
    // Speech excerpts in milliseconds from Common Voice dev clips. Repeat
    // the first at half volume, with only 160 ms between turns.
    let mut pcm = Vec::new();
    let mut pauses = Vec::new();
    for (id, start, end) in [
        (1, 1460, 4410),
        (2, 1000, 4000),
        (3, 1890, 4890),
        (14, 710, 3090),
        (15, 2240, 5240),
        (1, 1460, 4410),
    ] {
        if !pcm.is_empty() {
            pauses.push(pcm.len()..pcm.len() + 160 * MS);
            pcm.extend(std::iter::repeat_n(0., 160 * MS));
        }
        let gain = if pauses.len() == 5 { 0.5 } else { 1. };
        pcm.extend(fixture(id)[start * MS..end * MS].iter().map(|x| x * gain));
    }
    let cuts = speakers.split(&pcm);
    assert_eq!(cuts.len(), pauses.len(), "{cuts:?}");
    for (pause, cut) in pauses.iter().zip(&cuts) {
        assert!(pause.contains(cut), "{cut} outside {pause:?}");
    }
    let mut start = 0;
    let mut turns = Vec::new();
    for end in cuts.into_iter().chain([pcm.len()]) {
        turns.push(speakers.embed(&pcm[start..end]).unwrap());
        start = end;
    }
    for (mic, order) in [(false, [0, 1, 2, 3, 4, 5]), (true, [1, 0, 2, 3, 4, 5])] {
        let labels = order.map(|i: usize| speakers.assign(turns[i].clone(), mic));
        assert_eq!(&labels[..5], &[1, 2, 3, 4, 5].map(Some));
        assert_eq!(labels[5], Some(if mic { 2 } else { 1 }));
    }
}
