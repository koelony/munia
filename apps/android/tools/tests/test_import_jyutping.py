import struct
from pathlib import Path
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

    def test_rime_and_tsv_merge_into_deterministic_index(self):
        tsv = self.folder / "synthetic.tsv"
        tsv.write_text("樣甲\tzaap3\t40\n樣丙\tzaap3nei5\n", encoding="utf-8")
        self.assertEqual(3, import_dictionaries([FIXTURE, tsv], self.output))
        expected = self.output.read_bytes()
        import_dictionaries([tsv, FIXTURE], self.output)
        self.assertEqual(expected, self.output.read_bytes())
        self.assertEqual((b"MJL1", [
            ("zaap3", "樣甲", 40),
            ("zaap3 nei5", "樣丙", 100),
            ("zaap3 nei5", "樣乙", 70),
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

    def test_rime_imports_must_be_provided_explicitly(self):
        wrapper = self.folder / "example.dict.yaml"
        wrapper.write_text("---\nimport_tables: [munia-example]\n...\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "missing local import tables munia-example"):
            import_dictionaries([wrapper], self.output)
        self.assertEqual(2, import_dictionaries([wrapper, FIXTURE], self.output))


if __name__ == "__main__":
    unittest.main()
