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

fn sys_line(speaker: Option<usize>, start_ms: u64, text: &str) -> Line {
    Line {
        echo: false,
        speaker,
        mic: false,
        start_ms,
        end_ms: start_ms + 2000,
        text: text.into(),
    }
}

#[test]
fn offline_recluster_merges_four_drifted_clusters_back_to_two_and_recovers_ambiguous_turns() {
    let unit = |v: [f32; 5]| normalize(v.to_vec()).unwrap();
    // Speaker A spans dims 0..2 and drifted across online IDs 1 and 3 (cos = 0.60 >= 0.42).
    let a1 = unit([1.0, 0.0, 0.0, 0.0, 0.0]);
    let a2 = unit([0.60, 0.80, 0.0, 0.0, 0.0]);
    // Speaker B spans dims 2..4 and drifted across online IDs 2 and 4 (cos = 0.60 >= 0.42).
    let b1 = unit([0.0, 0.0, 1.0, 0.0, 0.0]);
    let b2 = unit([0.0, 0.0, 0.60, 0.80, 0.0]);
    // Previously unlabeled turn close to merged Speaker A centroid (cos ~ 0.49 >= 0.36, margin > 0.06).
    let a_recover = unit([0.45, 0.25, 0.05, 0.0, 0.85]);
    // Truly ambiguous turn equally between A and B (margin = 0 < 0.06) must stay None.
    let ambiguous = unit([0.50, 0.25, 0.50, 0.25, 0.0]);
    // Distant unknown turn mostly along orthogonal dim 4 (cos < 0.36 to both) must stay None.
    let unknown = unit([0.10, 0.0, 0.10, 0.0, 0.99]);

    let mut lines = vec![
        sys_line(Some(4), 1000, "B early"),
        sys_line(Some(1), 3000, "A early"),
        sys_line(Some(2), 5000, "B later"),
        sys_line(Some(3), 7000, "A drifted"),
        sys_line(None, 9000, "A recovered"),
        sys_line(None, 11000, "Ambiguous"),
        sys_line(None, 13000, "Unknown"),
        // Mic turn must remain untouched.
        Line {
            mic: true,
            speaker: Some(1),
            ..sys_line(Some(1), 15000, "User mic")
        },
    ];
    let embeddings = vec![
        Some(b2),
        Some(a1),
        Some(b1),
        Some(a2),
        Some(a_recover),
        Some(ambiguous),
        Some(unknown),
        None,
    ];

    recluster_system_turns(&mut lines, &embeddings);

    // Chronological numbering: B appeared first -> Speaker 1; A appeared second -> Speaker 2.
    assert_eq!(lines[0].speaker, Some(1));
    assert_eq!(lines[1].speaker, Some(2));
    assert_eq!(lines[2].speaker, Some(1));
    assert_eq!(lines[3].speaker, Some(2));
    assert_eq!(lines[4].speaker, Some(2));
    assert_eq!(lines[5].speaker, None);
    assert_eq!(lines[6].speaker, None);
    assert_eq!(lines[7].speaker, Some(1));
}

#[test]
fn offline_recluster_keeps_genuinely_distinct_speakers_separate() {
    let unit = |v: [f32; 3]| normalize(v.to_vec()).unwrap();
    // Pairwise cosine between (1,2) is 0.35 < 0.42; (3) is orthogonal.
    let s1 = unit([1.0, 0.0, 0.0]);
    let s2 = unit([0.35, 0.9367, 0.0]);
    let s3 = unit([0.0, 0.0, 1.0]);
    let mut lines = vec![
        sys_line(Some(1), 1000, "One"),
        sys_line(Some(2), 3000, "Two"),
        sys_line(Some(3), 5000, "Three"),
    ];
    recluster_system_turns(&mut lines, &[Some(s1), Some(s2), Some(s3)]);
    assert_eq!(
        lines.iter().map(|l| l.speaker).collect::<Vec<_>>(),
        vec![Some(1), Some(2), Some(3)]
    );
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

#[test]
fn offline_split_requires_repeated_evidence_and_respects_the_roster_limit() {
    let a = vec![1., 0., 0.];
    let b = vec![0., 1., 0.];
    let mut lines: Vec<_> = (0..4)
        .map(|i| sys_line(Some(1), i * 2000, "turn"))
        .collect();
    let repeated = [
        Some(a.clone()),
        Some(b.clone()),
        Some(a.clone()),
        Some(b.clone()),
    ];
    let mut turns = lines.clone();
    turns.push(sys_line(None, 8000, "short"));
    turns.push(Line {
        mic: true,
        ..sys_line(Some(1), 10000, "mic")
    });
    turns.push(Line {
        echo: true,
        ..sys_line(Some(7), 12000, "echo")
    });
    recluster_system_turns(&mut turns, &repeated);
    assert_eq!(
        turns.iter().map(|l| l.speaker).collect::<Vec<_>>(),
        [Some(1), Some(2), Some(1), Some(2), None, Some(1), Some(7)]
    );

    // Never turn one outlier into a new speaker, or split when both voices are similar.
    let mut outlier = repeated.clone();
    outlier[3] = Some(a);
    let mut similar = repeated.clone();
    similar[1] = normalize(vec![0.40, 0.92, 0.]);
    similar[3] = similar[1].clone();
    for samples in [outlier, similar] {
        recluster_system_turns(&mut lines, &samples);
        assert!(lines.iter().all(|l| l.speaker == Some(1)));
    }
    for id in 2..=8 {
        lines.push(sys_line(Some(id), id as u64 * 10_000, "no embedding"));
    }
    recluster_system_turns(&mut lines, &repeated);
    assert!(lines[..4].iter().all(|l| l.speaker == Some(1)));
    assert_eq!(lines.last().unwrap().speaker, Some(8));
}

#[test]
#[ignore = "requires the optional local WeSpeaker model"]
fn onnx_recovers_two_repeated_voices_given_one_wrong_live_label() {
    let mut model = Speakers::from_env().unwrap();
    let mut lines = Vec::new();
    let mut embeddings = Vec::new();
    for (id, start, gain) in [(1, 1460, 1.), (2, 1000, 1.), (1, 1500, 0.5), (2, 1050, 0.6)] {
        let audio = fixture(id);
        let pcm: Vec<_> = audio[start * MS..(start + 2800) * MS]
            .iter()
            .map(|x| x * gain)
            .collect();
        embeddings.push(Some(model.embed(&pcm).unwrap()));
        lines.push(sys_line(Some(1), lines.len() as u64 * 3000, "turn"));
    }
    recluster_system_turns(&mut lines, &embeddings);
    assert_eq!(
        lines.iter().map(|l| l.speaker).collect::<Vec<_>>(),
        [Some(1), Some(2), Some(1), Some(2)]
    );
}
