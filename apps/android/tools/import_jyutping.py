#!/usr/bin/env python3
"""Build a local Munia typing index from explicitly supplied dictionaries."""

import argparse
from dataclasses import dataclass
from decimal import Decimal
from pathlib import Path
import re
import struct
import tempfile

DEFAULT_OUTPUT = Path(__file__).resolve().parents[1] / "app/local-jyutping/jyutping.mjl"
SYLLABLE = re.compile(r"[a-z]{1,7}[1-6]")
WEIGHT = re.compile(r"[0-9]+(?:\.[0-9]+)?%?")
RIME_COLUMNS = {"text", "code", "weight", "stem"}
MAX_ENTRIES = 2_000_000


def header_key(line):
    key, separator, _ = line.partition(":")
    if not separator or not key or key[0].isspace():
        return None
    key = key.rstrip()
    return key[1:-1] if len(key) >= 2 and key[0] in "\"'" and key[0] == key[-1] else key


def header_field(header, name):
    matches = [(index, line.partition(":")[2].partition("#")[0].strip())
               for index, line in enumerate(header) if header_key(line) == name]
    if len(matches) > 1:
        raise ValueError(f"duplicate {name} declaration")
    return matches[0] if matches else None


def header_list(header, name):
    field = header_field(header, name)
    if field is None:
        return None
    index, value = field
    if value.startswith("[") and value.endswith("]"):
        body = value[1:-1].strip().removesuffix(",")
        return [entry.strip().strip("\"'") for entry in body.split(",")] if body else []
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


def read_preset_vocabulary(path):
    weights = {}
    with path.open(encoding="utf-8-sig") as source:
        for line_number, line in enumerate(source, start=1):
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            text, _, weight = line.partition("\t")
            text, weight = text.strip(), weight.strip() or "0"
            if not text or not WEIGHT.fullmatch(weight) or weight.endswith("%"):
                raise ValueError(f"{path}:{line_number}: expected text and an absolute preset weight")
            if text in weights:
                raise ValueError(f"{path}:{line_number}: duplicate preset vocabulary entry")
            weights[text] = Decimal(weight)
    return weights


def entry_weight(value, text, preset, rime):
    if not value:
        return (preset or {}).get(text, Decimal(0)) if rime else Decimal(100)
    if not WEIGHT.fullmatch(value):
        raise ValueError("expected a nonnegative numeric weight")
    if value.endswith("%"):
        if preset is None:
            return Decimal(0)  # The dictionary explicitly disables the preset base.
        if text not in preset:
            raise ValueError(f"unresolved percentage weight {value}; supply its weight with --preset-vocabulary")
        return preset[text] * (Decimal(value[:-1]) / 100)
    return Decimal(value)


@dataclass
class Dictionary:
    path: Path
    name: str
    imports: list[str]
    preset_enabled: bool
    columns: list[str]
    lines: list[str]
    body_start: int


def read_dictionary(path):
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

    def header_error(name, exc):
        index = next((i for i, line in enumerate(header) if header_key(line) == name), 0)
        return ValueError(f"{path}:{first + 2 + index}: invalid Rime header: {exc}")

    try:
        columns = header_list(header, "columns")
        if columns is None:
            columns = ["text", "code", "weight"]
        for index, column in enumerate(columns):
            if column not in RIME_COLUMNS:
                raise ValueError(f"unknown column {column!r}")
            if column in columns[:index]:
                raise ValueError(f"duplicate column {column!r}")
        if not {"text", "code"} <= set(columns):
            raise ValueError("columns must include text and code")
    except ValueError as exc:
        raise header_error("columns", exc) from exc
    try:
        imports = header_list(header, "import_tables") or []
    except ValueError as exc:
        raise header_error("import_tables", exc) from exc
    try:
        preset = header_field(header, "use_preset_vocabulary")
        if preset is not None and preset[1].strip("\"'").lower() not in ("true", "false"):
            raise ValueError("use_preset_vocabulary must be true or false")
    except ValueError as exc:
        raise header_error("use_preset_vocabulary", exc) from exc
    try:
        name_field = header_field(header, "name")
    except ValueError as exc:
        raise header_error("name", exc) from exc

    filename = path.name.removesuffix(".dict.yaml").removesuffix(".tsv")
    name = name_field[1].strip("\"'") if name_field else filename
    preset_enabled = preset is None or preset[1].strip("\"'").lower() == "true"
    return Dictionary(path, name, imports, preset_enabled, columns, lines, start)


def read_entries(dictionary, scheme, preset):
    columns = dictionary.columns
    text_col = columns.index("text")
    code_col = columns.index("code")
    weight_col = columns.index("weight") if "weight" in columns else None
    start = dictionary.body_start
    for index in range(start, len(dictionary.lines)):
        line = dictionary.lines[index]
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        fields = line.split("\t")
        try:
            text = fields[text_col].strip()
            code = normalize_code(fields[code_col], scheme)
            if not text:
                raise ValueError("expected nonempty text")
            weight_text = fields[weight_col].strip() if weight_col is not None and weight_col < len(fields) else ""
            weight = entry_weight(weight_text, text, preset, rime=start > 0)
            if not weight.is_finite() or weight > 2_147_483_647 or max(len(code.encode()), len(text.encode())) > 65535:
                raise ValueError("entry exceeds the index limits")
            yield code, text, int(weight)
        except (ArithmeticError, IndexError, ValueError) as exc:
            raise ValueError(f"{dictionary.path}:{index + 1}: {exc}") from exc


def import_tree(root, dictionaries):
    visiting = set()
    seen = set()

    def walk(table):
        if table.name in visiting:
            raise ValueError(f"{table.path}: circular import_tables dependency")
        if table.name in seen:
            return
        visiting.add(table.name)
        yield table
        for name in table.imports:
            yield from walk(dictionaries[name])
        visiting.remove(table.name)
        seen.add(table.name)

    yield from walk(root)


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


def import_dictionaries(sources, output, scheme="jyutping", generation=None, preset_vocabulary=None):
    if scheme not in ("jyutping", "cangjie", "quick"):
        raise ValueError("unsupported input scheme")
    if scheme == "jyutping" and generation is not None:
        raise ValueError("Jyutping has no table generation")
    if scheme != "jyutping" and generation not in (3, 5):
        raise ValueError("Cangjie and Quick require --generation 3 or 5")
    dictionaries = {}
    for source in sources:
        table = read_dictionary(source)
        if table.name in dictionaries:
            raise ValueError(f"{source}: duplicate dictionary name {table.name!r}")
        dictionaries[table.name] = table
    imported = set()
    for table in dictionaries.values():
        missing = set(table.imports) - dictionaries.keys()
        if missing:
            raise ValueError(f"{table.path}: missing local import tables {', '.join(sorted(missing))}")
        imported.update(table.imports)
    roots = dictionaries.keys() - imported
    preset_paths = preset_vocabulary if isinstance(preset_vocabulary, dict) else {None: preset_vocabulary}
    for name in preset_paths:
        if name is not None and name not in roots:
            raise ValueError(f"unknown preset vocabulary dictionary root {name!r}")
    loaded_presets = {}
    merged = {}
    seen = set()
    for name in sorted(roots):
        root = dictionaries[name]
        preset_path = preset_paths.get(name, preset_paths.get(None))
        preset = None if not root.preset_enabled else {}
        if root.preset_enabled and preset_path is not None:
            if preset_path not in loaded_presets:
                loaded_presets[preset_path] = read_preset_vocabulary(preset_path)
            preset = loaded_presets[preset_path]
        for table in import_tree(root, dictionaries):
            seen.add(table.name)
            for code, text, weight in read_entries(table, scheme, preset):
                key = (code, text)
                merged[key] = max(merged.get(key, 0), weight)
    if unseen := dictionaries.keys() - seen:
        raise ValueError(f"circular import_tables dependency: {', '.join(sorted(unseen))}")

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
    parser.add_argument("--preset-vocabulary", action="append", default=[], metavar="[ROOT=]PATH",
                        help="local text/weight file, optionally scoped to a Rime dictionary root")
    parser.add_argument("-o", "--output", "--out", type=Path)
    args = parser.parse_args()
    try:
        output = args.output
        if output is None:
            output = DEFAULT_OUTPUT if args.scheme == "jyutping" else (
                DEFAULT_OUTPUT.parent.parent / "local-shape" / f"{args.scheme}{args.generation}.mcl"
            )
        presets = {}
        for argument in args.preset_vocabulary:
            name, separator, path = argument.partition("=")
            scoped = bool(separator) and not Path(argument).exists()
            root = name if scoped else None
            if root in presets or scoped and (not name or not path):
                raise ValueError(f"invalid or duplicate --preset-vocabulary scope: {argument}")
            presets[root] = Path(path if scoped else argument)
        count = import_dictionaries(args.sources, output, args.scheme, args.generation, presets)
    except (OSError, ValueError) as exc:
        parser.exit(1, f"{exc}\n")
    print(f"Wrote {count} entries to {output}")


if __name__ == "__main__":
    main()
