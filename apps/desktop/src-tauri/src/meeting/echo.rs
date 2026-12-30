//! Mark likely speaker bleed without deleting either track. Recognition can
//! finish in either order, so a late system turn can reclassify a mic turn.
use super::Line;

pub(super) fn insert(lines: &mut Vec<Line>, mut incoming: Line) {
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
    let normalize = |text: &str| {
        text.chars()
            .filter(|c| c.is_alphanumeric())
            .flat_map(char::to_lowercase)
            .take(513)
            .collect::<Vec<_>>()
    };
    let a = normalize(&mic.text);
    let b = normalize(&system.text);
    let n = a.len().min(b.len());
    // Bound the edit-distance work even for an unexpectedly large ASR reply.
    if n < 8 || a.len().max(b.len()) > 512 {
        return false;
    }
    if a == b {
        return true;
    }
    let numbers = |s: &[char]| {
        s.iter()
            .copied()
            .filter(|c| c.is_numeric() || "零一二三四五六七八九十百千萬兩".contains(*c))
            .collect::<Vec<_>>()
    };
    if n < 20 || a.len().abs_diff(b.len()) > n / 5 || numbers(&a) != numbers(&b) {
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
