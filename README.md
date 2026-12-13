# Scraper MCP

Scraper MCP turns documentation websites and local files into a searchable, namespaced library.
Pages and files are fetched or uploaded, converted to text, chunked, embedded with a local
`all-MiniLM-L6-v2` ONNX model, and stored in a local Lucene vector index. You then search by
natural-language query and get relevant passages back with their source links.

The application never calls an LLM. When you use it from an AI assistant, the assistant writes
the answer from the passages it gets back.

It has two interfaces over one shared core:

- **MCP server** (`scraper mcp`): stdio server for Claude Code, Claude Desktop, Codex, VS Code Copilot and other MCP clients.
- **Terminal UI** (`scraper` / `scraper tui`): a full-screen Lanterna interface that can do everything the MCP server does.

## Prerequisites

- **JDK 25** (or newer) on `PATH` or in `JAVA_HOME`. The launcher checks this before it starts the JVM.
- macOS or Linux. Windows is best-effort.
- Network access on first use, to download the embedding model (~90 MB) from Hugging Face.

## Build

```bash
./gradlew build            # compile + test
./gradlew installDist      # launcher at build/install/scraper/bin/scraper
```

Other useful commands:

```bash
./gradlew test --tests 'scraper.core.index.IndexerTest'
./gradlew run --args="tui --data-dir /tmp/scraper-dev"
SCRAPER_IT=1 ./gradlew test --tests '*IT'      # opt-in: real embedding model and real Chrome
SCRAPER_IT=1 SCRAPER_IT_DOWNLOAD=1 ./gradlew test --tests 'scraper.core.ChromeRendererIT'   # also test the browser download
```

`installDist` is the only distribution: a launcher script plus jars in `build/install/scraper/`.
There is no bundled Java runtime or native image. The launcher starts the JVM with `-Xmx1g`,
`--add-modules jdk.incubator.vector` (SIMD vector search in Lucene) and
`--enable-native-access=ALL-UNNAMED` (ONNX Runtime and Lucene load native code).

Tests never touch the network: HTTP goes through Ktor's `MockEngine`, embeddings come from a
deterministic fake (a bag-of-words vector), and Lucene runs in memory. The TUI tests drive the
real GUI on a Lanterna virtual terminal. Only the `*IT` tests, enabled with `SCRAPER_IT=1`, use
the real model and Chrome.

Behavior is specified in [`openspec/specs/`](openspec/specs/), one folder per capability.
Changes are planned as OpenSpec changes in `openspec/changes/`. Every spec scenario has a matching
Cucumber scenario in `src/test/resources/features/`.

**[Spec coverage report](https://uzilan.github.io/scraper-mcp/)**: every spec, requirement and
scenario, with whether a Cucumber test covers it and whether it passed. It is rebuilt on every push
to `main`. To build it locally, run `./gradlew specCoverage` (needs `python3` and the `openspec`
CLI) and open `build/reports/spec-coverage/index.html`. The task runs the tests first, writes the
report even when tests fail, and then fails if they did.

## Terminal UI

```bash
build/install/scraper/bin/scraper                     # same as `scraper tui`
build/install/scraper/bin/scraper tui --namespace my-docs
```

Options: `--namespace NAME`, `--data-dir PATH`, `--request-interval-ms N`, `--render never|auto|always`, `--chrome PATH`, `--emoji`, `--no-state`.

The layout has a sidebar on the left (Namespaces, Documents, Indexed Pages), tools on the right
(Search, Index Page, Index Tree, Discover) with a history of results under them, and a status bar
at the bottom. Press `?` or `F1` for the full key list. The most useful keys:

| Key | Action |
|---|---|
| `tab` / `shift+tab` | Move focus between panes |
| `alt+1`…`alt+4` (or `1`…`4` outside text boxes) | Pick a tool |
| `ctrl+p` | Command palette |
| `n` / `d` / `enter` (Namespaces) | New / delete / use namespace |
| `u` / `d` / `r` / `R` / `v` (Documents) | Upload / delete / re-index one / re-index all / view |
| `f` / `C` / `v` / `o` / `y` (Indexed Pages) | Filter / clear index / view / open in browser / copy URL |
| `escape` | Cancel the running operation |
| `ctrl+q` | Quit |

To resize panels with the mouse, drag the vertical line beside the sidebar to change its width,
or drag the **Documents** / **Indexed Pages** title rows to change the height of the pane above.
`[` / `]` also change the sidebar width. Sizes are remembered in `tui_state.json`.

The terminal must be at least 80×24. Set `NO_COLOR` for a monochrome theme, or press `ctrl+t` to
switch between the dark and light themes.

## MCP client configuration

Build once with `./gradlew installDist`. MCP clients start the server from any working directory,
so always pass `--data-dir` with an absolute path. Example for Claude Desktop:

```json
{
  "mcpServers": {
    "scraper": {
      "command": "/absolute/path/to/scraper-mcp/build/install/scraper/bin/scraper",
      "args": ["mcp", "--data-dir", "/absolute/path/to/scraper-mcp/data"]
    }
  }
}
```

For Claude Code:

```bash
claude mcp add scraper -- /absolute/path/to/scraper-mcp/build/install/scraper/bin/scraper mcp --data-dir /absolute/path/to/scraper-mcp/data
```

The server provides 15 tools: `create_namespace`, `use_namespace`, `delete_namespace`,
`list_namespaces`, `current_namespace`, `index_page`, `index_tree`, `discover_links`,
`list_indexed_pages`, `clear_index`, `upload_document`, `list_documents`, `delete_document`,
`reindex_documents` and `search_docs`. A typical flow is `create_namespace` → `index_tree` or
`upload_document` → `search_docs`.

The model is loaded in the background when the server starts. If a tool that needs it is called
during the first download, the tool says so and asks you to try again shortly.

The MCP server and the TUI can run at the same time against the same data directory. Writes to
one namespace are serialized. If one process holds the write lock for more than 5 seconds, the
other gets `Namespace '…' is busy`.

## Data location

Default `./data` (relative to the working directory). Override with `--data-dir` or `SCRAPER_DATA_DIR`.

```
data/
├── index/<namespace>/       Lucene index + namespace.json
├── uploads/<namespace>/     uploaded files (kept by clear_index; use reindex_documents)
├── models/all-MiniLM-L6-v2/ model.onnx, tokenizer.json (override: SCRAPER_MODEL_DIR)
├── browsers/                chrome-headless-shell, only if downloaded for rendering
├── logs/scraper.log         rolling log (1 MB × 3)
└── tui_state.json           TUI preferences
```

## Pages built with JavaScript

The scraper reads pages as static HTML by default. Two things help with sites that build their content in the browser:

- **Machine-readable versions, automatic.** If a site publishes an `llms.txt` that links a Markdown version of a page, or a page declares `<link rel="alternate" type="text/markdown">`, that Markdown is indexed instead of the HTML (results still link to the normal page). `index_tree` also checks well-known OpenAPI locations (`/openapi.json`, `/openapi.yaml`, `/swagger.json`, `/v3/api-docs`, `/swagger/v1/swagger.json`), and specs behind Swagger UI, Redoc, RapiDoc, Scalar and Stoplight Elements pages are indexed per endpoint.
- **JavaScript rendering, opt-in.** Set the render mode to `auto` (render pages that come back nearly empty) or `always`: the `render` argument of `index_page` / `index_tree` / `discover_links`, the **JS** selector in the TUI, or `--render auto` / `SCRAPER_RENDER=auto` as the default. Rendering uses an installed Chrome, Chromium or Edge; without one it downloads `chrome-headless-shell` (~100 MB, once) into `data/browsers/`. Use `--chrome PATH` or `SCRAPER_CHROME` to pick a browser, and `SCRAPER_NO_BROWSER_DOWNLOAD=1` to forbid the download. Images, fonts and stylesheets are not loaded; scripts and data requests are checked against `robots.txt`.

## Crawling etiquette

Every request, including Swagger UI scripts and specs, honors `robots.txt` (RFC 9309, product token
`scraper-mcp`, `Crawl-delay` capped at 30 s). Requests to the same origin are at least 1 s apart by
default. Change this with `--request-interval-ms N` or `SCRAPER_REQUEST_INTERVAL_MS` (minimum 100).
You cannot turn off the `robots.txt` checks.

## Troubleshooting

| Message | Fix |
|---|---|
| `scraper: Java 25 not found. Install JDK 25 and set JAVA_HOME or add java to PATH.` | Install JDK 25. |
| `scraper: JAVA_HOME is set to '…' but no java executable was found there. Point JAVA_HOME to a JDK 25.` | Fix `JAVA_HOME`. |
| `scraper: Java 25 or newer required, found Java N at '…'. Point JAVA_HOME to a JDK 25.` | Point `JAVA_HOME` to JDK 25. |
| `Failed to download embedding model: …` | Check network access to huggingface.co, or put `model.onnx` and `tokenizer.json` in a folder and set `SCRAPER_MODEL_DIR` to it. |
| `scraper tui requires an interactive terminal` | Run the TUI in a real terminal, not with redirected stdin. |

MCP clients often start servers without your shell's `PATH`. If the server does not start, set
`JAVA_HOME` in the client configuration's `env`:

```json
"env": { "JAVA_HOME": "/path/to/jdk-25" }
```

The launcher's error messages go to stderr, so they appear in the MCP client's server log.
Application logs are in `data/logs/scraper.log`.
