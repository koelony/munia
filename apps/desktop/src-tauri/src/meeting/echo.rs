//! Mark likely speaker bleed without deleting either track. Recognition can
//! finish in either order, so a late system turn can reclassify a mic turn.
use super::Line;

pub(super) fn insert(lines: &mut Vec<Line>, mut incoming: Line) -> usize {
    let start = incoming.start_ms;
    let first = lines.partition_point(|l| l.start_ms.saturating_add(650) < start);
    for other in lines[first..]
        .iter_mut()
        .take_while(|l| l.start_ms <= start + 650)
    {
        if other.mic == incoming.mic {
            continue;
        }
        let (mic, system) = if incoming.mic {
            (&mut incoming, &*other)
        } else {
            (other, &incoming)
        };
        if !mic.echo && likely_echo(mic, system) {
            mic.echo = true;
        }
    }
    let idx = lines.partition_point(|l| (l.start_ms, l.end_ms) <= (start, incoming.end_ms));
    lines.insert(idx, incoming);
    idx
}

// The two detectors can disagree about where one sentence ends. Compare
// adjacent groups as well as individual turns once both streams are drained.
pub(super) fn finish(lines: &mut [Line]) {
    let indices = |mic| {
        lines
            .iter()
            .enumerate()
            .filter_map(|(i, l)| (l.mic == mic).then_some(i))
            .collect::<Vec<_>>()
    };
    let system = indices(false);
    let mic = indices(true);
    for (pos, &i) in mic.iter().enumerate() {
        let start = lines[i].start_ms;
        let first = system.partition_point(|&j| lines[j].start_ms + 650 < start);
        'candidate: for (offset, &j) in system[first..].iter().enumerate() {
            if lines[j].start_ms > start + 650 {
                break;
            }
            let sources = &system[first + offset..];
            for m in 1..=4.min(mic.len() - pos) {
                let inputs = &mic[pos..pos + m];
                if inputs.iter().any(|&k| lines[k].echo) {
                    break;
                }
                for s in 1..=4.min(sources.len()) {
                    let outputs = &sources[..s];
                    if m + s == 2
                        || lines[inputs[m - 1]]
                            .end_ms
                            .abs_diff(lines[outputs[s - 1]].end_ms)
                            > 650
                    {
                        continue;
                    }
                    let Some(a) = joined(lines, inputs) else {
                        continue;
                    };
                    let Some(b) = joined(lines, outputs) else {
                        continue;
                    };
                    // Require each mic fragment to have matching words in the
                    // reference, so a short local interjection isn't swallowed.
                    let reference = normalized(&b.text);
                    if likely_echo(&a, &b)
                        && inputs.iter().all(|&k| {
                            let part = normalized(&lines[k].text);
                            !part.is_empty() && reference.windows(part.len()).any(|w| w == part)
                        })
                    {
                        for &k in inputs {
                            lines[k].echo = true;
                        }
                        break 'candidate;
                    }
                }
            }
        }
    }
    // A voice heard only as speaker bleed must not create a gap in the roster.
    let mut ids = Vec::new();
    for line in lines.iter_mut().filter(|l| l.mic && !l.echo) {
        if let Some(id) = line.speaker {
            let index = ids.iter().position(|&old| old == id).unwrap_or_else(|| {
                ids.push(id);
                ids.len() - 1
            });
            line.speaker = Some(index + 1);
        }
    }
}

fn joined(lines: &[Line], indices: &[usize]) -> Option<Line> {
    let mut line = lines[indices[0]].clone();
    for &i in &indices[1..] {
        let next = &lines[i];
        if next.start_ms > line.end_ms + 900 || line.text.len() + next.text.len() > 2048 {
            return None;
        }
        line.text.push(' ');
        line.text.push_str(&next.text);
        line.end_ms = next.end_ms;
    }
    Some(line)
}

fn normalized(text: &str) -> Vec<char> {
    text.chars()
        .filter(|c| c.is_alphanumeric())
        .flat_map(char::to_lowercase)
        .take(513)
        .collect()
}

fn is_cjk(c: char) -> bool {
    crate::stt::chinese_script::is_han(c) || matches!(c as u32, 0x3040..=0x30ff | 0xac00..=0xd7af)
}

fn effective_len(chars: &[char]) -> usize {
    chars.iter().map(|&c| if is_cjk(c) { 2 } else { 1 }).sum()
}

fn likely_echo(mic: &Line, system: &Line) -> bool {
    let overlap = mic
        .end_ms
        .min(system.end_ms)
        .saturating_sub(mic.start_ms.max(system.start_ms));
    let longest = (mic.end_ms - mic.start_ms).max(system.end_ms - system.start_ms);
    if overlap * 5 < longest * 4 || mic.end_ms.abs_diff(system.end_ms) > 650 {
        return false;
    }
    let a = normalized(&mic.text);
    let b = normalized(&system.text);
    let eff = effective_len(&a).min(effective_len(&b));
    // Bound the edit-distance work even for an unexpectedly large ASR reply.
    // Script-aware effective length: CJK ideographs count as 2 units so 3+ CJK
    // character exact echoes are caught while 2-char backchannels stay intact.
    if eff < 6 || a.len().max(b.len()) > 512 {
        return false;
    }
    if a == b {
        return true;
    }
    let n = a.len().min(b.len());
    let numbers = |s: &[char]| {
        s.iter()
            .copied()
            .filter(|c| c.is_numeric() || "零一二三四五六七八九十百千萬兩".contains(*c))
            .collect::<Vec<_>>()
    };
    if eff < 16 || a.len().abs_diff(b.len()) > n / 5 || numbers(&a) != numbers(&b) {
        return false;
    }
    // Preserve changes of intent even when the rest of a long sentence matches.
    let markers = |s: &str| {
        let lower = s.to_lowercase().replace('’', "'");
        let chinese = ["唔", "冇", "無", "不", "没", "沒", "未", "別", "别"]
            .map(|word| lower.matches(word).count());
        let english = lower
            .split(|c: char| !c.is_ascii_alphabetic() && c != '\'')
            .filter(|w| matches!(*w, "no" | "not" | "never") || w.ends_with("n't"))
            .count();
        (chinese, english)
    };
    if markers(&mic.text) != markers(&system.text) {
        return false;
    }
    let mut row: Vec<_> = (0..=b.len()).collect();
    for (i, x) in a.iter().enumerate() {
        let mut prev = row[0];
        row[0] = i + 1;
        for (j, y) in b.iter().enumerate() {
            let next = (prev + usize::from(x != y)).min(1 + row[j].min(row[j + 1]));
            prev = row[j + 1];
            row[j + 1] = next;
        }
    }
    row[b.len()] <= n / 5
}

#[cfg(test)]
mod tests {
    use super::*;
    fn turn(mic: bool, start_ms: u64, text: &str) -> Line {
        Line {
            mic,
            start_ms,
            end_ms: start_ms + 5000,
            speaker: (!mic).then_some(1),
            text: text.into(),
            echo: false,
        }
    }
    #[test]
    fn finish_handles_different_cuts_on_either_source_and_keeps_replies() {
        for split_mic in [true, false] {
            let mut first = turn(split_mic, 0, "Please open");
            first.end_ms = 2400;
            let mut second = turn(split_mic, 2500, "the window");
            second.end_ms = 5000;
            let mut lines = vec![
                first,
                turn(!split_mic, 0, "Please open the window."),
                second,
                turn(true, 5200, "Okay"),
            ];
            finish(&mut lines);
            assert!(lines[..3].iter().all(|l| l.echo == l.mic));
            assert!(!lines[3].echo);
            lines[2].text = "I have a question".into();
            for line in &mut lines {
                line.echo = false;
            }
            finish(&mut lines);
            assert!(!lines.iter().any(|l| l.echo));
        }
    }
    #[test]
    fn either_arrival_order_keeps_original_speaker_and_recoverable_echo() {
        for mic_first in [true, false] {
            let mut lines = Vec::new();
            for mic in [mic_first, !mic_first] {
                insert(
                    &mut lines,
                    if mic {
                        turn(
                            true,
                            18200,
                            "你將今日嘅 workshop slides 放上去 shared drive now。",
                        )
                    } else {
                        turn(
                            false,
                            18000,
                            "即係將今日嘅 workshop slides 放上去 shared drive 啊",
                        )
                    },
                );
            }
            assert_eq!(lines.len(), 2);
            assert_eq!(lines[0].speaker, Some(1));
            assert!(!lines[0].echo);
            assert!(lines[1].echo);
            let prompt = super::super::session::transcript(&lines);
            assert!(prompt.contains("Speaker 1"));
            assert!(!prompt.contains("now"));
        }
    }
    #[test]
    fn catches_short_cantonese_echoes_while_preserving_two_char_backchannels() {
        for (a, b) in [
            ("佢覺得係夏天喎", "佢覺得係夏天喎。"),
            ("我明白", "我明白"),
            ("我哋聽日三點開會呀", "我哋聽日三點開會喎"),
        ] {
            assert!(
                likely_echo(&turn(true, 0, a), &turn(false, 0, b)),
                "expected echo for {a:?} vs {b:?}"
            );
        }
        for (a, b) in [
            ("收到", "收到"),
            ("好啊", "好啊"),
            ("係呀", "係呀"),
            ("佢覺得係夏天喎", "佢覺得唔係夏天喎"),
            ("我哋聽日三點開會呀", "我哋聽日四點開會呀"),
        ] {
            assert!(
                !likely_echo(&turn(true, 0, a), &turn(false, 0, b)),
                "expected non-echo for {a:?} vs {b:?}"
            );
        }
    }

    #[test]
    fn preserve_replies_different_numbers_and_separate_turns() {
        for (a, b) in [
            ("收到", "收到"),
            (
                "Please review the final plan on Monday",
                "Please do not review the final plan on Monday",
            ),
            (
                "我哋今日一齊去會議室開個會講下下星期6點安排",
                "我哋今日一齊去會議室開個會講下下星期7點安排",
            ),
            ("Let's discuss the budget", "Please share your screen"),
        ] {
            assert!(!likely_echo(&turn(true, 0, a), &turn(false, 0, b)));
        }
        let mut lines = Vec::new();
        for (mic, time) in [(true, 0), (true, 50), (false, 1600)] {
            insert(&mut lines, turn(mic, time, "Please share your screen"));
        }
        assert!(lines.iter().all(|l| !l.echo));
    }
}
