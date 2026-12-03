"""Rebuild the HK conversion comparison; keep corpus text in a temporary directory."""

import csv
import json
import os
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
BASE = "77943c7a7db603615c03089b48b8a629b8bfb51b"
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


def corpus_report(exe, tmp):
    lines = [
        "## Round-trip results",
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
    for name, rows in corpora(tmp):
        golds = sorted({s.strip() for s in rows if re.search(r"[㐀-䶿一-鿿𠀀-𯿿]", s)})
        assert golds, name
        outputs = convert(exe, (("roundtrip", g) for g in golds))
        chars = sum(map(len, golds))
        for index, pipeline in enumerate(["old", "new"]):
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
        f"Run `python3 scripts/yaocc-hk/evaluate.py` from a checkout with Python 3.11+, Cargo, network access and baseline commit `{BASE[:8]}`. The runner builds the actual source from that commit and the current working tree against Munia’s locked dependency versions. Corpus downloads and the driver build are temporary. The report includes no corpus transcripts.",
        "",
        "## Curated results",
        "",
        "Original synthetic cases under Munia’s MIT licence. These are targeted checks, not a representative accuracy sample. Improved means only new matches the expected text, regressed means only old matches, both-wrong means neither matches (even if outputs agree), and same means both match. Provisional expectations contribute to the inclusive totals and are broken out separately.",
        "",
        "| Category | Cases | Improved | Regressed | Both-wrong | Same |",
        "|---|---:|---:|---:|---:|---:|",
    ]
    totals, review_counts = Counter(), Counter()
    categories, detailed, regressions, review = {}, [], [], []
    with tempfile.TemporaryDirectory() as folder:
        tmp = Path(folder)
        exe = driver(tmp)
        inputs = [
            (r["script"], json.loads(r["input_json"]) * int(r["repeat"])) for r in cases
        ]
        results = convert(exe, inputs)
        for row, (_, text), (old, new) in zip(cases, inputs, results, strict=True):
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
            if row["status"] == "needs-review":
                review_counts[verdict] += 1
                review.append(f"- {label} · {display(expected, count)} · {row['note']}")
            detailed.append(
                "| "
                + " | ".join(
                    [
                        label,
                        *[display(v, count) for v in (text, old, new, expected)],
                        verdict,
                    ]
                )
                + " |"
            )
        for name, scores in [
            *categories.items(),
            ("All", totals),
            ("Needs review (subset)", review_counts),
            ("Scored (subset)", totals - review_counts),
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
            "For newly converted HK text the fixture provisionally prefers 裏, 線 (綫 in MTR branding), 衞, 啟, 着 in Cantonese verb contexts, 為 and 峰. These are review targets, not an enforced house style. For already-Traditional input the intended behaviour is to retain the supplied variant. A bare word can still fall on the conversion side of the detector. The boundary cases exercise ties, a one-character lead in either direction, and the stray 系 correction.",
            "",
            "## Regressions",
            "",
            *(regressions or ["None."]),
            "",
            "## Needs native review",
            "",
            *review,
            "",
        ]
        lines.extend(corpus_report(exe, tmp))
    lines += [
        "## Full curated comparison",
        "",
        "| Case | Input | Old | New | Expected | Verdict |",
        "|---|---|---|---|---|---|",
        *detailed,
    ]
    (ROOT / "docs/testing/yaocc-hk-eval.md").write_text(
        "\n".join(lines) + "\n", encoding="utf-8"
    )


if __name__ == "__main__":
    main()
