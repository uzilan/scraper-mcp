#!/usr/bin/env python3
"""Generate an HTML report of OpenSpec specs and their Cucumber coverage.

Specs come from the OpenSpec CLI (`openspec list --specs --json`, `openspec show <id> --json`),
so the report follows OpenSpec's own parser. Cucumber scenarios come from the .feature files,
and pass/fail status from a Cucumber `message` (NDJSON) results file when one exists.

Matching: a spec scenario is covered by a Cucumber scenario when the Feature name equals the
spec id and the Scenario name equals the spec scenario name (case-insensitive, whitespace
collapsed). A Scenario Outline counts once; it passes only if every example passed.

Usage: spec_coverage.py [--root DIR] [--features DIR] [--results FILE] [--out FILE] [--json]
                        [--summary FILE] [--report-url URL]
"""
from __future__ import annotations

import argparse
import html
import json
import os
import re
import shutil
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode

FEATURE_RE = re.compile(r"^\s*Feature:\s*(.+?)\s*$")
SCENARIO_RE = re.compile(r"^\s*(?:Scenario Outline|Scenario Template|Scenario|Example):\s*(.+?)\s*$")

# Cucumber step statuses, worst first. A scenario's status is its worst step status.
SEVERITY = ["FAILED", "AMBIGUOUS", "UNDEFINED", "PENDING", "UNKNOWN", "SKIPPED", "PASSED"]
CATEGORY = {
    "PASSED": "pass",
    "FAILED": "fail", "AMBIGUOUS": "fail", "UNDEFINED": "fail", "PENDING": "fail",
    "SKIPPED": "skip", "UNKNOWN": "skip",
}


def key(s: str) -> str:
    return " ".join(s.split()).casefold()


def worst(statuses) -> str:
    present = [s for s in statuses if s in SEVERITY]
    return min(present, key=SEVERITY.index) if present else "UNKNOWN"


# ---------- specs ----------

def openspec_json(root: Path, *args: str):
    exe = shutil.which("openspec")
    if not exe:
        sys.exit("spec_coverage: the openspec CLI is not on PATH.")
    r = subprocess.run([exe, *args, "--json"], cwd=root, capture_output=True, text=True)
    try:
        return json.loads(r.stdout)
    except json.JSONDecodeError:
        sys.exit(f"spec_coverage: `openspec {' '.join(args)} --json` failed:\n{r.stderr or r.stdout}")


def load_specs(root: Path) -> list[dict]:
    listing = openspec_json(root, "list", "--specs")
    specs = []
    for entry in listing.get("specs", []):
        spec = openspec_json(root, "show", entry["id"], "--type", "spec", "--no-interactive")
        spec_path = root / "openspec" / "specs" / spec["id"] / "spec.md"
        diagrams = load_requirement_diagrams(spec_path)
        specs.append({
            "id": spec["id"],
            "overview": spec.get("overview", ""),
            "requirements": [
                {
                    "name": r["name"],
                    "text": r.get("text", ""),
                    "diagrams": diagrams.get(r["name"], []),
                    "scenarios": [{"name": s["name"], "text": s.get("rawText", "")} for s in r.get("scenarios", [])],
                }
                for r in spec.get("requirements", [])
            ],
        })
    return specs


def load_requirement_diagrams(path: Path) -> dict[str, list[str]]:
    if not path.is_file():
        return {}
    diagrams = {}
    requirement = None
    sections = re.compile(
        r"^### Requirement:[ \t]*(?P<name>[^\n]+)|^##[ \t]+[^\n]+|"
        r"^```(?P<language>[^\n]*)\n(?P<source>.*?)^```[ \t]*$",
        re.MULTILINE | re.DOTALL,
    )
    for match in sections.finditer(path.read_text(encoding="utf-8")):
        language = match["language"]
        if language is None:
            name = match["name"]
            requirement = name.strip() if name else None
        elif requirement is not None and language.strip() == "mermaid":
            diagrams.setdefault(requirement, []).append(match["source"].strip())
    return diagrams


# ---------- features ----------

def load_features(features_dir: Path, root: Path) -> list[dict]:
    """Every Cucumber scenario: feature name, scenario name, file and line."""
    found = []
    if not features_dir.is_dir():
        return found
    for path in sorted(features_dir.rglob("*.feature")):
        feature = None
        for n, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if m := FEATURE_RE.match(line):
                feature = m.group(1)
            elif (m := SCENARIO_RE.match(line)) and feature is not None:
                found.append({"feature": feature, "name": m.group(1), "file": rel(path, root), "line": n})
    return found


def rel(path: Path, root: Path) -> str:
    try:
        return str(path.resolve().relative_to(root.resolve()))
    except ValueError:
        return str(path)


# ---------- results ----------

def load_results(results: Path) -> tuple[dict, str | None, set[str]]:
    """Scenario statuses, run time, and spec tags present in the run."""
    if not results.is_file():
        return {}, None, set()
    docs, pickles, cases, started, steps, finished_attempts = {}, {}, {}, {}, {}, set()
    spec_tags = set()
    run_time = None
    for line in results.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        msg = json.loads(line)
        if "gherkinDocument" in msg:
            d = msg["gherkinDocument"]
            if d.get("feature"):
                feature = d["feature"]
                docs[d["uri"]] = feature["name"]
                spec_tag = f"@spec-{key(feature['name'])}"
                if any(tag["name"] == spec_tag for tag in feature.get("tags", [])):
                    spec_tags.add(spec_tag)
        elif "pickle" in msg:
            p = msg["pickle"]
            pickles[p["id"]] = (p["uri"], p["name"])
        elif "testCase" in msg:
            cases[msg["testCase"]["id"]] = msg["testCase"]["pickleId"]
        elif "testCaseStarted" in msg:
            s = msg["testCaseStarted"]
            started[s["id"]] = s["testCaseId"]
        elif "testStepFinished" in msg:
            s = msg["testStepFinished"]
            steps.setdefault(s["testCaseStartedId"], []).append(s["testStepResult"]["status"])
        elif "testCaseFinished" in msg:
            f = msg["testCaseFinished"]
            if not f.get("willBeRetried"):
                finished_attempts.add(f["testCaseStartedId"])
        elif "testRunStarted" in msg:
            ts = msg["testRunStarted"]["timestamp"]["seconds"]
            run_time = datetime.fromtimestamp(ts, timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M")
    out: dict = {}
    for started_id, case_id in started.items():
        if started_id not in finished_attempts:
            continue  # a retried attempt; the final one is counted instead
        uri, name = pickles[cases[case_id]]
        feature = docs.get(uri)
        if feature is None:
            continue
        out.setdefault((key(feature), key(name)), []).append(worst(steps.get(started_id, [])))
    return out, run_time, spec_tags


# ---------- join ----------

def build(specs, features, results) -> dict:
    by_key = {}
    for f in features:
        by_key.setdefault((key(f["feature"]), key(f["name"])), f)
    used = set()
    totals = {"scenarios": 0, "covered": 0, "pass": 0, "fail": 0, "skip": 0, "notrun": 0, "missing": 0}
    for spec in specs:
        st = dict.fromkeys(totals, 0)
        for req in spec["requirements"]:
            for sc in req["scenarios"]:
                k = (key(spec["id"]), key(sc["name"]))
                feature = by_key.get(k)
                if feature is None:
                    sc["status"], sc["detail"] = "missing", "no Cucumber scenario"
                else:
                    used.add(k)
                    sc["feature"] = feature
                    runs = results.get(k)
                    if runs is None:
                        sc["status"], sc["detail"] = "notrun", "no result in the last run"
                    else:
                        status = worst(runs)
                        sc["status"] = CATEGORY.get(status, "skip")
                        sc["detail"] = status.lower() + (f" ({len(runs)} examples)" if len(runs) > 1 else "")
                st["scenarios"] += 1
                st[sc["status"]] += 1
                st["covered"] += sc["status"] != "missing"
            req["covered"] = sum(s["status"] != "missing" for s in req["scenarios"])
        spec["stats"] = st
        for k2 in totals:
            totals[k2] += st[k2]
    orphans = [f for f in features if (key(f["feature"]), key(f["name"])) not in used]
    spec_ids = {key(s["id"]) for s in specs}
    for o in orphans:
        o["why"] = "no spec scenario with this name" if key(o["feature"]) in spec_ids else "feature name matches no spec"
    return {"specs": specs, "totals": totals, "orphans": orphans}


# ---------- html ----------

LABEL = {"pass": "passed", "fail": "failed", "skip": "skipped", "notrun": "not run", "missing": "not covered"}
MERMAID_FENCE = re.compile(r"^```mermaid[ \t]*\n(.*?)^```[ \t]*$", re.MULTILINE | re.DOTALL)

MERMAID_SCRIPT = """<script type="module">
const diagrams = document.querySelectorAll("pre.mermaid");
const renderer = import("https://cdn.jsdelivr.net/npm/mermaid@12.4.1/dist/mermaid.esm.min.mjs")
    .then(({default: mermaid}) => {
        const darkMode = window.matchMedia("(prefers-color-scheme: dark)").matches;
        mermaid.initialize({
            startOnLoad: false,
            securityLevel: "strict",
            theme: darkMode ? "dark" : "default",
        });
        return mermaid;
    }).catch(() => null);
diagrams.forEach((diagram, index) => {
    const spec = diagram.closest("details.spec");
    const renderDiagram = async () => {
        if (!spec.open) return;
        spec.removeEventListener("toggle", renderDiagram);
        const mermaid = await renderer;
        if (!mermaid) return;
        try {
            const {svg} = await mermaid.render(`spec-diagram-${index}`, diagram.textContent);
            const rendered = document.createElement("div");
            rendered.className = "spec-diagram";
            rendered.innerHTML = svg;
            diagram.replaceWith(rendered);
        } catch (error) {
            console.warn("Could not render spec diagram", error);
        }
    };
    spec.addEventListener("toggle", renderDiagram);
    renderDiagram();
});
</script>"""

CSS = """
:root{--bg:#fbfbfa;--fg:#1d1d1f;--muted:#6b6b70;--line:#e4e4e2;--card:#fff;
--pass:#1f7a4d;--pass-bg:#e3f3ea;--fail:#b3261e;--fail-bg:#fbe7e5;--skip:#8a6100;--skip-bg:#fbf1d8;
--notrun:#4a5568;--notrun-bg:#eceef1;--missing:#6b6b70;--missing-bg:transparent}
@media (prefers-color-scheme:dark){:root{--bg:#141416;--fg:#ececee;--muted:#9a9aa2;--line:#2c2c31;--card:#1c1c20;
--pass:#6fd49e;--pass-bg:#173326;--fail:#ff8a80;--fail-bg:#3a1b19;--skip:#f0c060;--skip-bg:#33290f;
--notrun:#b4bcc8;--notrun-bg:#262a31;--missing:#9a9aa2}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);
font:15px/1.5 system-ui,-apple-system,"Segoe UI",sans-serif}
main{max-width:1000px;margin:0 auto;padding:32px 20px 64px}
h1{font-size:24px;margin:0 0 4px}h2{font-size:18px;margin:0}h3{font-size:15px;margin:0}
.muted{color:var(--muted)}code{font:13px ui-monospace,SFMono-Regular,Menlo,monospace}
.warn{border:1px solid var(--skip);background:var(--skip-bg);color:var(--fg);border-radius:8px;padding:8px 12px;margin:16px 0}
.tiles{display:grid;grid-template-columns:repeat(auto-fit,minmax(130px,1fr));gap:12px;margin:24px 0}
.tile{background:var(--card);border:1px solid var(--line);border-radius:10px;padding:12px 14px}
.tile b{display:block;font-size:26px;font-variant-numeric:tabular-nums}
.bar{display:flex;height:8px;border-radius:4px;overflow:hidden;background:var(--line);min-width:120px}
.bar span{display:block;height:100%}
.bar .pass{background:var(--pass)}.bar .fail{background:var(--fail)}.bar .skip{background:var(--skip)}.bar .notrun{background:var(--notrun)}
table{width:100%;border-collapse:collapse;font-variant-numeric:tabular-nums}
th,td{text-align:left;padding:8px 10px;border-bottom:1px solid var(--line);vertical-align:middle}
th{font-weight:600;color:var(--muted);font-size:13px}.n{text-align:right}
a{color:inherit}.toolbar{display:flex;gap:16px;align-items:center;margin:32px 0 12px}
details.spec{background:var(--card);border:1px solid var(--line);border-radius:10px;margin:12px 0}
details.spec>summary{cursor:pointer;padding:14px 16px;display:flex;gap:16px;align-items:center;list-style:none}
details.spec>summary::-webkit-details-marker{display:none}
details.spec>summary .grow{flex:1}.body{padding:0 16px 12px}
pre.mermaid,.spec-diagram{overflow-x:auto;margin:12px 0}
.req{border-top:1px solid var(--line);padding:12px 0}.req p{margin:4px 0 8px;color:var(--muted);font-size:14px}
.sc{display:grid;grid-template-columns:110px 1fr;gap:10px;padding:5px 0;align-items:start}
.sc .where{font-size:12px;color:var(--muted)}
.badge{display:inline-block;font-size:12px;font-weight:600;padding:1px 8px;border-radius:999px;border:1px solid currentColor;white-space:nowrap}
.badge.pass{color:var(--pass);background:var(--pass-bg)}.badge.fail{color:var(--fail);background:var(--fail-bg)}
.badge.skip{color:var(--skip);background:var(--skip-bg)}.badge.notrun{color:var(--notrun);background:var(--notrun-bg)}
.badge.missing{color:var(--missing);border-style:dashed}
body.gaps .sc.pass{display:none}body.gaps .req.complete{display:none}body.gaps details.spec.complete{display:none}
"""


def esc(s) -> str:
    return html.escape(str(s), quote=True)


def prose(s) -> str:
    """Escaped text with Markdown `code` spans rendered as <code>."""
    return re.sub(r"`([^`]+)`", r"<code>\1</code>", esc(s))


def render_overview(overview: str) -> str:
    parts = []
    for index, block in enumerate(MERMAID_FENCE.split(overview)):
        if index % 2:
            parts.append(f'<pre class="mermaid">{esc(block.strip())}</pre>')
        elif block.strip():
            parts.append(f'<p class="muted">{prose(block.strip())}</p>')
    return "\n".join(parts)


def bar(st: dict) -> str:
    n = st["scenarios"] or 1
    return '<div class="bar" title="{}">{}</div>'.format(
        esc(", ".join(f"{st[c]} {LABEL[c]}" for c in ("pass", "fail", "skip", "notrun", "missing") if st[c])),
        "".join(f'<span class="{c}" style="width:{100 * st[c] / n:.2f}%"></span>' for c in ("pass", "fail", "skip", "notrun")),
    )


def pct(a: int, b: int) -> str:
    return f"{100 * a / b:.0f}%" if b else "–"


def render(data: dict, meta: dict) -> str:
    t = data["totals"]
    parts = [f"""<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Spec coverage</title><style>{CSS}</style></head><body><main>
<h1>Spec coverage</h1>
<div class="muted">Generated {esc(meta['generated'])} · Cucumber results: {esc(meta['run'] or 'none found')}</div>"""]
    for w in meta["warnings"]:
        parts.append(f'<div class="warn">{esc(w)}</div>')
    parts.append('<div class="tiles">')
    for label, value, sub in (
        ("Scenarios", t["scenarios"], f"{len(data['specs'])} specs"),
        ("Covered", t["covered"], pct(t["covered"], t["scenarios"])),
        ("Passing", t["pass"], pct(t["pass"], t["scenarios"])),
        ("Failing", t["fail"], ""),
        ("Not run", t["notrun"] + t["skip"], ""),
        ("Not covered", t["missing"], pct(t["missing"], t["scenarios"])),
    ):
        parts.append(f'<div class="tile"><span class="muted">{label}</span><b>{value}</b><span class="muted">{esc(sub)}</span></div>')
    parts.append("</div>")

    parts.append('<table><thead><tr><th>Spec</th><th class="n">Scenarios</th><th class="n">Covered</th>'
                 '<th class="n">Passing</th><th>Status</th><th>Tests</th></tr></thead><tbody>')
    for s in data["specs"]:
        st = s["stats"]
        spec_tag = f"@spec-{key(s['id'])}"
        cucumber_link = ""
        if spec_tag in meta["cucumber_spec_tags"]:
            query = urlencode({"query": spec_tag})
            cucumber_link = f'<a href="cucumber.html?{esc(query)}" aria-label="Cucumber results">🥒</a>'
        parts.append(f'<tr><td><a href="#{esc(s["id"])}">{esc(s["id"])}</a></td><td class="n">{st["scenarios"]}</td>'
                     f'<td class="n">{st["covered"]} ({pct(st["covered"], st["scenarios"])})</td>'
                     f'<td class="n">{st["pass"]}</td><td>{bar(st)}</td><td>{cucumber_link}</td></tr>')
    parts.append("</tbody></table>")

    parts.append('<div class="toolbar"><h2 class="grow" style="flex:1">Specs</h2>'
                 '<label><input type="checkbox" id="gaps"> Show only gaps</label></div>')
    has_diagrams = False
    for s in data["specs"]:
        st = s["stats"]
        complete = " complete" if st["pass"] == st["scenarios"] else ""
        overview = render_overview(s["overview"])
        has_diagrams = has_diagrams or '<pre class="mermaid">' in overview
        parts.append(f'<details class="spec{complete}" id="{esc(s["id"])}"><summary><h2 class="grow">{esc(s["id"])}</h2>'
                     f'<span class="muted">{st["covered"]}/{st["scenarios"]} covered</span>{bar(st)}</summary>'
                     f'<div class="body">{overview}')
        for r in s["requirements"]:
            ok = all(sc["status"] == "pass" for sc in r["scenarios"])
            parts.append(f'<div class="req{" complete" if ok else ""}"><h3>{esc(r["name"])} '
                         f'<span class="muted" style="font-weight:400">· {r["covered"]}/{len(r["scenarios"])}</span></h3>'
                         f'<p>{prose(r["text"])}</p>')
            for diagram in r.get("diagrams", []):
                parts.append(f'<pre class="mermaid">{esc(diagram)}</pre>')
                has_diagrams = True
            for sc in r["scenarios"]:
                where = ""
                if f := sc.get("feature"):
                    where = f'<div class="where"><code>{esc(f["file"])}:{f["line"]}</code> · {esc(sc["detail"])}</div>'
                parts.append(f'<div class="sc {sc["status"]}"><div><span class="badge {sc["status"]}">{LABEL[sc["status"]]}</span></div>'
                             f'<div><div title="{esc(sc["text"])}">{esc(sc["name"])}</div>{where}</div></div>')
            parts.append("</div>")
        parts.append("</div></details>")

    if data["orphans"]:
        parts.append('<h2 style="margin-top:32px">Cucumber scenarios without a spec scenario</h2>'
                     '<p class="muted">These run but match nothing in the specs: renamed, extra, or a feature name that is not a spec id.</p>'
                     '<table><thead><tr><th>Feature</th><th>Scenario</th><th>Where</th><th>Why</th></tr></thead><tbody>')
        for o in data["orphans"]:
            parts.append(f'<tr><td>{esc(o["feature"])}</td><td>{esc(o["name"])}</td>'
                         f'<td><code>{esc(o["file"])}:{o["line"]}</code></td><td class="muted">{esc(o["why"])}</td></tr>')
        parts.append("</tbody></table>")

    parts.append("""</main><script>
const g=document.getElementById('gaps');
g.addEventListener('change',()=>{document.body.classList.toggle('gaps',g.checked);
if(g.checked)document.querySelectorAll('details.spec:not(.complete)').forEach(d=>d.open=true)});
</script>""")
    if has_diagrams:
        parts.append(MERMAID_SCRIPT)
    parts.append("</body></html>")
    return "\n".join(parts)


def markdown(data: dict, warnings: list[str], report_url: str | None) -> str:
    """Short Markdown summary, e.g. for a GitHub Actions job summary."""
    t = data["totals"]
    md = ["## Spec coverage", ""]
    md.append(f"**{t['covered']}/{t['scenarios']}** scenarios covered ({pct(t['covered'], t['scenarios'])}), "
              f"{t['pass']} passing, {t['fail']} failing, {t['notrun'] + t['skip']} not run, {t['missing']} not covered.")
    if report_url:
        md.append(f"\n[Full report]({report_url})")
    md += ["", "| Spec | Scenarios | Covered | Passing | Failing | Not run | Not covered |", "|---|--:|--:|--:|--:|--:|--:|"]
    for s in data["specs"]:
        st = s["stats"]
        md.append(f"| {s['id']} | {st['scenarios']} | {st['covered']} | {st['pass']} | {st['fail']} | "
                  f"{st['notrun'] + st['skip']} | {st['missing']} |")
    failing = [(s["id"], sc["name"], sc["detail"]) for s in data["specs"] for r in s["requirements"]
               for sc in r["scenarios"] if sc["status"] == "fail"]
    if failing:
        md += ["", "### Failing scenarios", ""] + [f"- **{sid}**: {name} ({detail})" for sid, name, detail in failing]
    if data["orphans"]:
        md += ["", "### Cucumber scenarios without a spec scenario", ""]
        md += [f"- `{o['file']}:{o['line']}` {o['feature']}: {o['name']} ({o['why']})" for o in data["orphans"]]
    if warnings:
        md += ["", "### Warnings", ""] + [f"- {w}" for w in warnings]
    return "\n".join(md) + "\n"


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", type=Path, default=Path.cwd(), help="project root containing openspec/ (default: cwd)")
    ap.add_argument("--features", type=Path, help="feature files dir (default: src/test/resources/features)")
    ap.add_argument("--results", type=Path, help="Cucumber message NDJSON (default: build/reports/cucumber/messages.ndjson)")
    ap.add_argument("--out", type=Path, help="HTML output (default: build/reports/spec-coverage/index.html)")
    ap.add_argument("--json", action="store_true", help="also print the totals as JSON on stdout")
    ap.add_argument("--summary", type=Path, default=os.environ.get("GITHUB_STEP_SUMMARY") or None,
                    help="append a Markdown summary to this file (default: $GITHUB_STEP_SUMMARY, set in GitHub Actions)")
    ap.add_argument("--report-url", default=os.environ.get("SPEC_COVERAGE_URL") or None,
                    help="link to the published HTML report, used in the Markdown summary (default: $SPEC_COVERAGE_URL)")
    a = ap.parse_args()
    root = a.root.resolve()
    features_dir = a.features or root / "src/test/resources/features"
    results_file = a.results or root / "build/reports/cucumber/messages.ndjson"
    out = a.out or root / "build/reports/spec-coverage/index.html"

    specs = load_specs(root)
    features = load_features(features_dir, root)
    results, run, cucumber_spec_tags = load_results(results_file)
    data = build(specs, features, results)

    warnings = []
    if not features:
        warnings.append(f"No .feature files found under {rel(features_dir, root)}.")
    if run is None:
        warnings.append(f"No Cucumber results at {rel(results_file, root)}: covered scenarios show as 'not run'.")
    else:
        newest = max((p.stat().st_mtime for p in features_dir.rglob("*.feature")), default=0)
        if newest > results_file.stat().st_mtime:
            warnings.append("Some .feature files changed after the last Cucumber run, so results may be stale. Re-run the tests.")

    out.parent.mkdir(parents=True, exist_ok=True)
    cucumber_report = results_file.with_name("index.html")
    bundled_report = out.with_name("cucumber.html")
    if cucumber_report.is_file() and cucumber_report.resolve() != out.resolve() and bundled_report != out:
        shutil.copyfile(cucumber_report, bundled_report)
    else:
        cucumber_spec_tags = set()
    out.write_text(render(data, {
        "generated": datetime.now().astimezone().strftime("%Y-%m-%d %H:%M"),
        "run": run, "warnings": warnings,
        "cucumber_spec_tags": cucumber_spec_tags,
    }), encoding="utf-8")

    if a.summary:
        with a.summary.open("a", encoding="utf-8") as f:
            f.write(markdown(data, warnings, a.report_url))

    t = data["totals"]
    summary = {**t, "orphans": len(data["orphans"]), "report": str(out), "warnings": warnings}
    if a.json:
        print(json.dumps(summary, indent=2))
    else:
        print(f"{t['covered']}/{t['scenarios']} scenarios covered, {t['pass']} passing, {t['fail']} failing, "
              f"{t['notrun'] + t['skip']} not run, {t['missing']} not covered, {len(data['orphans'])} unmatched Cucumber scenarios")
        for w in warnings:
            print(f"warning: {w}")
        print(f"report: {out}")


if __name__ == "__main__":
    main()
