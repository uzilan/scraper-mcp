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
    def test_renders_requirement_diagram_when_openspec_json_omits_it(self):
        script = runpy.run_path(str(SCRIPT))
        requirement = {"name": "Select", "text": "Select a namespace.", "scenarios": []}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            spec = root / "openspec/specs/example/spec.md"
            spec.parent.mkdir(parents=True)
            spec.write_text(
                "## Requirements\n\n### Requirement: Select\nSelect a namespace.\n\n"
                "```mermaid\nflowchart LR\n    Caller --> Select\n```\n"
            )
            responses = iter([{"specs": [{"id": "example"}]}, {"id": "example", "requirements": [requirement]}])
            with patch.dict(script["load_specs"].__globals__, {"openspec_json": lambda *args: next(responses)}):
                specs = script["load_specs"](root)

        meta = {"generated": "", "run": None, "warnings": [], "cucumber_spec_tags": set()}
        report = script["render"](script["build"](specs, [], {}), meta)
        self.assertIn('<pre class="mermaid">flowchart LR\n    Caller --&gt; Select</pre>', report)
        self.assertIn("mermaid.esm", report)

    def test_renders_mermaid_overview_with_escaped_source_fallback(self):
        script = runpy.run_path(str(SCRIPT))
        specs = [
            {"id": "example", "overview": (
                "About `index_page`.\n\n"
                "```mermaid\nflowchart TD\n    Start --> Node[\"<tag> & text\"]\n```\n\n"
                "After the diagram."
            ), "requirements": []},
        ]
        meta = {"generated": "", "run": None, "warnings": [], "cucumber_spec_tags": set()}
        report = script["render"](script["build"](specs, [], {}), meta)

        self.assertIn('<p class="muted">About <code>index_page</code>.</p>', report)
        self.assertIn(
            '<pre class="mermaid">flowchart TD\n    Start --&gt; Node[&quot;&lt;tag&gt; &amp; text&quot;]</pre>',
            report,
        )
        self.assertIn('<p class="muted">After the diagram.</p>', report)
        self.assertNotIn("```mermaid", report)
        self.assertIn('securityLevel: "strict"', report)
        self.assertIn('matchMedia("(prefers-color-scheme: dark)")', report)
        self.assertIn('theme: darkMode ? "dark" : "default"', report)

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
                self.assertNotIn("mermaid.esm", html)
                self.assertIn("1 (100%)", html)
                self.assertEqual((output.parent / "cucumber.html").read_bytes(), cucumber_report.read_bytes())

                cucumber_report.unlink()
                script["main"]()
                self.assertNotIn("cucumber.html?query=", output.read_text())
