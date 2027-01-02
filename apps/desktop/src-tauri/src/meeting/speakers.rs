//! Optional, session-local WeSpeaker clustering. We never download a voice model
//! or keep embeddings across meetings. An unrecognised model leaves source labels intact.
use super::Line;
use crate::stt::mvad::{self, MvadGate};
use ort::{session::Session, value::TensorRef};
use sha2::{Digest, Sha256};

mod split;

const MAX_SPEAKERS: usize = 8;
const OFFLINE_MERGE_THRESHOLD: f32 = 0.42;
const OFFLINE_REASSIGN_THRESHOLD: f32 = 0.36;
const OFFLINE_REASSIGN_MARGIN: f32 = 0.06;

pub(super) struct Speakers {
    model: Session,
    // A label only has meaning together with its source.
    system: Clusters,
    microphone: Clusters,
}
#[derive(Default)]
struct Clusters(Vec<Vec<f32>>);

fn cosine(a: &[f32], b: &[f32]) -> f32 {
    // All embeddings and centroids are unit vectors.
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

fn normalize(mut v: Vec<f32>) -> Option<Vec<f32>> {
    let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt();
    if !norm.is_finite() || norm < 1e-6 {
        return None;
    }
    for x in &mut v {
        *x /= norm;
    }
    Some(v)
}

impl Clusters {
    fn assign(&mut self, v: Vec<f32>) -> Option<usize> {
        let (id, score) = self
            .0
            .iter()
            .enumerate()
            .map(|(i, c)| (i, cosine(c, &v)))
            .max_by(|a, b| a.1.total_cmp(&b.1))
            .unwrap_or((0, -1.));
        if score >= 0.45 {
            let center = &mut self.0[id];
            let next = center
                .iter()
                .zip(v)
                .map(|(a, b)| 0.8 * a + 0.2 * b)
                .collect();
            *center = normalize(next)?;
            Some(id + 1)
        } else if score < 0.30 && self.0.len() < MAX_SPEAKERS {
            self.0.push(v);
            Some(self.0.len())
        } else {
            // Ambiguous or over capacity. Never force a label.
            None
        }
    }
}

impl Speakers {
    pub fn from_env() -> Option<Self> {
        let path = std::env::var_os("MUNIA_MEETING_WESPEAKER")?;
        let file = std::fs::File::open(path).ok()?;
        if !file.metadata().ok()?.is_file() || file.metadata().ok()?.len() != 26534127 {
            return None;
        }
        use std::io::Read;
        let mut bytes = Vec::new();
        file.take(26534128).read_to_end(&mut bytes).ok()?;
        if format!("{:x}", Sha256::digest(&bytes))
            != "9fea6516d7ad6bf0a76c7689f5a49b65d330fad6dde96c91bb4435ffbfe056a1"
        {
            return None;
        }
        let model = Session::builder(MvadGate::shared_env().ok()?)
            .ok()?
            .with_intra_threads(1)
            .ok()?
            .with_inter_threads(1)
            .ok()?
            .commit_from_memory(&bytes)
            .ok()?;
        Some(Self {
            model,
            system: Clusters::default(),
            microphone: Clusters::default(),
        })
    }

    /// Internal sample offsets only. Probing either source never trains its centroids.
    pub(super) fn split(&mut self, pcm: &[f32]) -> Vec<usize> {
        split::detect(pcm, |window| self.embed(window))
    }

    pub fn embed(&mut self, pcm: &[f32]) -> Option<Vec<f32>> {
        if pcm.len() < 16_000 {
            return None;
        }
        let samples = mvad::float_pcm_to_int16_scale_16k(pcm, 16_000);
        let frames = mvad::extract_kaldi_fbank(&samples);
        let mut mean = [0.; 80];
        for frame in &frames {
            for (m, value) in mean.iter_mut().zip(frame) {
                *m += value / frames.len() as f64;
            }
        }
        let data = frames
            .iter()
            .flat_map(|frame| frame.iter().zip(mean).map(|(x, m)| (x - m) as f32))
            .collect::<Vec<_>>();
        let input =
            TensorRef::from_array_view(([1usize, frames.len(), 80], data.as_slice())).ok()?;
        let output = self.model.run(ort::inputs![input]).ok()?;
        let (_, vector) = output[0].try_extract_tensor::<f32>().ok()?;
        normalize(vector.to_vec())
    }

    pub fn assign(&mut self, v: Vec<f32>, mic: bool) -> Option<usize> {
        if mic {
            self.microphone.assign(v)
        } else {
            self.system.assign(v)
        }
    }
}

struct OfflineCluster {
    online_ids: Vec<usize>,
    members: Vec<usize>,
    centroid: Vec<f32>,
}

fn mean_centroid(embeddings: &[Option<Vec<f32>>], members: &[usize]) -> Option<Vec<f32>> {
    let mut iter = members
        .iter()
        .filter_map(|&idx| embeddings.get(idx).and_then(|e| e.as_deref()));
    let first = iter.next()?;
    let mut acc = first.to_vec();
    for v in iter {
        if v.len() == acc.len() {
            for (a, &b) in acc.iter_mut().zip(v) {
                *a += b;
            }
        }
    }
    normalize(acc)
}

/// A live centroid may have drifted from one voice into another. Start with
/// distant examples and refine two centers in a bounded number of linear passes.
/// Require repeat evidence on both sides, even from the least certain turn.
fn split_repeated_voices(
    cluster: &OfflineCluster,
    embeddings: &[Option<Vec<f32>>],
) -> Option<[OfflineCluster; 2]> {
    if cluster.members.len() < 4 {
        return None;
    }
    let voice = |i: usize| {
        embeddings
            .get(i)
            .and_then(Option::as_deref)
            .unwrap_or_default()
    };
    if cluster.members.iter().any(|&i| {
        voice(i).len() != cluster.centroid.len() || !voice(i).iter().all(|x| x.is_finite())
    }) {
        return None;
    }
    let farthest = |center: &[f32]| {
        cluster
            .members
            .iter()
            .map(|&i| voice(i))
            .min_by(|a, b| cosine(a, center).total_cmp(&cosine(b, center)))
    };
    let first = farthest(&cluster.centroid)?;
    let second = farthest(first)?;
    if cosine(first, second) >= 0.26 {
        return None;
    }
    let mut centers = [first.to_vec(), second.to_vec()];
    let mut groups = [Vec::new(), Vec::new()];
    for _ in 0..4 {
        for group in &mut groups {
            group.clear();
        }
        for &i in &cluster.members {
            let right = cosine(voice(i), &centers[1]) > cosine(voice(i), &centers[0]);
            groups[usize::from(right)].push(i);
        }
        for (group, center) in groups.iter().zip(&mut centers) {
            if group.len() < 2 {
                return None;
            }
            *center = mean_centroid(embeddings, group)?;
        }
    }
    if cosine(&centers[0], &centers[1]) >= 0.26 {
        return None;
    }
    for (side, members) in groups.iter().enumerate() {
        // Compare each turn with its peers, excluding its own contribution.
        let mut sum = vec![0.; centers[side].len()];
        for &i in members {
            for (s, x) in sum.iter_mut().zip(voice(i)) {
                *s += x;
            }
        }
        for &i in members {
            let v = voice(i);
            let peers = (cosine(v, &sum) - 1.) / (members.len() - 1) as f32;
            if peers < 0.45 || cosine(v, &centers[side]) - cosine(v, &centers[1 - side]) < 0.15 {
                return None;
            }
        }
    }
    let [a, b] = groups;
    let [left, right] = centers;
    Some([
        OfflineCluster {
            members: a,
            centroid: left,
            online_ids: Vec::new(),
        },
        OfflineCluster {
            members: b,
            centroid: right,
            online_ids: Vec::new(),
        },
    ])
}

/// Offline agglomerative re-clustering over all non-echo System-audio turn embeddings.
///
/// 1. Starts from online system speaker clusters and iteratively merges the closest pair
///    whose centroid cosine similarity is `>= 0.42`.
/// 2. Checks for two clearly distinct, recurring voices within a live group.
/// 3. Re-assigns previously unlabeled (`speaker: None`) system turns that have an embedding
///    to the closest final centroid if cosine similarity `>= 0.36` (and at least `0.06`
///    better than the second-best centroid when more than one cluster exists).
/// 4. Renumbers final system speakers `1..=K` in chronological order of first appearance.
pub(super) fn recluster_system_turns(lines: &mut [Line], embeddings: &[Option<Vec<f32>>]) {
    let mut clusters: Vec<OfflineCluster> = Vec::new();
    let mut online_to_cluster: Vec<(usize, usize)> = Vec::new();
    let mut unembedded_online_ids: Vec<usize> = Vec::new();

    for (idx, line) in lines.iter().enumerate() {
        if line.mic || line.echo {
            continue;
        }
        let Some(online_id) = line.speaker.filter(|&id| id > 0) else {
            continue;
        };
        let has_emb = embeddings
            .get(idx)
            .and_then(|e| e.as_ref())
            .is_some_and(|v| !v.is_empty());
        if !has_emb {
            if !unembedded_online_ids.contains(&online_id) {
                unembedded_online_ids.push(online_id);
            }
            continue;
        }
        if let Some(&(_, cidx)) = online_to_cluster.iter().find(|&&(id, _)| id == online_id) {
            clusters[cidx].members.push(idx);
        } else {
            let cidx = clusters.len();
            online_to_cluster.push((online_id, cidx));
            clusters.push(OfflineCluster {
                online_ids: vec![online_id],
                members: vec![idx],
                centroid: Vec::new(),
            });
        }
    }

    for cluster in &mut clusters {
        if let Some(c) = mean_centroid(embeddings, &cluster.members) {
            cluster.centroid = c;
        }
    }
    clusters.retain(|c| !c.centroid.is_empty());

    // Iteratively merge the most similar cluster pair while cosine >= OFFLINE_MERGE_THRESHOLD.
    loop {
        let mut best: Option<(usize, usize, f32)> = None;
        for i in 0..clusters.len() {
            for j in (i + 1)..clusters.len() {
                if clusters[i].centroid.len() != clusters[j].centroid.len() {
                    continue;
                }
                let sim = cosine(&clusters[i].centroid, &clusters[j].centroid);
                if sim >= OFFLINE_MERGE_THRESHOLD && best.is_none_or(|(_, _, prev)| sim > prev) {
                    best = Some((i, j, sim));
                }
            }
        }
        let Some((i, j, _)) = best else {
            break;
        };
        let removed = clusters.remove(j);
        clusters[i].online_ids.extend(removed.online_ids);
        clusters[i].members.extend(removed.members);
        if let Some(c) = mean_centroid(embeddings, &clusters[i].members) {
            clusters[i].centroid = c;
        }
    }

    // Reserve space for legacy labels without embeddings. Do not split a
    // group when we would have to guess where one of its members belongs.
    let legacy = unembedded_online_ids
        .iter()
        .filter(|id| !clusters.iter().any(|c| c.online_ids.contains(id)))
        .count();
    for idx in 0..clusters.len() {
        if clusters.len() + legacy >= MAX_SPEAKERS {
            break;
        }
        if clusters[idx]
            .online_ids
            .iter()
            .any(|id| unembedded_online_ids.contains(id))
        {
            continue;
        }
        if let Some([left, right]) = split_repeated_voices(&clusters[idx], embeddings) {
            // Don't create a second label for an already represented voice.
            if clusters.iter().enumerate().any(|(j, c)| {
                j != idx
                    && [&left, &right]
                        .iter()
                        .any(|part| cosine(&c.centroid, &part.centroid) >= OFFLINE_MERGE_THRESHOLD)
            }) {
                continue;
            }
            clusters[idx] = left;
            clusters.push(right);
        }
    }

    #[derive(Clone, Copy, PartialEq, Eq)]
    enum Group {
        Cluster(usize),
        Legacy(usize),
    }

    let mut assigned: Vec<Option<Group>> = vec![None; lines.len()];
    for (cidx, cluster) in clusters.iter().enumerate() {
        for &member in &cluster.members {
            assigned[member] = Some(Group::Cluster(cidx));
        }
    }
    for (idx, line) in lines.iter().enumerate() {
        if line.mic || line.echo || assigned[idx].is_some() {
            continue;
        }
        if let Some(online_id) = line.speaker.filter(|&id| id > 0) {
            if let Some(cidx) = clusters
                .iter()
                .position(|c| c.online_ids.contains(&online_id))
            {
                assigned[idx] = Some(Group::Cluster(cidx));
            } else {
                assigned[idx] = Some(Group::Legacy(online_id));
            }
        } else if !clusters.is_empty() {
            if let Some(emb) = embeddings.get(idx).and_then(|e| e.as_deref()) {
                let mut best: Option<(usize, f32)> = None;
                let mut second = f32::NEG_INFINITY;
                for (cidx, cluster) in clusters.iter().enumerate() {
                    if cluster.centroid.len() != emb.len() {
                        continue;
                    }
                    let sim = cosine(emb, &cluster.centroid);
                    if best.is_none_or(|(_, prev)| sim > prev) {
                        if let Some((_, prev)) = best {
                            second = second.max(prev);
                        }
                        best = Some((cidx, sim));
                    } else {
                        second = second.max(sim);
                    }
                }
                if let Some((cidx, best_sim)) = best {
                    let margin_ok =
                        clusters.len() == 1 || (best_sim - second) >= OFFLINE_REASSIGN_MARGIN;
                    if best_sim >= OFFLINE_REASSIGN_THRESHOLD && margin_ok {
                        assigned[idx] = Some(Group::Cluster(cidx));
                    }
                }
            }
        }
    }

    // Renumber final system speakers 1..=K in chronological order of first appearance.
    let mut order: Vec<Group> = Vec::new();
    for (idx, line) in lines.iter_mut().enumerate() {
        if line.mic || line.echo {
            continue;
        }
        if let Some(group) = assigned[idx] {
            let pos = order.iter().position(|&g| g == group).unwrap_or_else(|| {
                order.push(group);
                order.len() - 1
            });
            line.speaker = Some(pos + 1);
        }
    }
}

#[cfg(test)]
mod tests;
