#!/usr/bin/env python3
"""Build a local Munia typing index from explicitly supplied dictionaries."""

import argparse
from decimal import Decimal
from pathlib import Path
import re
import struct
import tempfile

DEFAULT_OUTPUT = Path(__file__).resolve().parents[1] / "app/local-jyutping/jyutping.mjl"
SYLLABLE = re.compile(r"[a-z]{1,7}[1-6]")
WEIGHT = re.compile(r"[0-9]+(?:\.[0-9]+)?%?")
MAX_ENTRIES = 2_000_000


def header_list(header, name):
    for index, line in enumerate(header):
        key, separator, value = line.partition(":")
        if key != name or not separator:
            continue
        value = value.partition("#")[0].strip()
        if value.startswith("[") and value.endswith("]"):
            return [entry.strip().strip("\"'") for entry in value[1:-1].split(",") if entry.strip()]
        if not value:
            result = []
            for item in header[index + 1:]:
                item = item.partition("#")[0].strip()
                if not item:
                    continue
                if not item.startswith("- "):
                    break
                result.append(item[2:].strip().strip("\"'"))
            return result
        raise ValueError(f"unsupported {name} declaration")
    return []


def read_dictionary(path, scheme):
    lines = path.read_text(encoding="utf-8-sig").splitlines()
    header = []
    start = 0
    first = next((i for i, line in enumerate(lines) if line.strip() and not line.lstrip().startswith("#")), None)
    if first is not None and lines[first].strip() == "---":
        end = next((i for i in range(first + 1, len(lines)) if lines[i].strip() == "..."), None)
        if end is None:
            raise ValueError(f"{path}: Rime header must end with ...")
        header = lines[first + 1:end]
        start = end + 1

    try:
        columns = header_list(header, "columns") or ["text", "code", "weight"]
        text_col = columns.index("text")
        code_col = columns.index("code")
        weight_col = columns.index("weight") if "weight" in columns else None
        imports = header_list(header, "import_tables")
    except ValueError as exc:
        raise ValueError(f"{path}: invalid Rime header: {exc}") from exc

    name = path.name.removesuffix(".dict.yaml").removesuffix(".tsv")
    for line in header:
        key, separator, value = line.partition(":")
        if key == "name" and separator:
            name = value.partition("#")[0].strip().strip("\"'")
            break
    entries = []
    for line_number, line in enumerate(lines[start:], start=start + 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        fields = line.split("\t")
        try:
            text = fields[text_col].strip()
            code = normalize_code(fields[code_col], scheme)
            if not text:
                raise ValueError("expected nonempty text")
            weight_text = fields[weight_col].strip() if weight_col is not None and weight_col < len(fields) else ""
            if weight_text and not WEIGHT.fullmatch(weight_text):
                raise ValueError("expected a nonnegative numeric weight")
            weight = int(Decimal(weight_text.rstrip("%"))) if weight_text else 100
            if weight > 2_147_483_647 or max(len(code.encode()), len(text.encode())) > 65535:
                raise ValueError("entry exceeds the index limits")
            entries.append((code, text, weight))
        except (IndexError, ValueError) as exc:
            raise ValueError(f"{path}:{line_number}: {exc}") from exc
    return name, imports, entries


def normalize_code(code, scheme):
    if scheme == "jyutping":
        compact = "".join(code.lower().split())
        syllables = SYLLABLE.findall(compact)
        if syllables and "".join(syllables) == compact:
            return " ".join(syllables)
        raise ValueError("expected tone-marked Jyutping syllables")
    code = code.strip().lower()
    length = 2 if scheme == "quick" else 5
    if not re.fullmatch(rf"[a-z]{{1,{length}}}", code):
        raise ValueError(f"expected 1–{length} ASCII radical codes")
    return code


def import_dictionaries(sources, output, scheme="jyutping", generation=None):
    if scheme not in ("jyutping", "cangjie", "quick"):
        raise ValueError("unsupported input scheme")
    if scheme == "jyutping" and generation is not None:
        raise ValueError("Jyutping has no table generation")
    if scheme != "jyutping" and generation not in (3, 5):
        raise ValueError("Cangjie and Quick require --generation 3 or 5")
    dictionaries = [read_dictionary(path, scheme) for path in sources]
    supplied = {name for name, _, _ in dictionaries}
    merged = {}
    for source, (_, imports, entries) in zip(sources, dictionaries):
        missing = set(imports) - supplied
        if missing:
            raise ValueError(f"{source}: missing local import tables {', '.join(sorted(missing))}")
        for code, text, weight in entries:
            key = (code, text)
            merged[key] = max(merged.get(key, 0), weight)

    if not 0 < len(merged) <= MAX_ENTRIES:
        raise ValueError("index entry count outside the supported range")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as stream:
        temporary = Path(stream.name)
        try:
            if scheme == "jyutping":
                stream.write(b"MJL1")
            else:
                stream.write(struct.pack(">4sBB", b"MCL1", generation, int(scheme == "quick")))
            stream.write(struct.pack(">I", len(merged)))
            for (code, text), weight in sorted(merged.items()):
                code_bytes, text_bytes = code.encode(), text.encode()
                stream.write(struct.pack(">HHi", len(code_bytes), len(text_bytes), weight))
                stream.write(code_bytes)
                stream.write(text_bytes)
            stream.close()
            temporary.replace(output)
        finally:
            temporary.unlink(missing_ok=True)
    return len(merged)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sources", nargs="+", type=Path, help="local Rime dictionaries or TSV files")
    parser.add_argument("--scheme", choices=("jyutping", "cangjie", "quick"), default="jyutping")
    parser.add_argument("--generation", type=int, choices=(3, 5))
    parser.add_argument("-o", "--output", "--out", type=Path)
    args = parser.parse_args()
    try:
        output = args.output
        if output is None:
            output = DEFAULT_OUTPUT if args.scheme == "jyutping" else (
                DEFAULT_OUTPUT.parent.parent / "local-shape" / f"{args.scheme}{args.generation}.mcl"
            )
        count = import_dictionaries(args.sources, output, args.scheme, args.generation)
    except (OSError, ValueError) as exc:
        parser.exit(1, f"{exc}\n")
    print(f"Wrote {count} entries to {output}")


if __name__ == "__main__":
    main()
