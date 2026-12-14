//! Offline Rust vs Python parity and CPU latency verifier for FireRedAed mVAD.
//!
//! Usage:
//!   cargo run --release --example mvad_parity -- <reference.json>

use std::env;
use std::fs;
use std::time::Instant;

use munia_lib::stt::mvad::{
    evaluate_mvad_dictation_100ms, extract_kaldi_fbank, parse_wav_pcm16_mono,
    pcm_le_to_int16_scale_16k, MvadGate, NUM_MEL_BINS,
};
use serde::Deserialize;

#[derive(Deserialize)]
struct ParityRecord {
    group: String,
    dataset: String,
    seg: String,
    category: String,
    wav_path: String,
    seconds: f64,
    n_frames: usize,
    jsonl_int8_decision: bool,
    jsonl_pt_decision: bool,
    py_int8_decision: bool,
    fbank_f64_path: String,
    probs_f32_path: String,
}

fn read_f64_le_file(path: &str) -> Vec<f64> {
    let bytes = fs::read(path).unwrap_or_else(|e| panic!("failed to read {path}: {e}"));
    assert_eq!(bytes.len() % 8, 0);
    bytes
        .chunks_exact(8)
        .map(|b| f64::from_le_bytes(b.try_into().unwrap()))
        .collect()
}

fn read_f32_le_file(path: &str) -> Vec<f32> {
    let bytes = fs::read(path).unwrap_or_else(|e| panic!("failed to read {path}: {e}"));
    assert_eq!(bytes.len() % 4, 0);
    bytes
        .chunks_exact(4)
        .map(|b| f32::from_le_bytes(b.try_into().unwrap()))
        .collect()
}

#[derive(Default)]
struct GroupStats {
    total: usize,
    agree_py_int8: usize,
    agree_jsonl_int8: usize,
    agree_jsonl_pt: usize,
    fbank_max_abs_diff: f64,
    fbank_abs_diff_sum: f64,
    fbank_elems: usize,
    prob_max_abs_diff: f32,
    prob_abs_diff_sum: f64,
    prob_elems: usize,
    total_audio_sec: f64,
    total_fbank_ms: f64,
    total_ort_ms: f64,
    total_e2e_ms: f64,
}

fn main() {
    let args: Vec<String> = env::args().collect();
    let Some(ref_path) = args.get(1).map(String::as_str) else {
        eprintln!("Usage: {} <reference.json>", args[0]);
        std::process::exit(2);
    };
    let raw = fs::read_to_string(ref_path)
        .unwrap_or_else(|e| panic!("failed to read parity ref {ref_path}: {e}"));
    let records: Vec<ParityRecord> =
        serde_json::from_str(&raw).expect("failed to parse parity ref json");

    let mut gate = MvadGate::load_embedded().expect("failed to load embedded FireRedAed ONNX");

    // Warmup ORT session (3 iterations on 1s zero PCM) before timing.
    let warmup_pcm = vec![0u8; 16_000 * 2];
    for _ in 0..3 {
        let _ = gate.evaluate_pcm_le(&warmup_pcm, 16_000).unwrap();
    }

    let mut groups: std::collections::BTreeMap<String, GroupStats> =
        std::collections::BTreeMap::new();

    for rec in &records {
        let wav = fs::read(&rec.wav_path)
            .unwrap_or_else(|e| panic!("failed to read {}: {e}", rec.wav_path));
        let (pcm, sr) = parse_wav_pcm16_mono(&wav)
            .unwrap_or_else(|e| panic!("failed to parse {}: {e}", rec.wav_path));

        let t_start = Instant::now();
        let samples = pcm_le_to_int16_scale_16k(&pcm, sr);
        let fb = extract_kaldi_fbank(&samples);
        let fbank_ms = t_start.elapsed().as_secs_f64() * 1000.0;

        let t_ort = Instant::now();
        let probs = gate.infer_probs(&fb).expect("mVAD inference failed");
        let ort_ms = t_ort.elapsed().as_secs_f64() * 1000.0;

        let decision = evaluate_mvad_dictation_100ms(&probs);
        let e2e_ms = t_start.elapsed().as_secs_f64() * 1000.0;

        assert_eq!(
            fb.len(),
            rec.n_frames,
            "frame count mismatch for {}",
            rec.seg
        );

        let py_fb = read_f64_le_file(&rec.fbank_f64_path);
        assert_eq!(py_fb.len(), fb.len() * NUM_MEL_BINS);
        let mut clip_fb_max = 0.0f64;
        let mut clip_fb_sum = 0.0f64;
        for (t, frame) in fb.iter().enumerate() {
            for (d, &val) in frame.iter().enumerate() {
                let diff = (val - py_fb[t * NUM_MEL_BINS + d]).abs();
                clip_fb_max = clip_fb_max.max(diff);
                clip_fb_sum += diff;
            }
        }

        let py_pr = read_f32_le_file(&rec.probs_f32_path);
        assert_eq!(py_pr.len(), probs.len() * 3);
        let mut clip_pr_max = 0.0f32;
        let mut clip_pr_sum = 0.0f64;
        for (t, p) in probs.iter().enumerate() {
            for c in 0..3 {
                let diff = (p[c] - py_pr[t * 3 + c]).abs();
                clip_pr_max = clip_pr_max.max(diff);
                clip_pr_sum += f64::from(diff);
            }
        }

        let agree_py = decision.has_speech == rec.py_int8_decision;
        let agree_jsonl_int8 = decision.has_speech == rec.jsonl_int8_decision;
        let agree_jsonl_pt = decision.has_speech == rec.jsonl_pt_decision;

        println!(
            "{:<24} {:<16} {:<28} {:5.2}s frames={:4} rust={:<5} py={:<5} fb_max={:.3e} pr_max={:.3e} e2e={:6.2}ms",
            rec.group,
            rec.dataset,
            rec.seg,
            rec.seconds,
            rec.n_frames,
            decision.has_speech,
            rec.py_int8_decision,
            clip_fb_max,
            clip_pr_max,
            e2e_ms,
        );

        let st = groups.entry(rec.group.clone()).or_default();
        st.total += 1;
        if agree_py {
            st.agree_py_int8 += 1;
        }
        if agree_jsonl_int8 {
            st.agree_jsonl_int8 += 1;
        }
        if agree_jsonl_pt {
            st.agree_jsonl_pt += 1;
        }
        st.fbank_max_abs_diff = st.fbank_max_abs_diff.max(clip_fb_max);
        st.fbank_abs_diff_sum += clip_fb_sum;
        st.fbank_elems += py_fb.len();
        st.prob_max_abs_diff = st.prob_max_abs_diff.max(clip_pr_max);
        st.prob_abs_diff_sum += clip_pr_sum;
        st.prob_elems += py_pr.len();
        st.total_audio_sec += rec.seconds;
        st.total_fbank_ms += fbank_ms;
        st.total_ort_ms += ort_ms;
        st.total_e2e_ms += e2e_ms;
        let _ = &rec.category;
    }

    println!("\n=== SUMMARY ===");
    for (group, st) in &groups {
        let pct_py = 100.0 * st.agree_py_int8 as f64 / st.total as f64;
        let pct_jsonl = 100.0 * st.agree_jsonl_int8 as f64 / st.total as f64;
        let pct_pt = 100.0 * st.agree_jsonl_pt as f64 / st.total as f64;
        let fb_mean = st.fbank_abs_diff_sum / st.fbank_elems as f64;
        let pr_mean = st.prob_abs_diff_sum / st.prob_elems as f64;
        let ms_per_sec_e2e = st.total_e2e_ms / st.total_audio_sec;
        let ms_per_sec_fbank = st.total_fbank_ms / st.total_audio_sec;
        let ms_per_sec_ort = st.total_ort_ms / st.total_audio_sec;
        println!("Group: {group} (N={})", st.total);
        println!(
            "  Decision agreement: py_int8={}/{} ({:.2}%), jsonl_int8={}/{} ({:.2}%), jsonl_pt={}/{} ({:.2}%)",
            st.agree_py_int8, st.total, pct_py,
            st.agree_jsonl_int8, st.total, pct_jsonl,
            st.agree_jsonl_pt, st.total, pct_pt,
        );
        println!(
            "  Kaldi Fbank diff:   max_abs_diff={:.6e}, mean_abs_diff={:.6e}",
            st.fbank_max_abs_diff, fb_mean
        );
        println!(
            "  ONNX Probs diff:    max_abs_diff={:.6e}, mean_abs_diff={:.6e}",
            st.prob_max_abs_diff, pr_mean
        );
        println!(
            "  CPU Latency (1T):   audio={:.2}s, total_e2e={:.2}ms => {:.3} ms/s audio (fbank={:.3} ms/s, ort={:.3} ms/s, RTF={:.6})",
            st.total_audio_sec,
            st.total_e2e_ms,
            ms_per_sec_e2e,
            ms_per_sec_fbank,
            ms_per_sec_ort,
            ms_per_sec_e2e / 1000.0
        );
        assert!(
            pct_py >= 99.0 && pct_jsonl >= 99.0,
            "Parity agreement below 99% for {group}!"
        );
    }
}
