---
name: spec-coverage
description: Generate an HTML report of every OpenSpec spec (openspec/specs/*/spec.md) with its requirements and scenarios, marking which scenarios are covered by Cucumber tests and whether they passed in the last run. Use this whenever the user asks about spec coverage, test coverage of the specs, which scenarios have (or lack) Cucumber tests, untested requirements, gaps between specs and feature files, or wants a report or overview of the specs and their tests, even if they don't say "report" or "Cucumber" explicitly.
---

# Spec coverage report

Joins two sources that know nothing about each other:

- **Specs**, read through the OpenSpec CLI (`openspec list --specs --json`, `openspec show <id> --json`), so the report always follows OpenSpec's own parser rather than a hand-rolled Markdown reader.
- **Cucumber**: the `.feature` files (which scenarios exist) and the latest Cucumber `message` NDJSON results (whether they passed).

The work is done by `scripts/spec_coverage.py` (Python 3, standard library only). Run it rather than reimplementing the join, so the matching rules stay the same every time.

## Steps

1. **Run the tests and generate the report** from the project root:

   ```bash
   ./gradlew specCoverage
   ```

   It runs the tests first (stale results make the report wrong in a way that is easy to miss), writes the report even when tests fail, and then fails if they did. A test failure is not a reason to stop: failing scenarios are what the report is for. Stop only if the build itself breaks (compilation error), and tell the user. If the user only wants to see what exists without running tests, run the script directly:

   ```bash
   python3 .claude/skills/spec-coverage/scripts/spec_coverage.py
   ```

   Defaults: features in `src/test/resources/features`, results in `build/reports/cucumber/messages.ndjson`, report written to `build/reports/spec-coverage/index.html`. The script's defaults can be overridden with `--features`, `--results`, `--out`, `--root`. Add `--json` for machine-readable totals, or `--summary FILE` (with optional `--report-url URL`; defaults `$GITHUB_STEP_SUMMARY` and `$SPEC_COVERAGE_URL`) to append a Markdown summary. CI (`.github/workflows/spec-coverage.yml`) runs `./gradlew specCoverage`, which uses that for the run summary and publishes the HTML to https://uzilan.github.io/scraper-mcp/ on every push to `main`.

2. **Open it** for the user (`open build/reports/spec-coverage/index.html` on macOS, `xdg-open` on Linux) and reply with the one-line totals the script prints, plus anything that needs action:
   - failing scenarios (name them),
   - unmatched Cucumber scenarios (listed at the bottom of the report),
   - any warning the script printed (no results, stale results).

   Don't list all the uncovered scenarios in chat; the report has them, and the "Show only gaps" toggle filters to them.

## How matching works

Tell the user this when they ask why something shows as not covered, or when writing new feature files:

- A spec scenario is covered when a `.feature` file has `Feature: <spec id>` (e.g. `Feature: namespaces`) and a `Scenario:` or `Scenario Outline:` with the **same name** as the spec's `#### Scenario:` heading.
- Names are compared case-insensitively, with runs of whitespace collapsed. Nothing fuzzier: a renamed scenario on either side becomes "not covered" plus an unmatched Cucumber scenario, which is the point of the report.
- Add the feature-level tag `@spec-<spec-id>` to link the area to its exact Cucumber results. The generator bundles Cucumber's `index.html` (beside the NDJSON results) as `cucumber.html` next to the coverage report, and only links tags present in the run.
- A Scenario Outline counts as one scenario. It passes only if every example passed.
- With retries, only the final attempt counts.
- Statuses: **passed**; **failed** (Cucumber FAILED, AMBIGUOUS, UNDEFINED or PENDING); **skipped**; **not run** (a matching scenario exists but the results file has no result for it); **not covered** (no matching scenario).

## Requirements

- The `openspec` CLI on `PATH`.
- Mermaid blocks in a spec's `Purpose` or under a requirement render when that spec is opened in the HTML report. Requirement diagrams are read from Markdown because OpenSpec's JSON omits them. The browser loads Mermaid from jsDelivr; if unavailable, the diagram source remains readable. Report generation itself does not download Mermaid.
- For pass/fail status, the Cucumber runner must write the `message` plugin output. In this repo `src/test/kotlin/scraper/CucumberTest.kt` sets `message:build/reports/cucumber/messages.ndjson`. Without it, the report still shows which scenarios exist, all as "not run".
- Feature files in English Gherkin (`Feature:`, `Scenario:`, `Scenario Outline:`, `Example:`).
