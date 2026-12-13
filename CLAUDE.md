# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

Scraper MCP indexes documentation sites and local files into namespaced Lucene vector indexes (local ONNX `all-MiniLM-L6-v2` embeddings) and serves semantic search through two front ends: an MCP stdio server and a Lanterna TUI. It never calls an LLM. Kotlin on JDK 25, single Gradle module, root package `scraper`.

## Commands

```bash
./gradlew build                                        # compile + all tests
./gradlew test --tests 'scraper.core.index.IndexerTest'   # one test class
./gradlew test --tests 'scraper.CucumberTest'          # Gherkin features only
./gradlew installDist                                  # launcher at build/install/scraper/bin/scraper
./gradlew run --args="tui --data-dir /tmp/scraper-dev"
SCRAPER_IT=1 ./gradlew test --tests '*IT'              # opt-in: real ONNX model and real Chrome
openspec validate --all --strict                       # check spec structure
./gradlew specCoverage                                 # tests + build/reports/spec-coverage/index.html (needs python3, openspec)
```

There is no separate linter; compiler warnings are the only static check.

## Specs (OpenSpec)

Behavior is specified in `openspec/specs/<capability>/spec.md` (namespaces, vector-store, fetching, page-indexing, openapi-indexing, document-upload, search, mcp-server, tui, cli). They are the source of truth: read the relevant spec before changing behavior, and plan behavior changes as OpenSpec changes in `openspec/changes/` (use the `openspec-*` skills). Project-wide constraints (privacy, robots.txt, stdout rules, platforms, dependency policy, test rules) are in the `context` block of `openspec/config.yaml`; follow them.

Code comments cite requirements as `(spec: Requirement name)`, e.g. `(fetching: Rate limiting)`. Keep those references accurate when renaming requirements.

User-facing strings live only in `scraper.core.Messages` and are shared by MCP, TUI and tests. Specs quote them verbatim, so changing a message means changing the spec too.

## Architecture

- **Two processes, one core.** `Main.kt` (Clikt) builds a `Session` and runs either the TUI (`scraper` / `scraper tui`) or the MCP server (`scraper mcp`). `scraper.mcp` and `scraper.tui` are thin layers over `scraper.core` and must not depend on each other. Every capability is exposed by both.
- **Session** (`core/Session.kt`) holds the data dirs, `VectorStore`, `Embedder`, `Fetcher`, `Renderer`, the default render mode and the active namespace (per process, never shared). It exposes the services: `namespaces`, `indexer`, `documents`, `search`.
- **Errors.** Core throws `UserError(message)` and wraps operations in `catching { }`, which returns `Result.Ok` / `Result.Err`. Both front ends show `Err` messages as normal output (MCP: not `isError`) so assistants see the guidance text.
- **Indexing pipeline** (`core/index/Indexer.kt`): `Fetcher` (robots.txt check + per-origin `RateLimiter` + manual redirects, on every request) → content-type branch (OpenAPI → plain text → HTML) → for HTML: Markdown alternate (`Alternates`, `llms.txt`) → optional JS render (`render/ChromeRenderer` over CDP) → `HtmlToMarkdown` → embedded-spec extraction (`openapi/OpenApi`) → `Chunker` → `Embedder` → `VectorStore.replaceSource`. `indexTree` is a BFS over the same path, holding one write session and committing per page.
- **Store** (`core/store/LuceneVectorStore.kt`): one Lucene index per namespace under `data/index/<ns>/`. A source's records are replaced atomically by `source_url`. Writers are opened only for a mutation, so the TUI and MCP processes can share a data dir; lock contention retries 5 s, then fails with the "busy" message.
- **MCP stdout.** In `mcp` mode only the MCP transport may write to stdout: `Main` redirects `System.out` to stderr, and logging goes to `data/logs/` via `logback-mcp.xml`. Never print to stdout from core.
- **TUI threading.** Widgets are touched only on the Lanterna GUI thread (`Dispatchers.Gui`); core calls run in the app scope. One user operation at a time (`currentOperation`), cancellable with escape.
- **Lazy heavy resources.** The embedding model downloads/loads lazily (MCP warms it up in the background after `initialize`; embedding tools wait up to 20 s). The browser starts only on the first render.

## Tests

- `scraper.TestSession` (`src/test/kotlin/scraper/TestSupport.kt`) is the fixture: `FakeEmbedder` (deterministic bag-of-words), Ktor `MockEngine` via `Routes` (unknown URLs → 404), `FakeRenderer`, in-memory Lucene by default (`inMemory = false` for on-disk). Tests never use the real network.
- TUI tests drive the real GUI on a Lanterna virtual terminal (`tui/TuiHarness.kt`).
- Cucumber: one `src/test/resources/features/<spec-id>.feature` per spec, step definitions in `scraper.steps`, run by the `CucumberTest` JUnit suite, which also writes `build/reports/cucumber/` (HTML + `messages.ndjson`). A feature's `Feature:` name is the spec id and its scenario names match the spec's scenario names, so the `spec-coverage` skill can map them. Step classes share per-scenario state through `World` (injected by cucumber-picocontainer); shared phrases live in `CommonSteps`. Cucumber matches step text regardless of Given/When/Then, so the same phrase can't be defined twice, not even with two annotations on one method.
- A scenario tagged `@drift` documents a known mismatch between spec and code that awaits the developer's decision; a comment above it says what differs. `CucumberTest` skips `@drift`, so the build stays green and the coverage report shows the scenario as "not run". Remove the tag once the spec or the code is fixed.
- Spec coverage report: `./gradlew specCoverage` → `build/reports/spec-coverage/index.html`; CI publishes it to https://uzilan.github.io/scraper-mcp/ on pushes to `main`.

## Spec and test drift

Specs, Cucumber features and code can drift apart without any test failing: a renamed spec scenario silently loses its Cucumber coverage, and a feature edited to match new code silently stops testing the spec. So whenever a task changes a spec (an OpenSpec change, archive or sync, or a direct edit) or changes behavior covered by a spec, run `./gradlew specCoverage`, and tell the developer, in the final reply, about any of these that involve the specs or behavior you touched:

- **Spec scenario added or renamed with no Cucumber scenario** ("not covered"). Name it and offer to write the feature scenario.
- **Unmatched Cucumber scenario** (listed at the bottom of the report): usually a spec scenario was renamed or removed. Name both sides if the match is obvious.
- **Failing Cucumber scenario**: the code no longer does what the spec says. Say which side looks wrong, but don't fix it by editing the feature file or the spec to match the code: which side is right is the developer's decision.
- **Spec wording changed but the scenario name didn't**: the report can't see this, because matching is by name only. Point out the feature scenario that may now test old behavior.

Most specs have no Cucumber coverage yet, so don't list every uncovered scenario; report only gaps in what the task touched, plus the overall totals in one line.
