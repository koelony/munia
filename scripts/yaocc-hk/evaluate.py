"""Rebuild the HK conversion comparison; keep corpus text in a temporary directory."""

import csv
import json
import os
import random
import re
import shutil
import subprocess
import tempfile
import tomllib
import urllib.request
import zipfile
from collections import Counter
from itertools import groupby
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
APP = ROOT / "apps/desktop/src-tauri"
MODULE = "src/stt/chinese_script.rs"
BASE = "d34eb7478e127e6acdf9c5ed3575155f5deb7f2e"
CV = "https://raw.githubusercontent.com/common-voice/common-voice/2876b61c530a15ed99d327bb4de38d6e55171033/server/data/yue/sentence-collector.txt"
HK = "https://raw.githubusercontent.com/fcbond/hkcancor/39aeadf920e0b5ca93d0ad7792c59e740e7bdd65/data/hkcancor-utf8.zip"
VERDICTS = ["improved", "regressed", "both-wrong", "same"]


def driver(tmp):
    src = tmp / "src"
    src.mkdir()
    shutil.copy(HERE / "driver.rs", src / "main.rs")
    shutil.copy(APP / MODULE, src / "current.rs")
    baseline = subprocess.check_output(
        ["git", "show", f"{BASE}:apps/desktop/src-tauri/{MODULE}"], cwd=ROOT
    )
    (src / "previous.rs").write_bytes(baseline)
    (src / "neural.rs").write_bytes(
        subprocess.check_output(
            [
                "git",
                "show",
                f"1b280bb612be93471193d2cfc4ed51e8b8cb77d4:apps/desktop/src-tauri/{MODULE}",
            ],
            cwd=ROOT,
        )
    )
    # Resolve the same dependency versions and model revision as the app.
    manifest = tomllib.loads((APP / "Cargo.toml").read_text(encoding="utf-8"))[
        "dependencies"
    ]
    deps = []
    for name in ["yaocc", "ferrous-opencc", "serde_json"]:
        spec = manifest[name]
        if isinstance(spec, dict):
            spec = (
                "{ "
                + ", ".join(f"{k} = {json.dumps(v)}" for k, v in spec.items())
                + " }"
            )
        else:
            spec = json.dumps(spec)
        deps.append(f"{name} = {spec}")
    (tmp / "Cargo.toml").write_text(
        '[package]\nname="hk-eval"\nversion="0.0.0"\nedition="2021"\n[dependencies]\n'
        + "\n".join(deps)
    )
    shutil.copy(APP / "Cargo.lock", tmp / "Cargo.lock")
    subprocess.run(
        [
            "cargo",
            "build",
            "--quiet",
            "--release",
            "--manifest-path",
            str(tmp / "Cargo.toml"),
        ],
        cwd=ROOT,
        check=True,
        env={**os.environ, "CARGO_TARGET_DIR": str(tmp / "target")},
    )
    return tmp / "target/release/hk-eval"


def convert(exe, inputs):
    stream = "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in inputs)
    data = subprocess.check_output([exe], input=stream, encoding="utf-8")
    return [json.loads(line) for line in data.split("\n") if line]


def corpora(tmp):
    cv = tmp / "cv.txt"
    urllib.request.urlretrieve(CV, cv)
    yield (
        "Common Voice yue sentence collector",
        cv.read_text(encoding="utf-8").splitlines(),
    )
    archive = tmp / "hk.zip"
    urllib.request.urlretrieve(HK, archive)
    sentences = []
    with zipfile.ZipFile(archive) as z:
        for entry in sorted(z.namelist()):
            if not re.fullmatch(r"utf8/(FC-|MC-|RC-)[^/]+", entry):
                continue
            data = z.read(entry).decode("utf-8-sig")
            for block in re.findall(r"<sent_tag>(.*?)</sent_tag>", data, re.DOTALL):
                words = [
                    line.strip().split("/", 1)[0]
                    for line in block.splitlines()
                    if "/" in line
                ]
                sentences.append("".join(words))
    yield "HKCanCor", sentences


def errors(gold, got):
    """Minimum-edit alignment. Prefer substitution, deletion, insertion in a tie."""
    while gold and got and gold[0] == got[0]:
        gold, got = gold[1:], got[1:]
    while gold and got and gold[-1] == got[-1]:
        gold, got = gold[:-1], got[:-1]
    rows = [list(range(len(got) + 1))]
    for i, a in enumerate(gold, 1):
        r = [i]
        for j, b in enumerate(got, 1):
            r.append(min(rows[-1][j - 1] + (a != b), rows[-1][j] + 1, r[-1] + 1))
        rows.append(r)
    i, j = len(gold), len(got)
    while i or j:
        if i and j and rows[i][j] == rows[i - 1][j - 1] + (gold[i - 1] != got[j - 1]):
            i, j = i - 1, j - 1
            if gold[i] != got[j]:
                yield gold[i], got[j]
        elif i and rows[i][j] == rows[i - 1][j] + 1:
            i -= 1
            yield gold[i], "∅"
        else:
            j -= 1
            yield "∅", got[j]


def corpus_halves(tmp):
    sets = {
        name: {s.strip() for s in rows if re.search(r"[㐀-䶿一-鿿𠀀-𯿿]", s)}
        for name, rows in corpora(tmp)
    }
    shared = set.intersection(*sets.values())
    rng = random.Random(20261203)

    def shuffled(values):
        values = sorted(values)
        rng.shuffle(values)
        return values

    common = shuffled(shared)
    shared_mid = len(common) // 2
    for name, rows in sets.items():
        unique = shuffled(rows - shared)
        mid = len(rows) // 2 - shared_mid
        yield (
            name,
            common[:shared_mid] + unique[:mid],
            common[shared_mid:] + unique[mid:],
        )


def tuning(exe, golds):
    counts = {}
    outputs = convert(exe, (("tune", g) for g in golds))
    for gold, (source, old, new) in zip(golds, outputs, strict=True):
        if len({len(s) for s in (gold, source, old, new)}) != 1:
            continue
        for g, c, o, n in zip(gold, source, old, new, strict=True):
            if o != n and g in (o, n):
                pair = counts.setdefault(c, [0, 0])
                pair[0 if g == n else 1] += 1
    return counts


def corpus_report(exe, tmp):
    lines = [
        "## Held-out round-trip results",
        "",
        (
            "Gold → ferrous OpenCC T2s → each complete HK pipeline. Each source is scored separately. "
            "We keep distinct stripped entries containing at least one Han character and preserve the source orthography. "
            "HKCanCor units are speaker turns (sent_tag), joining token surfaces without spaces and excluding speaker metadata. "
            "Character accuracy is 1 − Unicode code-point Levenshtein edits / gold code points. Punctuation counts. "
            "Sentence exact-match requires every code point to match. Rankings show gold → output, including insertions or deletions."
        ),
        "",
        "| Source | Pipeline | Exact / units | Exact % | Edits / characters | Character accuracy | Most frequent differences |",
        "|---|---|---:|---:|---:|---:|---|",
    ]
    evidence = {}
    for name, tune, golds in corpus_halves(tmp):
        evidence[name] = tuning(exe, tune)
        outputs = convert(exe, (("roundtrip", g) for g in golds))
        chars = sum(map(len, golds))
        for index, pipeline in enumerate(["old", "yaocc-only", "hybrid"]):
            exact = 0
            diffs = Counter()
            for gold, pair in zip(golds, outputs, strict=True):
                got = pair[index]
                if got == gold:
                    exact += 1
                else:
                    diffs.update(errors(gold, got))
            edits = sum(diffs.values())
            top = ", ".join(f"{a}→{b} ({n})" for (a, b), n in diffs.most_common(10))
            lines.append(
                f"| {name} | {pipeline} | {exact:,} / {len(golds):,} | {exact / len(golds):.2%} | {edits:,} / {chars:,} | {1 - edits / chars:.3%} | {top} |"
            )
    lines += [
        "",
        f"[Common Voice sentence text, pinned export]({CV}) · [CC0 contribution policy](https://common-voice.github.io/common-voice-docs/en/contribute/guidelines/sentences/). Upstream used Common Voice 21 yue for training and evaluation. Overlap is possible; this is a sentence collection, not a held-out speech split.",
        "",
        f"[HKCanCor data, pinned archive]({HK}) · [Luke and Wong, corpus and attribution](https://github.com/fcbond/hkcancor/tree/39aeadf920e0b5ca93d0ad7792c59e740e7bdd65) · [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Upstream names Common Voice and raptor_yue as evaluation sources. HKCanCor provides a separate conversational source; independence from all model training text is unverified.",
        "",
    ]
    lines += [
        "## Source-character selection",
        "",
        "Shuffle sorted distinct gold strings with seed 20261203. Assign shared entries to the same half in both corpora, then split each corpus’s remaining entries to obtain floor(N/2) tune rows. The other half supplies the metrics above. Count aligned positions where only one raw converter equals gold. Positive pooled net wins qualify a character. Ties stay with OpenCC. Per-source counts are yaocc wins / OpenCC wins.",
        "",
        "| Character | Common Voice tune | HKCanCor tune |",
        "|---|---:|---:|",
    ]
    cv, hk = evidence.values()
    for c in sorted(cv.keys() | hk.keys()):
        w1, l1 = cv.get(c, (0, 0))
        w2, l2 = hk.get(c, (0, 0))
        if w1 + w2 > l1 + l2:
            lines.append(f"| {c} | {w1} / {l1} | {w2} / {l2} |")
    lines += [
        "",
        "涌 has no deciding tune positions. 复 favours OpenCC (0 yaocc wins, 2 OpenCC wins), as does 坐 (0, 42). Place-name, reply and house-style rules handle their specific contexts. A small net win can reflect a single example; the independent check is the corpus-level held-out score.",
        "",
    ]
    return lines


def display(s, repeat):
    # Keep quotes around whitespace, and show literal escapes for multiline cases.
    unit, rem = divmod(len(s), repeat)
    if repeat > 1 and unit and rem == 0:
        chunks = (s[i : i + unit] for i in range(0, len(s), unit))
        parts = []
        for chunk, group in groupby(chunks):
            count = sum(1 for _ in group)
            parts.append(display(chunk, 1) + (f" × {count}" if count > 1 else ""))
        return " + ".join(parts)
    return json.dumps(s, ensure_ascii=False).replace("|", r"\|")


def main():
    with (APP / "tests/fixtures/hk_script_cases.tsv").open(encoding="utf-8") as f:
        cases = list(csv.DictReader(f, delimiter="\t", quoting=csv.QUOTE_NONE))
    lines = [
        "# Hong Kong script conversion evaluation",
        "",
        f"Run `python3 scripts/yaocc-hk/evaluate.py` from a checkout with Python 3.11+, Cargo, network access and baseline commits `{BASE[:8]}` (old) and `1b280bb6` (yaocc-only). The runner builds the actual source from that commit and the current working tree against Munia’s locked dependency versions. Corpus downloads and the driver build are temporary. The report includes no corpus transcripts.",
        "",
        "## Curated results",
        "",
        "Original synthetic cases under Munia’s MIT licence. These are targeted checks, not a representative accuracy sample. Improved means only new matches the expected text, regressed means only old matches, both-wrong means neither matches (even if outputs agree), and same means both match. The main comparison uses the hybrid. The full table also gives the yaocc-only output.",
        "",
        "| Category | Cases | Improved | Regressed | Both-wrong | Same |",
        "|---|---:|---:|---:|---:|---:|",
    ]
    totals = Counter()
    categories, detailed, regressions, misses = {}, [], [], []
    with tempfile.TemporaryDirectory() as folder:
        tmp = Path(folder)
        exe = driver(tmp)
        inputs = [
            (r["script"], json.loads(r["input_json"]) * int(r["repeat"])) for r in cases
        ]
        results = convert(exe, inputs)
        for row, (_, text), (old, neural, new) in zip(
            cases, inputs, results, strict=True
        ):
            count = int(row["repeat"])
            expected = json.loads(row["expected_json"]) * count
            verdict = {
                (True, True): "same",
                (False, True): "improved",
                (True, False): "regressed",
                (False, False): "both-wrong",
            }[old == expected, new == expected]
            totals[verdict] += 1
            categories.setdefault(row["category"], Counter())[verdict] += 1
            label = row["id"]
            if verdict == "regressed":
                regressions.append(
                    f"- {label} · {display(text, count)} → {display(new, count)} (expected {display(expected, count)})"
                )
            if new != expected:
                misses.append(
                    f"- {label} · {row['note'] or 'Inspect the full comparison.'}"
                )
            detailed.append(
                "| "
                + " | ".join(
                    [
                        label,
                        *[
                            display(v, count)
                            for v in (text, old, neural, new, expected)
                        ],
                        verdict,
                    ]
                )
                + " |"
            )
        for name, scores in [
            *categories.items(),
            ("All", totals),
        ]:
            lines.append(
                "| "
                + " | ".join(
                    map(
                        str,
                        [name, sum(scores.values()), *[scores[v] for v in VERDICTS]],
                    )
                )
                + " |"
            )
        lines += [
            "",
            "## House style",
            "",
            "| Context | Output for converted Simplified input |",
            "|---|---|",
            "| HK glyphs | 裏、衞、為、啟、峰、搵、麵、弦 |",
            "| Rail and other lines | 線 generally, 綫 in MTR line names |",
            "| Verbs | 着衫、瞓着、着緊、儘量、儘管、摺衫、摺凳 |",
            "| Compounds | 酒罈、竹籤、台北、月台、覆診、噁心、復甦、重複、標誌 |",
            "",
            "Existing Traditional spellings are preserved when the detector identifies them; mixed text can convert isolated Simplified characters. Shared bare characters have no reliable input-script label. The existing Cantonese reply and copula corrections still apply. If any converter changes the code-point length the full OpenCC output wins.",
            "",
            "## Regressions",
            "",
            *(regressions or ["None."]),
            "",
            "## Remaining curated mismatches",
            "",
            *misses,
            "",
        ]
        lines.extend(corpus_report(exe, tmp))
    lines += [
        "## Full curated comparison",
        "",
        "| Case | Input | Old | Yaocc-only | Hybrid | Expected | Verdict |",
        "|---|---|---|---|---|---|---|",
        *detailed,
    ]
    (ROOT / "docs/testing/yaocc-hk-eval.md").write_text(
        "\n".join(lines) + "\n", encoding="utf-8"
    )


if __name__ == "__main__":
    main()
