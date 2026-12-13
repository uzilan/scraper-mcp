# mcp-server Specification

## Purpose
Exposes every core capability to AI assistants as MCP tools over stdio, with stable tool names, schemas, descriptions and result strings, progress reporting for long operations, and a startup that never waits on the embedding model.

## Requirements

### Requirement: Server identity and transport
The server SHALL be named `scraper`, use the build version, run over stdio, and declare the `tools` and `logging` capabilities. Nothing other than the MCP transport SHALL write to stdout; logs go to stderr and `data/logs/`. The application SHALL open no network listener.

#### Scenario: Clean stdout
- **WHEN** the server logs a warning during indexing
- **THEN** it appears in stderr and the log file, not on stdout

### Requirement: Tool set
The server SHALL register exactly 15 tools: `create_namespace`, `use_namespace`, `delete_namespace`, `list_namespaces`, `current_namespace`, `index_page`, `index_tree`, `discover_links`, `list_indexed_pages`, `clear_index`, `upload_document`, `list_documents`, `delete_document`, `search_docs`, `reindex_documents`. Each tool's `description` SHALL be kept stable, since assistants rely on it.

#### Scenario: Listing
- **WHEN** a client lists tools
- **THEN** it sees exactly these 15 tools, each with a description

### Requirement: Namespace tools
`create_namespace`, `use_namespace` and `delete_namespace` SHALL take a required `name` and return a string. `list_namespaces` SHALL return `string[]`; `current_namespace` SHALL return a string. Behavior is defined in `namespaces`.

#### Scenario: Missing name
- **WHEN** `use_namespace` is called without `name`
- **THEN** the call is rejected by the input schema

### Requirement: Indexing tools
`index_page(url, render?)`, `index_tree(url, max_depth = 2, force = false, render?)` and `discover_links(url, max_depth = 2, render?)` SHALL be exposed; the first two return a string, `discover_links` returns `string[]`. `list_indexed_pages()` SHALL return `{url, chunks, is_openapi}[]`, including `file://` sources; `clear_index()` SHALL return a string.

#### Scenario: Defaults
- **WHEN** `index_tree` is called with only `url`
- **THEN** it crawls to depth 2 without forcing re-index

### Requirement: Render parameter
`render` SHALL be declared as a string enum `never`/`auto`/`always`; omitted means the process default. An invalid value SHALL return `Invalid render mode '{value}'. Use never, auto or always.`

#### Scenario: Schema
- **WHEN** a client reads `index_page`'s input schema
- **THEN** `render` has enum `["never", "auto", "always"]`

### Requirement: Document and search tools
`upload_document(filename, content_b64)`, `delete_document(filename)` and `reindex_documents(filename?)` SHALL return strings. `list_documents()` SHALL return `{name, size, content_type, indexed}[]`. `search_docs(query, n_results = 5)` SHALL return `{results, references}`.

#### Scenario: Invalid base64
- **WHEN** `upload_document` receives content that is not valid base64
- **THEN** it returns `Invalid base64 content` and stores nothing

### Requirement: Result encoding
String results SHALL be one text content. List/object results SHALL be one text content holding JSON and, where supported, the same object as `structuredContent`. Errors from core SHALL be normal results (not `isError`) so assistants see the guidance text; only unexpected exceptions SHALL set `isError`. With no active namespace, string tools return the no-namespace message, object tools `{"error": "..."}`, and `list_indexed_pages` / `list_documents` return `[]`.

#### Scenario: Guidance not an error
- **WHEN** `use_namespace("missing")` is called
- **THEN** the result is a normal text result with the create-first guidance, `isError` false

### Requirement: Background model warm-up
After starting the transport, the server SHALL start the embedding model warm-up in the background. The `initialize` handshake and tools that do not embed SHALL never wait for it.

#### Scenario: First run
- **WHEN** the model is downloading and `list_namespaces` is called
- **THEN** it answers immediately

### Requirement: Embedding tools wait for the model
Tools that embed (`index_page`, `index_tree`, `upload_document`, `reindex_documents`, `search_docs`) SHALL wait up to 20 s for warm-up, then return without doing any work. `upload_document` SHALL NOT store the file in that case.

#### Scenario: Slow download
- **WHEN** `search_docs` is called and the download is still running after 20 s
- **THEN** it returns `Search model is still downloading ({percent}% of {total} MB). Try again in a moment.`

#### Scenario: Slow load
- **WHEN** the model is downloaded but still loading after 20 s
- **THEN** the tool returns `Search model is still loading. Try again in a moment.`

#### Scenario: Ready within the wait
- **WHEN** warm-up finishes 5 s into the wait
- **THEN** the tool runs normally

### Requirement: Warm-up failure
If warm-up failed, embedding tools SHALL return `Failed to download embedding model: {reason}`, and the next embedding tool call SHALL start a new attempt.

#### Scenario: Retry
- **WHEN** the first download failed and `search_docs` is called again
- **THEN** a new download attempt starts

### Requirement: Progress notifications
When a `tools/call` carries `_meta.progressToken`, the server SHALL send `notifications/progress` with that token while the tool runs, with `progress` strictly increasing (counts after a warm-up wait continue from the last value sent). Without a token nothing SHALL be sent. A failure to send SHALL never fail the tool.

#### Scenario: No token
- **WHEN** a tool is called without a progress token
- **THEN** no progress notifications are sent

#### Scenario: Wait then crawl
- **WHEN** `index_tree` waits 3 s for warm-up, then crawls
- **THEN** progress goes 1, 2, 3 during the wait, then 4, 5, … for crawl lines

### Requirement: Progress per tool
`index_tree` SHALL report each progress line with message `{n} · {line}`. `discover_links` SHALL report each URL found with the URL as message. `reindex_documents` SHALL report each file with `total` = file count and the file's result line as message. Embedding tools SHALL report every second while waiting for warm-up with `Downloading search model… {percent}%` or `Loading search model…`.

#### Scenario: Crawl progress
- **WHEN** `index_tree` runs with a progress token
- **THEN** each crawled URL produces a notification like `12 · [indexed] https://…`

#### Scenario: Re-index progress
- **WHEN** `reindex_documents()` runs over 4 files with a progress token
- **THEN** 4 notifications are sent with `total = 4`

### Requirement: Logging notifications for crawls
`index_tree` SHALL send each progress line as a logging notification at level `info` with logger `index_tree`.

#### Scenario: One per line
- **WHEN** a crawl visits 5 URLs
- **THEN** 5 logging notifications are sent

### Requirement: Shutdown
On stdin EOF or signal, the server SHALL cancel a running warm-up (discarding partial downloads), stop the browser if running, and close index handles and the HTTP client.

#### Scenario: Client disconnects mid-download
- **WHEN** stdin closes while the model downloads
- **THEN** the process exits and no partial model file is left in place
