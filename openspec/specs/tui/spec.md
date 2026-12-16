# tui Specification

## Purpose
A Lanterna terminal UI that gives humans every capability the MCP server offers, plus browsing and reading stored content, without blocking on long operations.

## Requirements

### Requirement: Capability parity
The TUI SHALL expose every MCP tool's capability: namespaces pane (`n` create, `enter` use, `d` delete), tools **Search**, **Index Page**, **Index Tree**, **Discover**, Documents pane (`u` upload, `d` delete, `r`/`R` re-index), Pages pane (tree of indexed sources, `C` clear). It SHALL show the same message texts as the MCP server.

```mermaid
flowchart LR
    Operator(["Operator"]) --> Control{"Choose a TUI action"}
    Control -->|Namespace, document, or page management| Panes["Use sidebar panes"]
    Control -->|Search, index, or discover| Tools["Use tool tabs"]
    Panes --> Result["Show the same result message as MCP"]
    Tools --> Result
```

#### Scenario: Same message
- **WHEN** an invalid namespace name is entered in the TUI
- **THEN** the dialog shows `Invalid name '{name}'. Use 3-63 chars, alphanumeric + hyphens/underscores only.` and blocks OK

### Requirement: Terminal requirements
The TUI SHALL require an interactive terminal (else exit with `scraper tui requires an interactive terminal`), never fall back to a Swing emulator, and show `Terminal too small (need 80×24)` below 80×24. It SHALL always restore the terminal on exit or fatal error.

```mermaid
flowchart LR
    Operator(["Operator"]) -->|Start TUI| Terminal{"Interactive terminal?"}
    Terminal -->|No| Exit["Report error and exit; no emulator"]
    Terminal -->|Yes| Size{"At least 80 by 24?"}
    Size -->|No| Small["Show terminal-too-small message"]
    Size -->|Yes| Ready["Show TUI"]
    Ready -->|Exit or fatal error| Restore["Restore terminal"]
```

#### Scenario: Too small
- **WHEN** the terminal is resized to 70×20
- **THEN** only the size notice is shown until it is enlarged

#### Scenario: Crash restores terminal
- **WHEN** a handler throws
- **THEN** the screen is stopped and the terminal is usable

### Requirement: Layout
The screen SHALL have a header showing the active namespace or `no namespace`, a sidebar with Namespaces, Documents and Indexed Pages panes, a main area with tab bar, input and history, and a status bar. The sidebar SHALL be toggleable and resizable between 24 and 60 columns.

```mermaid
flowchart LR
    Operator(["Operator"]) -->|Open TUI| Screen["TUI screen"]
    Screen --> Header["Header: active namespace or no namespace"]
    Screen --> Sidebar["Toggleable sidebar: Namespaces, Documents, and Indexed Pages"]
    Screen --> Main["Main: tool tabs, input, and history"]
    Screen --> Status["Status bar"]
```

#### Scenario: No namespace
- **WHEN** no namespace is active
- **THEN** the header shows `no namespace` and the Documents and Pages panes show `Select a namespace`

### Requirement: Global keys
`tab`/`shift+tab` SHALL cycle focus; `alt+1`–`4` (or `1`–`4` outside text boxes) select tools; `ctrl+p` opens a command palette; `ctrl+b` toggles and `[`/`]` resize the sidebar; `ctrl+r` refreshes; `ctrl+t` toggles theme; `?`/`F1` shows help; `ctrl+q`/`ctrl+c` quit, confirming if an operation runs.

```mermaid
flowchart LR
    Operator(["Operator"]) --> Key{"Press a global shortcut"}
    Key -->|Navigation or tool selection| Focus["Cycle focus or switch tool"]
    Key -->|Palette, sidebar, refresh, theme, or help| UI["Update the requested UI control"]
    Key -->|Quit| Busy{"Operation running?"}
    Busy -->|Yes| Confirm["Ask for confirmation"]
    Busy -->|No| Quit["Quit"]
```

#### Scenario: Quit while busy
- **WHEN** `ctrl+q` is pressed during Index Tree
- **THEN** a confirmation is shown before quitting

### Requirement: Pane keys
Single-letter pane keys SHALL apply only when that pane has focus and no text box is focused.

```mermaid
flowchart LR
    Operator(["Operator"]) -->|Press a letter| Focus{"Target pane focused and no text box focused?"}
    Focus -->|Yes| Action["Run that pane's shortcut"]
    Focus -->|No| Skip["Do not run the pane action"]
```

#### Scenario: Typing q
- **WHEN** the user types `q` or `d` in the search input
- **THEN** it is entered as text, not treated as a command

### Requirement: Single running operation
Only one operation SHALL run at a time; while it runs, input is disabled, the status bar shows a spinner, and `escape` cancels it.

```mermaid
flowchart LR
    Operator(["Operator"]) -->|Submit operation| Run["Run one operation; disable input and show spinner"]
    Run -->|Escape| Cancel["Cancel operation"]
    Run -->|Finishes| Restore["Restore input"]
    Cancel --> Restore
```

#### Scenario: Cancel crawl
- **WHEN** `escape` is pressed during Index Tree
- **THEN** the crawl stops, the entry shows `⊘ cancelled`, and pages already indexed remain

### Requirement: Tool inputs
URL tools SHALL require `http://` or `https://`. Search SHALL take Results (1–50, default 5); Index Tree and Discover SHALL take Depth (1–10, default 2); Index Tree SHALL take Force. The three URL tools SHALL share a JS render selector initialized from the process default. Tools needing a namespace SHALL show `Select a namespace` instead of submitting when none is active. Each tool SHALL keep its last 50 inputs, reachable with `↑`/`↓`.

```mermaid
flowchart LR
    Operator(["Operator"]) --> Form["Enter tool inputs; recall recent values with arrow keys"]
    Form --> Options["URL tools share render mode; Search uses Results; crawl tools use Depth"]
    Options --> Check{"Valid input and any required namespace selected?"}
    Check -->|Yes| Submit["Submit options, including Force for Index Tree"]
    Check -->|No| Block["Show guidance instead of submitting"]
```

#### Scenario: JS selector passed through
- **WHEN** JS is set to `always` and Index Page runs
- **THEN** the page is indexed with render mode `always`

#### Scenario: Not a URL
- **WHEN** `docs.example.com` is submitted to Index Page
- **THEN** an inline hint is shown and nothing is submitted

### Requirement: History entries
Each operation SHALL add a history entry, newest on top and kept for the session only, showing the tool, query or URL, and a state summary: a spinner while running (Index Tree with live indexed/skipped/failed/blocked counters), `✗ error`, `⊘ cancelled`, `{n} results`, `✓ done`, `{n} links` or `{ok}/{total} re-indexed`. Entries SHALL be collapsible, and URLs inside SHALL support open (`o`), copy (`y`) and view (`v`).

```mermaid
flowchart LR
    Operator(["Operator"]) -->|Submit tool| Add["Add newest-first session history entry"]
    Add --> Running["Show spinner and live crawl counts where applicable"]
    Running --> Finish["Show result, error, or cancellation summary"]
    Finish --> Inspect["Collapse entry or open, copy, or view a URL"]
```

#### Scenario: Discover done
- **WHEN** Discover finds 42 links
- **THEN** the entry summary is `42 links`

### Requirement: History entry bodies
Search entries SHALL show each result's score bar, source URL and text, then the references. Index Tree entries SHALL stream a log with `[failed]` red, `[blocked]` yellow and `[skipped]` dim, and show the summary when done. Index Page entries SHALL show the result string.

```mermaid
flowchart LR
    Operator(["Operator"]) --> Entry{"Inspect history entry"}
    Entry -->|Search| Search["Show scores, URLs, passages, and references"]
    Entry -->|Index Tree| Crawl["Stream color-coded lines, then show totals"]
    Entry -->|Index Page| Page["Show result string"]
```

#### Scenario: Search entry
- **WHEN** a search returns 3 results
- **THEN** the entry shows `3 results` and each result with a score bar like `████████░░ 0.81`

### Requirement: Documents pane
The pane SHALL list uploads with icon, name and size, dimming files not indexed with a `not indexed` tag. The upload dialog SHALL accept typed or pasted paths (one per line, `~` expanded, quotes and escaped spaces handled) and a file browser, upload sequentially with a status line per file, and stay open so errors remain visible. `r` SHALL re-index the selected document; `R` SHALL confirm and re-index all.

```mermaid
flowchart LR
    Operator(["Operator"]) --> Action{"Documents pane action"}
    Action -->|Inspect| List["Show stored files and indexed status"]
    Action -->|Upload| Upload["Type, paste, or browse for paths; upload sequentially"]
    Upload --> Status["Keep dialog open with per-file results"]
    Action -->|Re-index| Reindex["Re-index selected file or confirm all files"]
```

#### Scenario: Pasted path
- **WHEN** a dragged-in path `/Users/me/My\ Notes.md` is pasted and Upload pressed
- **THEN** the file is uploaded and indexed and appears in the list

#### Scenario: Re-index after clear
- **WHEN** the index is cleared, then `R` is confirmed
- **THEN** the `not indexed` tags disappear

### Requirement: Indexed Pages pane
The pane SHALL show indexed sources as a tree grouped by host (uploads under `Uploaded files`), then path segments, collapsed by default and built lazily so 10,000+ sources stay responsive. Leaves SHALL show `API` for OpenAPI sources and the record count. It SHALL support expand/collapse, filter (`f`), open in browser (`o`), copy URL (`y`), view (`v`/`enter`), and clear index (`C`, confirmed).

```mermaid
flowchart LR
    Operator(["Operator"]) -->|Open Indexed Pages| Tree["Build collapsed host and path tree lazily"]
    Tree --> Leaves["Show record counts and API badges"]
    Tree --> Browse["Expand, collapse, or filter"]
    Leaves --> Actions["Open, copy, or view a source; confirm before clearing index"]
```

#### Scenario: Filter
- **WHEN** `f` is pressed and `refund` typed
- **THEN** only matching leaves are shown, with their ancestors expanded

### Requirement: Viewer
The viewer SHALL show a source's stored content full-screen: text records concatenated in chunk order as Markdown; OpenAPI sources as an operation list (`METHOD path`, filterable) with the selected operation's text, plus a `Page text` entry when the source also has text chunks. It SHALL support find (`/`, `n`/`N`), scrolling, open original (`o`) and copy URL (`y`).

```mermaid
flowchart LR
    Operator(["Operator"]) -->|View stored source| Type{"OpenAPI source?"}
    Type -->|No| Markdown["Show chunks in order as Markdown"]
    Type -->|Yes| API["Show filterable operation list and selected operation text"]
    API -->|Has text chunks| Page["Offer Page text"]
```

#### Scenario: OpenAPI source
- **WHEN** an OpenAPI source is opened in the viewer
- **THEN** its operations are listed sorted by path then method

### Requirement: Responsiveness
Core work SHALL never block the GUI thread; widgets SHALL be touched only on the GUI thread; input SHALL be handled within 100 ms during indexing; progress redraws SHALL be coalesced to at most one per 50 ms.

```mermaid
flowchart LR
    Operator(["Operator"]) -->|Start indexing| Worker["Run core work off the GUI thread"]
    Operator -->|Interact while indexing| Input["Handle input within 100 ms"]
    Worker --> GUI["Update widgets only on GUI thread"]
    GUI --> Progress["Coalesce progress redraws to one per 50 ms or less often"]
```

#### Scenario: Typing during crawl
- **WHEN** Index Tree runs
- **THEN** the user can still move focus and browse panes

### Requirement: Persisted state
Unless `--no-state` is given, the TUI SHALL load and save `data/tui_state.json` with `lastNamespace`, `sidebarWidth`, `theme` and per-tool `inputHistory`, written debounced (1 s) and on exit via temp file and atomic move. A corrupt file SHALL be renamed to `.bak` and defaults used. `lastNamespace` SHALL be activated if it still exists.

```mermaid
flowchart LR
    Operator(["Operator"]) -->|Start TUI| Persist{"State enabled?"}
    Persist -->|No| Skip["Skip load and save"]
    Persist -->|Yes| Read{"Saved state readable?"}
    Read -->|Valid| Restore["Restore settings and select last namespace if it exists"]
    Read -->|Corrupt| Defaults["Rename to .bak and use defaults"]
    Restore --> Save["Save changes atomically after debounce and on exit"]
    Defaults --> Save
```

#### Scenario: Corrupt state
- **WHEN** `tui_state.json` contains invalid JSON
- **THEN** the TUI starts with defaults and the file is renamed to `tui_state.json.bak`

### Requirement: Display options
The TUI SHALL offer dark (default) and light themes, a monochrome theme when `NO_COLOR` is set, ASCII icons by default (`[pdf]`, `[doc]`, `[xls]`, `[api]`, `[txt]`) and emoji with `--emoji`. Mouse clicks SHALL work on lists and tabs, and everything SHALL be keyboard-reachable.

```mermaid
flowchart LR
    Operator(["Operator"]) -->|Open TUI| Theme{"NO_COLOR set?"}
    Theme -->|Yes| Mono["Use monochrome"]
    Theme -->|No| Color["Use dark by default; offer light"]
    Operator --> Icons["Use ASCII icons or opt in to emoji"]
    Operator --> Input["Use keyboard throughout; mouse works on lists and tabs"]
```

#### Scenario: NO_COLOR
- **WHEN** `NO_COLOR` is set
- **THEN** no colors are used; emphasis uses bold and reverse
