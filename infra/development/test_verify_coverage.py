"""Run with python -B infra/development/test_verify_coverage.py. No Docker or network required."""
import json
from pathlib import Path
import runpy
import tempfile
import unittest

verified_lines = runpy.run_path(str(Path(__file__).with_name("verify-coverage.py")))["verified_lines"]


class CoverageTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.files = []
        for module, count in (("Rules", 1), ("Client", 3)):
            name = f"game/{module}/Main.cs"
            src = self.root / name
            src.parent.mkdir(parents=True)
            src.write_text("x\n" * count)
            lines = [{"number": i, "covered": i == 1} for i in range(1, count + 1)]
            self.files.append({"path": name, "lines": lines})
            xml = "".join(f'<line number="{i}" hits="{int(i == 1)}"/>' for i in range(1, count + 1))
            (self.root / (module + ".cobertura.xml")).write_text(
                f'<coverage><packages><package name="{module}"><classes><class filename="/src/{name}">'
                f'<lines>{xml}</lines></class></classes></package></packages></coverage>')
        self.report = {"files": self.files, "covered": 2, "total": 4}

    def read(self):
        (self.root / "merged.json").write_text(json.dumps(self.report))
        return verified_lines(self.root, self.root)

    def test_counts_unique_lines_not_average_of_percentages(self):
        data = self.read()
        self.assertEqual((sum(data.values()), len(data)), (2, 4))

    def test_rejects_counter_inflation_missing_lines_and_duplicate_files(self):
        self.report["covered"] = 4
        with self.assertRaisesRegex(ValueError, "counters"):
            self.read()
        self.report.update(covered=2, total=3)
        self.files[1]["lines"].pop()
        with self.assertRaisesRegex(ValueError, "disagree"):
            self.read()
        self.files.append(self.files[0])
        with self.assertRaisesRegex(ValueError, "production source"):
            self.read()

    def test_missing_empty_and_mismatched_client(self):
        path = self.root / "Client.cobertura.xml"
        xml = path.read_text()
        path.unlink()
        with self.assertRaises(FileNotFoundError):
            self.read()
        for bad in ["<coverage/>", xml.replace('hits="1"', 'hits="0"'),
                    xml.replace('hits="0"', 'hits="1"'), xml.replace("Main.cs", "Hidden.cs")]:
            with self.subTest(xml=bad), self.assertRaises(ValueError):
                path.write_text(bad)
                self.read()


if __name__ == "__main__":
    unittest.main()
