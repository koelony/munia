#!/usr/bin/env python3
"""Generate invented keyboard entries for an offline Android scale benchmark."""

import argparse
from pathlib import Path
from random import Random
import shutil
from string import ascii_lowercase
from time import perf_counter
from unicodedata import name

from import_jyutping import import_dictionaries

# The spellings are constructed from onsets and rimes. Their text and tones are random.
ONSETS = ("b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "ng", "h", "gw", "kw", "w", "z", "c", "s", "j")
RIMES = ("aa", "aai", "aan", "aang", "aau", "aam", "at", "am", "ang", "ai", "au", "e", "eng",
         "ei", "eu", "i", "in", "ing", "iu", "ip", "it", "o", "oi", "on", "ong", "ou", "ok",
         "u", "un", "ung", "uk", "ut", "oe", "eoi", "eon", "yu", "yun")
FREQUENT = ("ngo", "dei", "m", "hou", "hai", "goi", "sik", "zou", "nei", "ge", "heoi", "si",
            "gong", "hoeng", "tin", "ming", "do", "ze", "jan", "sang", "gam", "gaan")


def characters():
    return [chr(point) for low, high in [(0x3400, 0x4DBF), (0x4E00, 0x9FFF), (0x20000, 0x2A6DF)]
            for point in range(low, high + 1) if name(chr(point), "").startswith("CJK UNIFIED IDEOGRAPH")]


def initial(syllable):
    return syllable[:2] if syllable.startswith(("ng", "gw", "kw")) else syllable[0]


def write_rows(path, entries):
    with path.open("w", encoding="utf-8") as stream:
        stream.write("# SYNTHETIC BENCHMARK. Random text-code assignments, never an input dictionary.\n")
        for text, code, weight in sorted(entries):
            stream.write(f"{text}\t{code}\t{weight}\n")


def generate(root, seed):
    root.mkdir(parents=True, exist_ok=True)
    rng = Random(seed)
    han = characters()
    syllables = tuple(dict.fromkeys((*FREQUENT, *RIMES, *(on + rime for on in ONSETS for rime in RIMES))))

    def reading():
        pool = FREQUENT if rng.random() < .45 else syllables
        return rng.choice(pool) + str(rng.randint(1, 6))

    singles = {}
    while len(singles) < 120_000:
        singles[(rng.choice(han), reading())] = rng.randint(1, 9999)
    phrases = {}
    queries = {size: [] for size in range(1, 7)}
    queries[1] = rng.sample(list(singles), 64)
    while len(phrases) < 80_000:
        size = len(phrases) % 5 + 2
        phrase = ("".join(rng.choices(han, k=size)), " ".join(reading() for _ in range(size)))
        phrases[phrase] = rng.randint(1, 9999)
        if len(queries[size]) < 256:
            queries[size].append(phrase)

    shapes = {}
    while len(shapes) < 30_000:
        size = rng.choices((1, 2, 3, 4, 5), (1, 4, 20, 35, 40))[0]
        code = "".join(rng.choices(ascii_lowercase, k=size))
        shapes[(rng.choice(han), code)] = rng.randint(1, 9999)

    raw = root / "raw"
    raw.mkdir(exist_ok=True)
    for filename, table in (("characters.tsv", singles), ("phrases.tsv", phrases), ("cangjie.tsv", shapes)):
        write_rows(raw / filename, ((text, code, weight) for (text, code), weight in table.items()))

    bundle = root / "bundle"
    tests = root / "test-assets"
    tests.mkdir(exist_ok=True)
    for filename, sources, scheme, generation in (
        ("jyutping.mjl", ["characters.tsv", "phrases.tsv"], "jyutping", None),
        ("cangjie5.mcl", ["cangjie.tsv"], "cangjie", 5),
    ):
        t0 = perf_counter()
        count = import_dictionaries([raw / source for source in sources], bundle / filename, scheme, generation)
        print(f"{filename}: {count:,} entries, {(perf_counter() - t0) * 1000:.1f} ms, "
              f"{(bundle / filename).stat().st_size:,} bytes")
        shutil.copyfile(bundle / filename, tests / filename)

    with (tests / "queries.tsv").open("w", encoding="utf-8") as stream:
        for size, sample in queries.items():
            for _, code in rng.sample(sample, 64):
                parts = code.split()
                for mode, keys in (("toneless", "".join(s[:-1] for s in parts)), ("tonal", "".join(parts)),
                                   ("initials", "".join(map(initial, parts)))):
                    stream.write(f"{mode}\t{size}\t{keys}\n")
        for size in range(1, 6):
            matching = [code for _, code in shapes if len(code) == size]
            for code in rng.sample(matching, 32):
                stream.write(f"shape\t{size}\t{code}\n")
                quick = code[0] + code[-1] if len(code) > 1 else code
                stream.write(f"quick\t{len(quick)}\t{quick}\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True, help="scratch output directory")
    parser.add_argument("--seed", type=int, default=1205)
    args = parser.parse_args()
    generate(args.out, args.seed)
