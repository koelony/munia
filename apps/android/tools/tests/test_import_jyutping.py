import struct
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from import_jyutping import import_dictionaries

FIXTURE = Path(__file__).with_name("fixtures") / "example.dict.yaml"


def read_index(path):
    with path.open("rb") as stream:
        magic, size = struct.unpack(">4sI", stream.read(8))
        entries = []
        for _ in range(size):
            code_length, text_length, weight = struct.unpack(">HHi", stream.read(8))
            entries.append((stream.read(code_length).decode(), stream.read(text_length).decode(), weight))
        if stream.read():
            raise ValueError("unexpected trailing bytes")
        return magic, entries


class ImportJyutpingTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.folder = Path(self.directory.name)
        self.output = self.folder / "jyutping.mjl"
        self.preset = self.folder / "preset.txt"
        self.preset.write_text("樣乙\t1000\n", encoding="utf-8")

    def test_rime_and_tsv_merge_into_deterministic_index(self):
        tsv = self.folder / "synthetic.tsv"
        tsv.write_text("樣甲\tzaap3\t40\n樣丙\tzaap3nei5\n", encoding="utf-8")
        self.assertEqual(3, import_dictionaries([FIXTURE, tsv], self.output, preset_vocabulary=self.preset))
        expected = self.output.read_bytes()
        import_dictionaries([tsv, FIXTURE], self.output, preset_vocabulary=self.preset)
        self.assertEqual(expected, self.output.read_bytes())
        self.assertEqual((b"MJL1", [
            ("zaap3", "樣甲", 40),
            ("zaap3 nei5", "樣丙", 100),
            ("zaap3 nei5", "樣乙", 700),
        ]), read_index(self.output))

    def test_invalid_tone_reports_source_line_without_creating_output(self):
        tsv = self.folder / "invalid.tsv"
        tsv.write_text("# sample\n樣丁\tding9\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, r"invalid\.tsv:2:"):
            import_dictionaries([tsv], self.output)
        self.assertFalse(self.output.exists())

    def test_cangjie_and_explicit_quick_tag_the_scheme_and_generation(self):
        shape = self.folder / "shape.tsv"
        shape.write_text("樣甲\tABCD\t45\n", encoding="utf-8")
        self.assertEqual(1, import_dictionaries([shape], self.output, "cangjie", 5))
        self.assertEqual(b"MCL1\x05\x00", self.output.read_bytes()[:6])
        with self.assertRaisesRegex(ValueError, "1–2 ASCII"):
            import_dictionaries([shape], self.output, "quick", 5)
        shape.write_text("樣甲\tAD\t45\n", encoding="utf-8")
        self.assertEqual(1, import_dictionaries([shape], self.output, "quick", 3))
        self.assertEqual(b"MCL1\x03\x01", self.output.read_bytes()[:6])
        with self.assertRaisesRegex(ValueError, "require --generation"):
            import_dictionaries([shape], self.output, "cangjie")

    def test_relative_weight_reports_the_source_line_when_unresolved(self):
        with self.assertRaisesRegex(ValueError, r"example\.dict\.yaml:11: unresolved percentage weight 70%"):
            import_dictionaries([FIXTURE], self.output)
        self.preset.write_text("樣甲\t1000\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, r"example\.dict\.yaml:11: unresolved percentage"):
            import_dictionaries([FIXTURE], self.output, preset_vocabulary=self.preset)
        self.assertFalse(self.output.exists())

    def test_blank_rime_weight_uses_preset_weight_or_zero(self):
        table = self.folder / "blank.dict.yaml"
        table.write_text("---\ncolumns: [text, code]\n...\n樣乙\tjaap3\n樣丁\tding1\n", encoding="utf-8")
        import_dictionaries([table], self.output, preset_vocabulary=self.preset)
        self.assertEqual((b"MJL1", [("ding1", "樣丁", 0), ("jaap3", "樣乙", 1000)]),
                         read_index(self.output))
        import_dictionaries([table], self.output)
        self.assertEqual(0, read_index(self.output)[1][1][2])

    def test_misspelled_and_duplicate_columns_report_the_header_line(self):
        table = self.folder / "columns.dict.yaml"
        for columns, diagnostic in [
            ("[text, code, weigth]", "unknown column 'weigth'"),
            ("[text, code, weight, weight]", "duplicate column 'weight'"),
            ("[text, , code, weight]", "unknown column ''"),
            ("[]", "columns must include text and code"),
        ]:
            with self.subTest(columns=columns):
                table.write_text(f"---\ncolumns: {columns}\n...\n樣乙\tjaap3\t1000\n", encoding="utf-8")
                with self.assertRaisesRegex(ValueError, rf"columns\.dict\.yaml:2: invalid Rime header: {diagnostic}"):
                    import_dictionaries([table], self.output)
        self.assertFalse(self.output.exists())

    def test_valid_stem_column_does_not_shift_the_weight(self):
        table = self.folder / "stem.dict.yaml"
        table.write_text("---\ncolumns: [text, code, stem, weight]\n...\n樣乙\tjaap3\tx\t18\n", encoding="utf-8")
        import_dictionaries([table], self.output)
        self.assertEqual((b"MJL1", [("jaap3", "樣乙", 18)]), read_index(self.output))

    def test_quoted_columns_are_validated_like_bare_columns(self):
        table = self.folder / "quoted.dict.yaml"
        for key in ('"columns"', "'columns'"):
            with self.subTest(key=key):
                table.write_text(f"---\nname: test\n{key}: [text, code, weigth]\n...\n樣乙\tjaap3\t20\n",
                                 encoding="utf-8")
                with self.assertRaisesRegex(ValueError, r"quoted\.dict\.yaml:3:.*unknown column 'weigth'"):
                    import_dictionaries([table], self.output)
                table.write_text(f"---\n{key}: [code, text, weight]\n...\njaap3\t樣乙\t20\n",
                                 encoding="utf-8")
                import_dictionaries([table], self.output)
                self.assertEqual((b"MJL1", [("jaap3", "樣乙", 20)]), read_index(self.output))
        table.write_text('---\ncolumns: [text, code]\n"columns": [text, code]\n...\n', encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "duplicate columns declaration"):
            import_dictionaries([table], self.output)

    def test_rime_imports_must_be_provided_explicitly(self):
        wrapper = self.folder / "example.dict.yaml"
        wrapper.write_text("---\nimport_tables: [munia-example]\n...\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "missing local import tables munia-example"):
            import_dictionaries([wrapper], self.output)
        self.assertEqual(2, import_dictionaries([wrapper, FIXTURE], self.output, preset_vocabulary=self.preset))

    def test_each_root_uses_its_own_preset_for_the_entire_import_tree(self):
        readings = self.folder / "readings.dict.yaml"
        readings.write_text("---\nname: readings\n...\n樣乙\tjaap3\t25%\n", encoding="utf-8")
        part = self.folder / "part.dict.yaml"
        part.write_text("---\nimport_tables: [readings]\n...\n", encoding="utf-8")
        main = self.folder / "main.dict.yaml"
        main.write_text("---\nimport_tables: [part]\nuse_preset_vocabulary: true\n...\n樣乙\tzaap3\n", encoding="utf-8")
        other = self.folder / "other.dict.yaml"
        other.write_text("---\nuse_preset_vocabulary: true\n...\n樣乙\tding1\t25%\n", encoding="utf-8")
        other_preset = self.folder / "other.txt"
        other_preset.write_text("樣乙\t80\n", encoding="utf-8")
        sources = [part, other, readings, main]
        import_dictionaries(sources, self.output, preset_vocabulary={"main": self.preset, "other": other_preset})
        self.assertEqual((b"MJL1", [
            ("ding1", "樣乙", 20), ("jaap3", "樣乙", 250), ("zaap3", "樣乙", 1000),
        ]), read_index(self.output))
        with self.assertRaisesRegex(ValueError, r"other\.dict\.yaml:4: unresolved percentage"):
            import_dictionaries(sources, self.output, preset_vocabulary={"main": self.preset})

    def test_disabled_root_does_not_apply_even_an_explicit_preset_to_imported_rows(self):
        root = self.folder / "disabled.dict.yaml"
        root.write_text("---\nimport_tables: [munia-example]\nuse_preset_vocabulary: false\n...\n樣乙\tzaap3\n",
                        encoding="utf-8")
        import_dictionaries([root, FIXTURE], self.output, preset_vocabulary=self.preset)
        self.assertEqual((b"MJL1", [
            ("zaap3", "樣乙", 0), ("zaap3", "樣甲", 33), ("zaap3 nei5", "樣乙", 0),
        ]), read_index(self.output))

    def test_existing_preset_path_with_equals_is_not_mistaken_for_a_root(self):
        literal = self.folder / "weights=local.tsv"
        self.preset.rename(literal)
        importer = Path(__file__).resolve().parents[1] / "import_jyutping.py"
        for argument in (literal.name, f"munia-example={literal}"):
            with self.subTest(argument=argument):
                subprocess.run([sys.executable, "-B", importer, FIXTURE.resolve(),
                                "--out", self.output, "--preset-vocabulary", argument],
                               check=True, cwd=self.folder, capture_output=True)
                self.assertEqual(("zaap3 nei5", "樣乙", 700), read_index(self.output)[1][-1])


if __name__ == "__main__":
    unittest.main()
