import contextlib
import io
import runpy
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


SCRIPT = Path(__file__).resolve().parents[1] / ".claude/skills/spec-coverage/scripts/spec_coverage.py"


class SpecCoverageTest(unittest.TestCase):
    def test_links_only_areas_with_tests_to_the_bundled_report(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            features = root / "src/test/resources/features"
            features.mkdir(parents=True)
            (features / "example.feature").write_text("@spec-example\nFeature: example\n  Scenario: Works\n")
            cucumber_report = root / "build/reports/cucumber/index.html"
            cucumber_report.parent.mkdir(parents=True)
            cucumber_report.write_text("<html>Cucumber results</html>")
            (cucumber_report.parent / "messages.ndjson").write_text(
                '{"gherkinDocument":{"uri":"example.feature","feature":{"name":"example",'
                '"tags":[{"name":"@spec-example"}]}}}\n'
            )
            output = root / "build/reports/spec-coverage/index.html"
            script = runpy.run_path(str(SCRIPT))
            specs = [
                {"id": "example", "overview": "", "requirements": [
                    {"name": "Example", "text": "", "scenarios": [{"name": "Works", "text": ""}]},
                ]},
                {"id": "untested", "overview": "", "requirements": []},
            ]
            with patch.object(sys, "argv", [str(SCRIPT), "--root", str(root)]), \
                    patch.dict(script["main"].__globals__, {"load_specs": lambda _: specs}), \
                    contextlib.redirect_stdout(io.StringIO()):
                script["main"]()
                html = output.read_text()
                self.assertIn('href="cucumber.html?query=%40spec-example" aria-label="Cucumber results">🥒</a>', html)
                self.assertNotIn("%40spec-untested", html)
                self.assertIn("1 (100%)", html)
                self.assertEqual((output.parent / "cucumber.html").read_bytes(), cucumber_report.read_bytes())

                cucumber_report.unlink()
                script["main"]()
                self.assertNotIn("cucumber.html?query=", output.read_text())
