# Scraper MCP — Specification

Status: Draft · Date: 2026-12-12

This document specifies Scraper MCP, a **Kotlin (JVM)** application made of:

- a core library (fetching, parsing, chunking, embedding, vector storage, search),
- an MCP server built on the official Kotlin MCP SDK,
- a **terminal user interface (TUI)** built on Lanterna.

The application is built from scratch from this document alone. It is self-contained: no other code, data, or documentation is needed or assumed.

---

## 1. Purpose and scope

Scraper MCP turns documentation websites and local files into a searchable, namespaced library. Content is fetched or uploaded, converted to text, chunked, embedded, and stored in a local vector index. Users and AI assistants then retrieve relevant passages (with source links) by natural-language query. Answers are written by the calling assistant from the returned passages; the application itself never calls an LLM.

Two interfaces sit on one shared core:

| Interface | Audience | Transport |
|---|---|---|
| **MCP server** | AI assistants (Claude Code, Claude Desktop, Codex, VS Code Copilot, …) | stdio, Kotlin MCP SDK |
| **TUI** | Humans at a terminal | Lanterna, in-process |

### 1.1 In scope

- Namespace (library) management.
- Indexing single pages, recursive same-domain crawls, link discovery.
- OpenAPI/Swagger detection and per-operation indexing (including Swagger UI, Redoc, RapiDoc, Scalar and Stoplight Elements pages, and specs at well-known paths).
- Preferring machine-readable versions of pages when a site publishes them (`llms.txt`, Markdown alternates).
- Optional JavaScript rendering of pages in headless Chrome (opt-in, §4.15).
- Uploading and indexing local files (PDF, DOCX, XLSX, JSON/YAML, TXT, MD).
- Semantic search returning chunks + references.
- A TUI exposing every capability the MCP server exposes.

### 1.2 Out of scope

- Authentication / multi-user access control.
- JavaScript rendering by default: pages are fetched as static HTML unless rendering is requested (§4.15).
- Any HTTP/REST API or web interface; the application opens no network listener.

---

## 2. Architecture

```
                ┌───────────────────────────┐
  AI assistant ─┤  MCP server               │
   (stdio)      │  scraper.mcp              │──┐
                └───────────────────────────┘  │
                                               ▼
                                       ┌──────────────┐     ┌──────────────────────┐
                                       │ scraper.core │────▶│ Lucene index          │
                                       │              │     │ data/index/<ns>/      │
                                       │              │     └──────────────────────┘
                                       │              │     ┌──────────────────────┐
                                       │              │────▶│ data/uploads/<ns>/    │
                ┌───────────────────┐  │              │     └──────────────────────┘
  Human ────────┤  TUI (Lanterna)   │──┤              │     ┌──────────────────────┐
  (terminal)    │  scraper.tui      │  │              │────▶│ ONNX embedding model  │
                └───────────────────┘  │              │     │ data/models/          │
                                       └──────────────┘     └──────────────────────┘
                                                            └──────────────────────┘
```

### 2.1 Packages

Single Gradle module, root package `scraper`.

| Package / file | Responsibility |
|---|---|
| `scraper.Main` | CLI entry point (Clikt): `tui`, `mcp` subcommands. |
| `scraper.core.Session` | Holds `DataDirs`, the `VectorStore`, the `Embedder`, the `Renderer`, the default render mode, and the active namespace. |
| `scraper.core.Namespaces` | Create / use / delete / list / current. |
| `scraper.core.Messages` | All user-facing result strings as constants/functions (single source of truth for MCP + TUI + tests). |
| `scraper.core.fetch.Fetcher` | HTTP fetch, redirects, content-type predicates. |
| `scraper.core.fetch.Robots` | robots.txt fetch, cache, parse, allow check (§4.1.1). |
| `scraper.core.fetch.RateLimiter` | Per-origin request pacing (§4.1.2). |
| `scraper.core.fetch.Alternates` | `llms.txt` fetch/cache/parse and Markdown-alternate lookup (§4.13). |
| `scraper.core.parse.HtmlToMarkdown` | HTML cleanup → Markdown. |
| `scraper.core.parse.Chunker` | Token-based chunking. |
| `scraper.core.parse.Links` | HTML and Markdown link extraction. |
| `scraper.core.openapi.*` | OpenAPI detection (JSON and YAML), API-viewer spec resolution (§4.6.3), well-known path discovery (§4.14), operation → document, schema → text. |
| `scraper.core.render.Renderer` | Interface: `suspend fun render(url: String): RenderResult` (`Html(html)` / `Failed(reason)` / `Unavailable(reason)`) and `val status: StateFlow<RendererStatus>` (Idle / Downloading(bytes, total) / Starting / Ready / Failed(reason)) (§4.15). |
| `scraper.core.render.ChromeRenderer` | Headless Chrome over the Chrome DevTools Protocol (Ktor WebSocket client). |
| `scraper.core.render.BrowserLocator` | Finds an installed Chrome/Chromium/Edge or downloads `chrome-headless-shell` (§4.15.1). |
| `scraper.core.files.*` | File text extraction, upload storage, list/delete documents. |
| `scraper.core.index.Indexer` | `indexPage`, `indexTree`, `discoverLinks`, `listIndexedPages`, `clearIndex`, `reindexDocuments`. |
| `scraper.core.search.Search` | `searchDocs`. |
| `scraper.core.store.VectorStore` | Interface over the vector index (§3.3). |
| `scraper.core.store.LuceneVectorStore` | Lucene implementation. |
| `scraper.core.embed.Embedder` | Interface: `suspend fun embed(texts: List<String>): List<FloatArray>`, `fun warmUp(): Deferred<Unit>`, `val status: StateFlow<EmbedderStatus>` (NotLoaded / Downloading(bytes, total) / Loading / Ready / Failed(reason)). |
| `scraper.core.embed.OnnxMiniLmEmbedder` | ONNX Runtime implementation (§3.4). |
| `scraper.mcp.McpServer` | Tool registration — thin wrappers over core. |
| `scraper.tui.*` | Lanterna application, windows, components. |

Neither `mcp` nor `tui` depends on the other. All core operations are `suspend` functions; blocking work (Lucene, ONNX, PDF/Office parsing, file IO) runs on `Dispatchers.IO` inside core so callers never need to know.

### 2.2 Processes and entry points

| Command | Runs |
|---|---|
| `scraper` or `scraper tui` | TUI only. |
| `scraper mcp` | MCP stdio server only. |

`scraper` is the launcher script produced by `./gradlew installDist` (`build/install/scraper/bin/scraper`). During development: `./gradlew run --args="tui"`.

MCP stdio owns stdin/stdout, so MCP and the TUI run as **separate processes** against the same data directory. In `mcp` mode nothing may write to stdout except the MCP transport; all logging goes to stderr and `data/logs/`.

**Cross-process writes:** Lucene allows one `IndexWriter` per index directory, enforced by `write.lock` (`NativeFSLockFactory`). The store therefore opens a writer only for the duration of a mutating operation (§3.3.5). If another process holds the lock, the operation retries for up to 5 s, then fails with `Namespace '{ns}' is busy: another scraper process is writing to it.` Reads never block. The TUI and MCP server can therefore run at the same time: writes serialize or fail cleanly.

### 2.3 Session state

- Each process has one `Session`. The active namespace is per process: switching in the TUI does not affect the MCP process and vice versa.
- MCP: all tool calls share the one session.
- The active namespace is not persisted for MCP. The TUI may remember the last namespace in `data/tui_state.json` (§8.9).

---

## 3. Storage

### 3.1 Data directory layout

Default data dir: `./data` relative to the working directory; override with `--data-dir` or env `SCRAPER_DATA_DIR`. MCP clients launch the server from an arbitrary working directory, so MCP client configs must pass `--data-dir` with an absolute path (§6.4).

```
data/
├── index/
│   └── <namespace>/              # One Lucene index per namespace
│       ├── namespace.json        # Namespace metadata (§3.3.1)
│       ├── write.lock            # Lucene lock (present while a writer is open)
│       └── _*.cfs, segments_N …  # Lucene segment files
├── uploads/
│   └── <namespace>/<filename>    # Raw uploaded files
├── models/
│   └── all-MiniLM-L6-v2/
│       ├── model.onnx
│       └── tokenizer.json
├── browsers/
│   └── chrome-headless-shell-<version>/   # only if downloaded (§4.15.1)
├── logs/
│   └── scraper.log               # Rolling log (logback), 1 MB × 3
└── tui_state.json                # TUI preferences (optional)
```

### 3.2 Namespace naming

Regex: `^[a-zA-Z0-9][a-zA-Z0-9_-]{1,61}[a-zA-Z0-9]$` — 3–63 characters, alphanumerics, `-`, `_`, must start and end with alphanumeric. Names map 1:1 to directory names. On case-insensitive filesystems (macOS default), names differing only by case collide; `createNamespace` must detect an existing directory case-insensitively and treat it as the same namespace.

### 3.3 Vector store (Lucene)

Library: Apache Lucene 10.x (`lucene-core`). One index directory per namespace (`FSDirectory.open(data/index/<ns>)`). Tests use `ByteBuffersDirectory` (in-memory).

#### 3.3.1 `namespace.json`

```json
{
  "name": "payments-api",
  "createdAt": "2026-12-09T10:15:00Z",
  "schemaVersion": 1,
  "embeddingModel": "sentence-transformers/all-MiniLM-L6-v2",
  "dimensions": 384,
  "similarity": "COSINE"
}
```

A directory under `data/index/` counts as a namespace only if it has a valid name and contains `namespace.json`. On open, if `embeddingModel`/`dimensions`/`schemaVersion` differ from the running build, the namespace is listed but marked incompatible; indexing/search return `Namespace '{ns}' was built with a different embedding model. Clear and re-index it.`

#### 3.3.2 Document schema

Every Lucene document = one chunk or one OpenAPI operation.

| Field | Lucene type | Stored | Purpose |
|---|---|---|---|
| `id` | `StringField` | yes | Unique ID (§3.3.3). |
| `source_url` | `StringField` + `SortedDocValuesField` | yes | Web URL, spec URL, or `file://<namespace>/<filename>`. Doc values enable aggregation. |
| `chunk_index` | `IntField` (point + doc values) | yes | Position within source; `-1` for OpenAPI operations. Used to reassemble pages in order. |
| `text` | `StoredField` | yes | Chunk Markdown / operation text. |
| `embedding` | `KnnFloatVectorField` (`VectorSimilarityFunction.COSINE`, dim 384) | no | HNSW vector. |
| `is_openapi` | `IntField` (0/1, doc values) | yes | 1 for OpenAPI operations. |
| `api_path` | `StringField` | yes | OpenAPI only, e.g. `/users/{id}`. |
| `api_method` | `StringField` | yes | OpenAPI only, lower-case. |
| `indexed_at` | `LongField` | yes | Epoch millis of write. |

HNSW parameters: Lucene defaults (`maxConn=16`, `beamWidth=100`) via the default codec.

#### 3.3.3 ID scheme

| Kind | ID |
|---|---|
| Text chunk | `{source_url}::{chunk_index}` (0-based) |
| OpenAPI operation | `{source_url}::{operationId}`; if missing, `{source_url}::{method}_{path}` |

#### 3.3.4 `VectorStore` interface

```kotlin
interface VectorStore {
    fun listNamespaces(): List<String>                     // sorted, compatible + incompatible
    fun exists(ns: String): Boolean
    fun create(ns: String)                                  // idempotent
    fun delete(ns: String)                                  // closes handles, deletes directory
    suspend fun count(ns: String): Int
    suspend fun hasSource(ns: String, sourceUrl: String): Boolean
    suspend fun replaceSource(ns: String, sourceUrl: String, records: List<Record>)  // §3.3.5
    suspend fun deleteSource(ns: String, sourceUrl: String): Int
    suspend fun deleteAll(ns: String): Int
    suspend fun query(ns: String, vector: FloatArray, k: Int): List<Hit>
    suspend fun sources(ns: String): List<SourceSummary>    // url, chunks, isOpenapi
    suspend fun recordsFor(ns: String, sourceUrl: String): List<Record>  // ordered by chunk_index, then id
    suspend fun <T> writeSession(ns: String, block: suspend (Writer) -> T): T  // one writer for a long op
}

data class Record(val id: String, val sourceUrl: String, val chunkIndex: Int, val text: String,
                  val embedding: FloatArray?, val isOpenapi: Boolean = false,
                  val apiPath: String? = null, val apiMethod: String? = null)
data class Hit(val record: Record, val relevance: Double)
data class SourceSummary(val url: String, val chunks: Int, val isOpenapi: Boolean)
```

#### 3.3.5 Write semantics

- `replaceSource(ns, url, records)`: if `records` is empty → no-op, return false. Otherwise, in one writer transaction: `deleteDocuments(TermQuery(source_url, url))`, `addDocuments(records)`, `commit()`. Re-indexing a source therefore replaces all its records atomically: chunks that no longer exist (e.g. the page got shorter) are removed, and deterministic IDs prevent duplicates.
- `writeSession` opens an `IndexWriter` (with lock retry, §2.2), runs the block, commits, closes. `indexTree` holds one session for the whole crawl and commits after every page so partial progress survives cancellation and other processes can read it.
- `deleteAll` = `IndexWriter.deleteAll()` + commit.
- Readers: per-namespace `SearcherManager` (or `DirectoryReader.openIfChanged`) refreshed before every read so writes from the other process become visible.
- All handles for a namespace are closed before `delete(ns)` deletes the directory.

#### 3.3.6 Similarity and relevance score

Relevance is the cosine similarity `cos θ` between query and record embeddings, clamped at 0 and rounded to 3 decimals. Lucene's COSINE score is `(1 + cos θ) / 2`, so:

```
relevance = round(max(0.0, 2 * luceneScore - 1), 3)
```

Search uses `KnnFloatVectorQuery("embedding", queryVector, k)`. Lucene HNSW search is approximate.

#### 3.3.7 Aggregation (`sources`)

Iterate all leaf readers, read `source_url` sorted doc values and `is_openapi` numeric doc values for live docs, count per URL, return sorted by URL.

### 3.4 Embeddings

| Property | Value |
|---|---|
| Model | `sentence-transformers/all-MiniLM-L6-v2` (ONNX export) |
| Runtime | ONNX Runtime Java (`com.microsoft.onnxruntime:onnxruntime`), CPU |
| Tokenizer | `ai.djl.huggingface:tokenizers` loading `tokenizer.json` |
| Input | `input_ids`, `attention_mask`, `token_type_ids` (zeros), max 256 tokens, truncate, pad per batch |
| Pooling | Mean pooling over last hidden state weighted by attention mask |
| Normalization | L2 normalize to unit length |
| Output | `FloatArray(384)` |
| Batch size | 32 texts |
| Concurrency | One shared `OrtSession` (thread-safe `run`); calls bounded by `Dispatchers.Default.limitedParallelism(cores)` |

**Model download:** on first use, download `onnx/model.onnx` and `tokenizer.json` from the model's Hugging Face repository into `data/models/all-MiniLM-L6-v2/`, writing to a temp file then moving atomically. Pin the repository revision and verify SHA-256 hashes (constants in code). Failure → `Failed to download embedding model: {reason}`. The TUI shows `Downloading search model (first run)…` with byte progress. Override location with env `SCRAPER_MODEL_DIR` (for offline installs).

**Warm-up:** `Embedder.warmUp(): Deferred<Unit>` downloads the model if missing and loads the ONNX session and tokenizer. It is started at most once per process and shared: every `embed` call awaits the same `Deferred`. If it fails, the failure is logged and the next `embed` call (or `warmUp`) starts a new attempt. Without an explicit `warmUp`, the first `embed` starts it (lazy loading).

Note: the model truncates input at 256 WordPiece tokens. Text chunks are capped at 200 cl100k tokens (§4.5), which stays under that limit for typical English text. OpenAPI operation documents are not chunked; a very long operation is truncated by the model.

### 3.5 Uploads

- Stored at `data/uploads/<namespace>/<filename>`.
- Filenames are sanitized to their last path component (`Path.of(name).fileName`); reject empty names, `.`, `..`, and any path whose normalized absolute form is not under the namespace folder.
- Re-uploading a file with the same name overwrites and re-indexes it.
- If indexing a new upload rejects the file or extracts no content, the stored file is deleted. (Re-indexing an already stored file never deletes it; §4.12.)
- Deleting a namespace deletes `data/uploads/<namespace>/` recursively.

---

## 4. Indexing pipeline

### 4.1 Fetching

- Ktor `HttpClient(CIO)` shared per process; `followRedirects = false` (redirects are followed manually, up to 10 hops, so each hop is robots-checked and rate-limited); `HttpTimeout` request timeout 15 s per hop.
- `GET` only.
- `User-Agent: scraper-mcp/{version} (+robots.txt-aware documentation indexer)`; the product token for robots.txt matching is `scraper-mcp`.
- Only `http` and `https` URLs are fetched; anything else fails without a request.
- Every request (pages, specs, Swagger UI scripts, robots.txt itself) goes through the robots check (§4.1.1) and the rate limiter (§4.1.2).
- The response is read fully into memory as `FetchedPage(url, contentType, bodyBytes, bodyText)`; charset from header, else UTF-8.
- Result type:

  ```kotlin
  sealed interface FetchResult {
      data class Ok(val page: FetchedPage) : FetchResult
      data object Blocked : FetchResult      // disallowed by robots.txt; no request sent
      data object Failed : FetchResult       // non-2xx, timeout, network error, bad scheme, > 10 redirects
  }
  ```

  Redirects: each redirect hop's target is robots-checked too; a disallowed hop → `Blocked`.

#### 4.1.1 robots.txt

Follows RFC 9309.

| Aspect | Behavior |
|---|---|
| Scope | One robots.txt per origin (`scheme://host[:port]`), fetched from `{origin}/robots.txt` before the first request to that origin. |
| Cache | In memory per process, 24 h TTL. Not persisted. |
| Fetch result | 2xx → parse. 4xx (incl. 404) → everything allowed. 5xx, timeout, or network error → everything disallowed for that origin; the failure is cached for 5 min only, then retried. Up to 5 redirects followed. |
| Size | First 500 KiB parsed; the rest ignored. |
| Group selection | Group whose `user-agent` matches the product token `scraper-mcp` (case-insensitive); otherwise the `*` group; otherwise allow all. Multiple matching groups are merged. |
| Rule matching | Match against path + query (percent-encoding normalized). `*` matches any sequence, `$` anchors the end. Longest matching rule wins; on equal length `Allow` wins. No matching rule → allowed. `/robots.txt` itself is always allowed. |
| `Crawl-delay` | Non-standard but honored: seconds (decimal allowed) from the selected group raise that origin's request interval (§4.1.2), capped at 30 s. |
| Applies to | All fetches: `index_page`, `index_tree`, `discover_links`, API-viewer spec resolution, `llms.txt` and Markdown alternates (§4.13), well-known spec paths (§4.14), and pages and subresources loaded by the renderer (§4.15). There is no option to ignore robots.txt. |

Parser lives in `scraper.core.fetch.Robots` (hand-written; no extra dependency).

#### 4.1.2 Rate limiting

- Per origin: minimum interval between the **start** of two requests. Default 1000 ms; override with `--request-interval-ms N` (CLI, §8.12) or env `SCRAPER_REQUEST_INTERVAL_MS`. Minimum allowed value 100 ms.
- Effective interval = max(configured interval, robots `Crawl-delay`).
- Implemented in `scraper.core.fetch.RateLimiter`: one `Mutex` + last-request timestamp per origin, shared by all operations in the process; waiting uses `delay`, so it is cancellable.
- Different origins are not throttled against each other.
- HTTP 429 or 503 with a `Retry-After` header (seconds or HTTP date): wait that long (capped at 60 s) and retry once; otherwise `Failed`.
- The limiter is per process: the TUI and MCP server each have their own.

### 4.2 Content-type classification

On the `Content-Type` header (case-insensitive):

| Predicate | Rule |
|---|---|
| `isOpenapi` | (contains `json` and body parses as JSON) **or** (contains `yaml`, or the URL path ends in `.yaml`/`.yml`, and body parses as YAML); the result is an object with key `paths` **and** key `openapi` or `swagger` |
| `isPlainText` | contains `text/plain` or `text/markdown` |
| `isHtml` | contains `text/html`, **or** header is absent/empty |

Handling order: OpenAPI → plain text → HTML. (A JSON response that is not OpenAPI and not HTML falls through to the HTML branch and typically yields no content.) The HTML branch first looks for a Markdown alternate (§4.13), then renders if the render mode says so (§4.15), then converts (§4.3).

### 4.3 HTML → Markdown

1. Parse with **Jsoup** (`Jsoup.parse(html, url)`).
2. Remove `nav`, `footer`, `script`, `style`, `header`, `aside`, `noscript`, `template`, `button` elements and ARIA `navigation` / `banner` / `contentinfo` / `complementary` / `search` regions. Also remove elements whose class or id words (split on `-`, `_`, `:`, `/`) start with `sidebar`, `sidenav`, `breadcrumb`, `navbar`, or equal `toc`, unless they contain `main`, `article`, `[role=main]` or `h1`. (Link extraction, §4.7, still uses the full page.)
3. Convert `<body>` to Markdown with **flexmark-java** `FlexmarkHtmlConverter` (ATX headings, inline links kept, tables to GFM tables).
4. Chunk (§4.5).
5. Before chunking, detect API viewers (§4.6.3) and index each resolved spec as separate OpenAPI records under the spec URL.

Tests assert structure (headings, links, code blocks preserved; removed elements absent), not exact text.

### 4.4 Plain text / Markdown responses

Extract embedded specs (§4.6.4), then chunk the rest of the body.

### 4.5 Chunking

- Tokenizer: **JTokkit** `cl100k_base`.
- `maxTokens = 200`, `overlapTokens = 40`. Both are constants in `Chunker`. Chunks this size fit the embedding model's 256-token input (§3.4) in the normal case, so the whole chunk counts toward its embedding.
- Split on `"\n\n"`, trim, drop empties.
- Greedily pack paragraphs into the current chunk while its token count stays ≤ 200; join with `"\n\n"`.
- When a chunk is emitted, the next chunk starts with an **overlap prefix**: the last 40 tokens of the emitted chunk, decoded to text, with any leading partial word dropped (cut at the first whitespace), followed by `"\n\n"`. The prefix counts toward the next chunk's 200-token budget.
- A paragraph that doesn't fit even into an empty chunk (> 200 tokens): flush the current chunk, then split the paragraph into token windows of 200 with a stride of 160 (so consecutive windows share 40 tokens), decoded back to text. The last window carries over as the start of the next chunk as normal.
- No overlap prefix is added before the first chunk of a source, and a chunk is never made only of overlap text: if nothing new follows the prefix, the prefix is dropped.
- A source that fits in one chunk produces exactly one chunk, with no overlap.

### 4.6 OpenAPI / Swagger

Specs are handled as `kotlinx.serialization.json.JsonElement` trees. YAML (uploads) is parsed with **snakeyaml-engine** and converted to `JsonElement`.

#### 4.6.1 Operation → document

For each `path` × `method` in `paths` where method ∈ {get, post, put, patch, delete}:

```
# {METHOD} {path}
**API:** {info.title}
**Tags:** {tags joined ", "}            (if any)
**Summary:** {summary}                  (if any)
{description}                           (if any)
**Parameters:**                         (if any)
- {name} ({in}): {description}
**Request Body:**                       (if any)
{schema text}
**Response:**                           (first 2xx response with content)
{schema text}
```

Lines joined with `\n`, absent sections omitted. Record: `chunkIndex = -1`, `isOpenapi = true`, `apiPath`, `apiMethod`. When `info.title` is missing or blank, `{info.title}` is the source's first Markdown `# ` heading (if any).

#### 4.6.2 Schema → text

- Resolve `$ref` of form `#/components/schemas/<Name>`; other refs left unresolved.
- Recurse into `allOf`/`anyOf`/`oneOf`, object `properties`, array `items`.
- Property line: `{indent}- {name}{"*" if required} ({type})[: description]`; indent = two spaces × depth; arrays as `array[itemType]`; missing type with `properties` → `object`.
- Max depth 4; cycle protection via a visited set of ref names / object identities.
- For request/response `content`, use the first media type with a schema.

#### 4.6.3 API viewer discovery

Spec URLs are collected from the page (static or rendered HTML) in this order, deduplicated, each resolved against the page URL unless noted:

| Viewer | Where the spec URL is |
|---|---|
| Redoc | `<redoc spec-url="…">`, or `Redoc.init("…"` / `Redoc.init('…'` in an inline script |
| RapiDoc | `<rapi-doc spec-url="…">` |
| Scalar | `<script id="api-reference" data-url="…">` |
| Stoplight Elements | `<elements-api apiDescriptionUrl="…">` |
| Swagger UI | the steps below |

Swagger UI:

1. Find `<a href>` whose absolute URL (fragment stripped) matches `/swagger/index\.html$`.
2. For each, with `base` = URL minus last path segment and `apiBase` = `scheme://host[:port]`:
   - Fetch `{base}/swagger-initializer.js`; regex `url:\s*["']([^"']+)["']`; if matched and not containing `petstore` → `[resolve(apiBase, match)]`.
   - Else fetch `{base}/index.js`; regex `JSON\.parse\('(.+?)'\)`; parse JSON; every `urls[].url` resolved against `apiBase`.
3. Fetch each spec; if `isOpenapi`, index under the spec URL. (Applies to all viewers above.)

#### 4.6.4 Embedded specs

Documentation pages often embed an OpenAPI document in a code block (for example Apidog's per-endpoint Markdown pages). This is always detected, for every text that is chunked: plain-text and Markdown responses (§4.4), Markdown alternates (§4.13), Markdown converted from HTML (§4.3, static or rendered) and text extracted from uploaded files (§4.11).

1. Scan the text for fenced code blocks (a line starting with three or more `` ` `` or `~`, closed by a line with the same character repeated at least as many times). The info string (language) is ignored, because converted HTML often carries meaningless class names there.
2. A block is a spec if its content contains `openapi` or `swagger` and `paths`, parses as JSON or else as YAML (§4.6), the result satisfies `isOpenapi` (object with `paths` and `openapi` or `swagger`), and it yields at least one operation (§4.6.1). A schema-only document (no operations) stays in the text, so its content is still indexed.
3. Each spec block yields operation records (§4.6.1) under the **source** URL, with IDs per §3.3.3. Operations from several blocks of one source are merged; on duplicate IDs the first wins.
4. Spec blocks are removed from the text; the remainder is chunked as usual (§4.5) and stored under the same source URL, next to the operations. If the remainder is blank or consists only of Markdown headings (lines starting with `#`), only operations are stored: the heading already appears in each operation as its title fallback, and a heading-only chunk would outrank the operations in search.

A source with both kinds of records counts as OpenAPI in `sources` (§3.3.7, `is_openapi = true`), and its link extraction and crawling are unchanged (only responses that *are* specs stop link following, §4.8).

### 4.7 Link extraction

- **HTML:** Jsoup; remove `footer` and `header`; for each `a[href]` take `abs:href`, strip `#fragment`; keep same host (and port) and `http`/`https`; deduplicate preserving order.
- **Plain text / Markdown:** regex `\[[^\]]*\]\((https?://[^)]+)\)`; **not** restricted to same domain. URLs found this way are **leaves**: indexed, but their links are not followed (prevents explosion from `llms.txt`-style indexes).

### 4.8 `indexTree(url, maxDepth = 2, force = false, onProgress)`

BFS, depth 0 at start URL.

```
visited = {}, leaves = {}, queue = [(url, 0)]
indexed = skipped = failed = blocked = 0
store.writeSession(ns) {
  while queue not empty:
    ensureActive()                                   // coroutine cancellation point
    (u, d) = queue.removeFirst()
    if u in visited: continue
    visited += u; isLeaf = u in leaves
    if !force && store.hasSource(ns, u):
        skipped++; onProgress("[skipped] $u")
        if !isLeaf && d < maxDepth: fetch u; if Ok, enqueue its links
        continue
    page = when (val r = fetch(u)) {
        is Ok -> r.page
        Blocked -> { blocked++; onProgress("[blocked] $u"); continue }
        Failed -> { failed++; onProgress("[failed] $u"); continue }
    }
    result = try indexResponse(u, page) catch (e: Exception, not Cancellation) { failed++; onProgress("[failed] $u"); continue }
    if result.ok: indexed++; onProgress("[indexed] $u")
    if !isLeaf && d < maxDepth && !result.isOpenapi: enqueue links of page
}
return "Indexed $indexed pages ($skipped skipped, $failed failed, $blocked blocked by robots.txt) starting from $url"
```

- Progress messages use the exact prefixes `[indexed] `, `[skipped] `, `[failed] `, `[blocked] `.
- Requests are paced by the rate limiter (§4.1.2), so a crawl of N pages on one origin takes at least (N − 1) × interval.
- `onProgress: suspend (String) -> Unit`. MCP wires it to logging notifications; the TUI to the history entry's live log.
- Cancellable via coroutine cancellation; pages already committed stay.
- `render` (§4.15) applies to every HTML page of the crawl; when a page is rendered, its links are taken from the rendered DOM.
- Before the BFS, well-known spec paths on the start URL's origin are probed (§4.14). Each spec found is indexed under its URL (skipped if already indexed and `force` is false), reported as `[indexed] {specUrl}` / `[skipped] {specUrl}`, and counted in `indexed` / `skipped`. Paths that are missing produce no progress line.
- When a page is indexed from its Markdown alternate (§4.13), its links for the crawl still come from the HTML page.
- Full signature: `indexTree(url, maxDepth = 2, force = false, render = session default, onProgress)`.

### 4.9 `discoverLinks(url, maxDepth = 2, onProgress)`

Same BFS and link rules, writes nothing, requires no namespace. Takes `render` (§4.15): rendered pages contribute the links of their rendered DOM. Every visited URL (including start) that robots.txt allows is appended to the result and passed to `onProgress(url)`; disallowed URLs are left out and not followed. Rate limiting applies. Pages at `depth == maxDepth` and leaves are not fetched. Returns ordered list.

### 4.10 `indexPage(url, render = session default)`

Fetch, `indexResponse`, then build the result:

- `Indexed {n} chunks from {url}`, `Indexed {n} operations from {url}`, or `Indexed {n} operations and {m} chunks from {url}` when a page has embedded specs (§4.6.4) and other text,
- followed by ` (Markdown version: {altUrl})` when the Markdown alternate was used (§4.13), or ` (rendered)` when the page was rendered (§4.15),
- plus `\n  + {n} operations from {specUrl}` per Swagger spec indexed,
- plus `\n  (JavaScript rendering unavailable: {reason})` when rendering was requested but no browser could be started (the static HTML was indexed instead),
- failures: `Failed to fetch {url}` / `Blocked by robots.txt: {url}` / `No content extracted from {url}`.

### 4.11 File indexing

`sourceUrl = "file://$namespace/$filename"`. By extension (case-insensitive):

| Extension | Handling |
|---|---|
| `.json` / `.yaml` / `.yml` | Parse. If object with `paths` and (`openapi` or `swagger`) → OpenAPI documents. Else index as text: JSON pretty-printed with 2-space indent; YAML raw text. |
| `.pdf` | **Apache PDFBox** `PDFTextStripper`, page by page, joined with `\n`. |
| `.docx` | **Apache POI** `XWPFDocument`, non-empty paragraph texts joined with `\n`. |
| `.xlsx` | **Apache POI** `XSSFWorkbook`; per sheet `# {sheetName}`, then each row's non-blank cells (formula cells use cached value, via `DataFormatter`) joined with `\t`; empty rows skipped. |
| `.txt` / `.md` | Read as UTF-8. |
| `.doc` | Reject: `.doc is not supported — convert to .docx first.` |
| other | Reject: `Unsupported file type: {suffix}` |

Result strings: `Indexed {n} chunks from {name}` / `Indexed {n} operations from {name}` / `Indexed {n} operations and {m} chunks from {name}` (embedded specs, §4.6.4) / `No content extracted from {name}`. Parse exceptions (corrupt PDF, invalid YAML) → `Failed to read {name}: {message}` and the file is removed.

### 4.12 Re-indexing uploaded documents (`reindexDocuments(filename?)`)

Rebuilds search records from files already stored in `data/uploads/<ns>/`, without re-uploading. Main use: after `clear_index`, which removes records but keeps files.

- `filename` given → re-index that file (sanitized as in §3.5). Missing → `File {filename} not found`.
- `filename` omitted → re-index every stored file in the namespace, sorted by name, sequentially.
- Each file goes through §4.11 exactly as an upload would, replacing its existing records (§3.3.5), so it is safe to run on files that are already indexed.
- Failure on one file (unsupported, no content, parse error) is reported for that file and does not stop the rest. The stored file is **kept** on failure, and its old records are left untouched.
- Result: one line per file, in the §4.11 result strings, followed for the all-files case by a summary `Re-indexed {ok} of {total} documents.` No stored files → `No documents to re-index.`
- Cancellable between files.

### 4.13 Machine-readable alternates

Many documentation platforms publish an LLM-friendly Markdown version of every page. When a fetched page is HTML, the indexer prefers that version.

**Lookup, in order:**

1. `<link rel="alternate" type="text/markdown" href="…">` in the page's `<head>`, resolved against the page URL. Same origin only.
2. The origin's `llms.txt` (`{origin}/llms.txt`): if it lists a Markdown link whose URL, with a trailing `.md` removed, equals the page URL (both with fragment stripped and trailing `/` ignored), that link is the alternate.

**`llms.txt` handling:** fetched at most once per origin per process and cached like robots.txt (24 h; 4xx or a non-text response → no entries; 5xx, timeout or network error → no entries, retried after 5 min). Parsed with the Markdown link regex of §4.7; only same-origin links ending in `.md` are kept. The fetch goes through robots.txt and the rate limiter. Size limit 2 MiB.

**Using an alternate:** fetch it (robots + rate limiter). If the result is `Ok`, plain text (§4.2) and non-blank, chunk its body (§4.4–4.5) and store the records under the **page** URL, not the alternate's URL, so references point at the human-readable page. Otherwise fall back to the normal HTML path (§4.15, §4.3). API viewers (§4.6.3) are still detected on the HTML page.

**Effect on crawling:** links for `index_tree` / `discover_links` are always taken from the HTML (or rendered) page, never from the alternate. Indexing an `llms.txt` URL directly keeps working as in §4.7 (its links are leaves).

There is no option to disable alternates.

### 4.14 Well-known OpenAPI paths

At the start of `index_tree`, the following paths are fetched on the start URL's origin, in order: `/openapi.json`, `/openapi.yaml`, `/swagger.json`, `/v3/api-docs`, `/swagger/v1/swagger.json`. Each request goes through robots.txt and the rate limiter (so this adds up to 5 × interval to a crawl). A response that is `Ok` and `isOpenapi` (§4.2) is indexed as OpenAPI records under its URL (§4.8). Anything else is ignored silently. `index_page` and `discover_links` do not probe.

### 4.15 JavaScript rendering

Some sites deliver an almost empty HTML shell and build the content with JavaScript. Rendering loads such pages in headless Chrome and indexes the resulting DOM.

**Render mode** (`never` | `auto` | `always`), per operation:

| Mode | Behavior |
|---|---|
| `never` | Never render. |
| `auto` | Render an HTML page only if it is *thin*: after the removals of §4.3 step 2, the body's visible text has fewer than 200 non-whitespace characters. |
| `always` | Render every HTML page. |

Default: `never`. The process default is set with `--render MODE` (CLI, §8.12) or env `SCRAPER_RENDER`. `index_page`, `index_tree` and `discover_links` take an optional `render` argument that overrides it. Rendering applies only to the HTML branch, after the Markdown alternate lookup (§4.13): a page with a usable alternate is never rendered. OpenAPI and plain-text responses are never rendered.

**Rendering one page:**

1. The page URL has already been fetched statically (robots-checked, rate-limited, redirects followed). The browser navigates to the final URL of that fetch, so no second rate-limiter slot is used for the document itself.
2. Requests made by the page are intercepted (CDP `Fetch` domain):
   - `data:` and `blob:` URLs: allowed.
   - Images, media, fonts and stylesheets: blocked (not needed for text).
   - Other documents (navigations away, frames): blocked.
   - Scripts, XHR/fetch and other subresources over `http`/`https`: allowed if robots.txt allows the URL for its origin (§4.1.1); not rate-limited (they are part of loading one page, not crawling).
3. Wait for the `load` event, then until no request has been in flight for 500 ms, capped at 15 s from navigation start.
4. Read `document.documentElement.outerHTML`. This HTML goes through §4.3, §4.6.3 and §4.7 in place of the static HTML.
5. Close the tab.

Renders run one at a time per process. A render that fails or times out falls back to the static HTML (logged, not counted as a failure).

**Browser process:** one per process, started lazily on the first render and reused. Flags: `--headless`, `--remote-debugging-port=0`, `--remote-debugging-address=127.0.0.1`, `--user-data-dir=<new temp dir>`, `--no-first-run`, `--no-default-browser-check`, `--disable-extensions`, `--disable-sync`, `--disable-background-networking`, `--disable-gpu`, `--mute-audio`. The DevTools WebSocket URL is read from the browser's stderr (`DevTools listening on ws://…`). On session close the browser is terminated and the temp profile deleted. If the browser exits, the next render starts a new one.

If no browser can be started (none found and download failed or disabled), rendering is unavailable for that operation: pages are indexed from static HTML and the result notes it (§4.10). `index_tree` emits one progress line `[failed] JavaScript rendering unavailable: {reason}` and does not count it.

#### 4.15.1 Locating a browser

In order:

1. `--chrome PATH` (CLI) or env `SCRAPER_CHROME`: use that executable; error if it does not exist.
2. An installed browser: on macOS `/Applications/Google Chrome.app/Contents/MacOS/Google Chrome`, `/Applications/Chromium.app/Contents/MacOS/Chromium`, `/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge`; on Linux, the first of `google-chrome`, `google-chrome-stable`, `chromium`, `chromium-browser`, `microsoft-edge` on `PATH`; on Windows (best-effort), the standard Program Files locations.
3. Download Chrome for Testing `chrome-headless-shell` for the platform (`mac-arm64`, `mac-x64`, `linux64`, `linux-arm64`, `win64`) from `https://storage.googleapis.com/chrome-for-testing-public/{version}/{platform}/chrome-headless-shell-{platform}.zip`, with the version pinned in code and the SHA-256 of each platform's zip pinned in code. Download to a temp file, verify, extract into `data/browsers/chrome-headless-shell-{version}/`, move into place atomically, set the executable bit. Failure → `Failed to download browser: {reason}`. The TUI shows `Downloading browser (first run)…` with byte progress. Set `SCRAPER_NO_BROWSER_DOWNLOAD=1` to skip this step.

---

## 5. Search

### 5.1 `searchDocs(query, nResults = 5)`

1. No namespace → error `No namespace selected. Call use_namespace(name) first.`
2. Empty namespace → error `Namespace is empty. Call index_page(url) first.`
3. `k = min(max(nResults, 1), count)`.
4. Embed query, `store.query(ns, vector, k)`.
5. Relevance per §3.3.6; drop hits with relevance ≤ 0.
6. Result:

```kotlin
@Serializable data class SearchResult(val text: String, val source_url: String, val relevance_score: Double)
@Serializable data class SearchResponse(val results: List<SearchResult>, val references: List<String>)
```

`references` = unique `source_url`s in first-seen order. Errors are `{"error": "<message>"}` (sealed `Result` type internally).

---

## 6. MCP server

Library: official **Kotlin MCP SDK** (`io.modelcontextprotocol:kotlin-sdk`). Server name `scraper`, version from build. Transport: stdio. Capabilities: `tools`, `logging`.

Startup: build `Session` (data dir, store, embedder, renderer), start the MCP transport, then immediately call `embedder.warmUp()` in a background coroutine. The warm-up never delays the MCP `initialize` handshake or tools that don't embed (namespace tools, `discover_links`, `list_*`, `clear_index`, `delete_document`). The browser is never started at startup; it starts on the first render (§4.15). Shutdown (stdin EOF / signal): cancel a running warm-up (a partial download is left as a temp file and discarded), stop the browser if running, close Lucene handles, close HTTP client.

Tools that embed (`index_page`, `index_tree`, `upload_document`, `reindex_documents`, `search_docs`) wait up to **20 s** for the warm-up. If it is still running after that, the tool returns without doing any work:

- `Search model is still downloading ({percent}% of {total} MB). Try again in a moment.` (download phase)
- `Search model is still loading. Try again in a moment.` (load phase)

For `upload_document`, the file is not stored in that case. If the warm-up failed, the tool returns `Failed to download embedding model: {reason}`, and the next embedding tool call retries.

### 6.0 Progress notifications

When a `tools/call` request carries `_meta.progressToken`, the server sends `notifications/progress` with that token while the tool runs (in addition to any logging notifications). `progress` increases with every notification.

| Tool | When | `progress` / `total` | `message` |
|---|---|---|---|
| `index_tree` | each progress line (§4.8) | lines so far / — | `{n} · {line}` (e.g. `12 · [indexed] https://…`) |
| `discover_links` | each URL found | URLs so far / — | the URL |
| `reindex_documents` | each file | files done / files total | the file's result line |
| embedding tools (`index_page`, `index_tree`, `upload_document`, `reindex_documents`, `search_docs`) | every second while waiting for the model warm-up | seconds waited / — | `Downloading search model… {percent}%` or `Loading search model…` |

Counts after a warm-up wait continue from the last value sent (and `total` is shifted by the same amount), so `progress` never decreases. Without a progress token nothing is sent. Notifications are best-effort: a failure to send one never fails the tool.

### 6.1 Result encoding

- `String` results → one `TextContent` with the string.
- List/object results → one `TextContent` containing the JSON (kotlinx.serialization, field names as listed below), and the same object as `structuredContent` with an `outputSchema` if the SDK version supports it.
- Errors from core are returned as normal results (not `isError`), so assistants see the guidance text. Unexpected exceptions → `isError = true` with the message.

Tools needing a namespace, when none is active, return `No namespace selected. Call use_namespace(name) first.` (string tools) or `{"error": "…"}` (dict tools); `list_indexed_pages` and `list_documents` return `[]`.

### 6.2 Tool reference

Input schemas are JSON Schema objects; all parameters listed without default are required, except those marked optional. `render` is declared as `{"type": "string", "enum": ["never", "auto", "always"]}`; omitted means the process default (§4.15). An invalid value returns `Invalid render mode '{value}'. Use never, auto or always.`

| # | Tool | Parameters | Returns | Behavior |
|---|---|---|---|---|
| 1 | `create_namespace` | `name: string` | string | Validate (§3.2); create if missing; set active. → `Namespace '{name}' created and is now active.` / `Invalid name '{name}'. Use 3-63 chars, alphanumeric + hyphens/underscores only.` Idempotent. |
| 2 | `use_namespace` | `name: string` | string | → `Using namespace '{name}'.` / `Namespace '{name}' does not exist. Call create_namespace('{name}') first.` |
| 3 | `delete_namespace` | `name: string` | string | Delete index dir + uploads; clear active if it was active. → `Namespace '{name}' deleted.` / `Namespace '{name}' does not exist.` |
| 4 | `list_namespaces` | — | `string[]` | Sorted names. |
| 5 | `current_namespace` | — | string | Active name or `No namespace selected.` |
| 6 | `index_page` | `url: string`, `render: string` (optional, `never`/`auto`/`always`) | string | §4.10. |
| 7 | `index_tree` | `url: string`, `max_depth: integer = 2`, `force: boolean = false`, `render: string` (optional) | string | §4.8. Each progress line sent as a logging notification (level `info`, logger `index_tree`). Returns summary. |
| 8 | `discover_links` | `url: string`, `max_depth: integer = 2`, `render: string` (optional) | `string[]` | §4.9. No namespace required. |
| 9 | `list_indexed_pages` | — | `{url, chunks, is_openapi}[]` | §3.3.7. Includes `file://` sources. |
| 10 | `clear_index` | — | string | Delete all records; uploaded files kept. → `Deleted {n} documents from index.` / `Index already empty.` |
| 11 | `upload_document` | `filename: string`, `content_b64: string` | string | Base64-decode (reject invalid: `Invalid base64 content`), save (§3.5), index (§4.11). |
| 12 | `list_documents` | — | `{name, size, content_type, indexed}[]` | Files in uploads folder, sorted by name; `indexed` = the namespace has records for `file://{ns}/{name}`; `content_type` via `URLConnection.guessContentTypeFromName` with a fallback table for `.md`, `.yaml`, `.yml`, `.docx`, `.xlsx`; default `application/octet-stream`. |
| 13 | `delete_document` | `filename: string` | string | Delete records for `file://{ns}/{filename}` and the file. → `Deleted {filename}` / `File {filename} not found`. |
| 14 | `search_docs` | `query: string`, `n_results: integer = 5` | `SearchResponse` | §5.1. |
| 15 | `reindex_documents` | `filename: string` (optional) | string | §4.12. Omit `filename` to re-index all uploaded documents. |

### 6.3 Tool descriptions

Registered verbatim as each tool's `description` (shown to assistants):

| Tool | Description |
|---|---|
| `create_namespace` | Create a new namespace and switch to it immediately. |
| `use_namespace` | Set the active namespace for this session. |
| `delete_namespace` | Delete a namespace and all its indexed data. |
| `list_namespaces` | List all existing namespaces. |
| `current_namespace` | Return the active namespace name, or a message if none is set. |
| `index_page` | Fetch a documentation page and add it to the current namespace index. Set render to auto or always for pages built with JavaScript. |
| `index_tree` | Fetch a documentation site and recursively index all pages on the same domain. Set render to auto or always for sites built with JavaScript. |
| `discover_links` | Discover all pages reachable from a URL within max_depth hops on the same domain. Set render to auto or always for sites built with JavaScript. |
| `list_indexed_pages` | List all pages currently in the active namespace index. |
| `clear_index` | Delete all documents from the active namespace index. |
| `upload_document` | Upload a document to the current namespace and index it for search. content_b64 must be base64-encoded file content. |
| `list_documents` | List uploaded documents in the current namespace. |
| `delete_document` | Delete an uploaded document from the current namespace and remove it from the index. |
| `reindex_documents` | Re-index uploaded documents in the current namespace from their stored files. Pass filename to re-index one document; omit it to re-index all. Use after clear_index. |
| `search_docs` | Search the active namespace. Returns relevant chunks with source URLs and a deduplicated references list. |

### 6.4 Client configuration

Build once: `./gradlew installDist`. Then, e.g. Claude Desktop:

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

The `mcp` subcommand starts only the MCP server. Requires a JDK/JRE 25 on `PATH` or `JAVA_HOME` (the launcher script uses it). If none is found, the launcher prints an error to stderr and exits (§10, Java check); MCP clients show this in their server logs.

---

## 7. TUI — overview

### 7.1 Technology

- **Lanterna 3.x** GUI layer: `MultiWindowTextGUI` with one full-screen main `BasicWindow` (hints `FULL_SCREEN`, `NO_DECORATIONS`) plus modal dialogs.
- Terminal: `DefaultTerminalFactory().setForceTextTerminal(true)` — never fall back to the Swing emulator; if stdin is not a TTY, exit with `scraper tui requires an interactive terminal`.
- GUI thread: `SeparateTextGUIThread`. A coroutine dispatcher `Dispatchers.Gui` posts to `textGUI.guiThread.invokeLater`. Rule: **widgets are touched only on `Dispatchers.Gui`**; core calls run in an app `CoroutineScope(SupervisorJob() + Dispatchers.Default)`.
- Minimum size 80×24; smaller shows a centered `Terminal too small (need 80×24)` label until resized (`TerminalResizeListener`).
- Themes: two `SimpleTheme`s (dark default, light), toggled with `ctrl+t`. With `NO_COLOR` set, use a monochrome theme relying on bold/reverse.
- Icons: ASCII by default (`[pdf]`, `[doc]`, `[xls]`, `[api]`, `[txt]`) because Lanterna's width handling of emoji is unreliable; `--emoji` opts in.
- Mouse: Lanterna mouse capture (`MouseCaptureMode.CLICK_RELEASE`) enabled for focus/click on lists and tabs; everything is keyboard-reachable regardless.

### 7.2 Custom components

Lanterna lacks several widgets the design needs; these are built in `scraper.tui.components`:

| Component | Built on | Purpose |
|---|---|---|
| `TreeView<T>` | `AbstractInteractableComponent` | Expandable tree with lazy children, selection, key handling (Pages pane). |
| `MarkdownView` | `AbstractInteractableComponent` + flexmark parser | Read-only, scrollable, word-wrapped Markdown: headings bold/colored, emphasis, inline code and fenced code (dim background), lists with bullets, block quotes, links underlined with URL collected for `o`/`y`. |
| `LogView` | `AbstractComponent` | Append-only, max-height, auto-scrolling, per-line color (progress logs). |
| `Spinner` | `Label` + ticker coroutine | Braille spinner at 100 ms. |
| `TabBar` | `Panel` of `Label`s | Tool selection. |
| `StatusBar` | `Panel` | Activity, counts, key hints. |
| `HistoryList` | `Panel` in a scrollable container | Collapsible entries (§8.7). |
| `CommandPalette` | `DialogWindow` + `TextBox` + `ActionListBox` | Fuzzy-filtered action list. |
| `ScrollPanel` | `Panel` + manual offset | Vertical scrolling for history and viewer (Lanterna has no general scroll container). |

### 7.3 Capability map

| Capability | MCP tool | TUI |
|---|---|---|
| Create namespace | `create_namespace` | Namespaces pane `n` → input dialog |
| Switch namespace | `use_namespace` | Namespaces pane `enter` |
| Delete namespace | `delete_namespace` | Namespaces pane `d` → confirm dialog |
| List namespaces | `list_namespaces` | Namespaces pane |
| Current namespace | `current_namespace` | Highlight + header + status bar |
| Index page | `index_page` | Tool `Index Page` |
| Index tree | `index_tree` | Tool `Index Tree`, depth + force, live log |
| Discover links | `discover_links` | Tool `Discover`, depth, live list |
| List indexed pages | `list_indexed_pages` | Pages pane `TreeView` |
| Clear index | `clear_index` | Pages pane `C` → confirm |
| Upload document | `upload_document` | Documents pane `u` → upload dialog; pasted paths |
| List documents | `list_documents` | Documents pane |
| Delete document | `delete_document` | Documents pane `d` → confirm |
| Re-index documents | `reindex_documents` | Documents pane `r` (selected) / `R` (all) |
| Search | `search_docs` | Tool `Search` |
| View stored content | — | `v` in-app viewer (§8.8); `o` opens source externally |

---

## 8. TUI — detailed design

### 8.1 Layout

```
┌ Scraper ─ ns: payments-api ──────────────────────────────────────── ? help ┐
│┌ Namespaces ───────────┐│ [Search]  Index Page  Index Tree  Discover       │
││  my-docs              ││ Search passages in the indexed content           │
││● payments-api         ││ ┌──────────────────────────────────────────────┐ │
││  team_notes           ││ │ How do refunds work?                         │ │
││ n new  d delete       ││ └──────────────────────────────────────────────┘ │
│├ Documents (3) ────────┤│  Results [5]                    (fields per tool) │
││[pdf] refunds.pdf 12KB ││──────────────────────────────────────────────────│
││[api] openapi.yaml 40KB││ ▾ SEARCH  How do refunds work?        3 results  │
││ u upload  d delete    ││   #1 ████████░░ 0.81  docs.example.com/refunds   │
│├ Indexed Pages (128) ──┤│   Refunds are issued via POST /refunds …         │
││▾ docs.example.com     ││   #2 ██████░░░░ 0.64  …/api/refunds (API)        │
││  ▸ guides/            ││ ▸ INDEX TREE  https://docs… · depth 2   ✓ done   │
││  ▾ api/               ││ ▸ DISCOVER    https://docs… · depth 1   42 links │
││     charges  · 4      ││                                                  │
││     refunds  API · 12 ││                                                  │
│└───────────────────────┘│                                                  │
└ ● idle │ 3 docs · 128 pages · 1,904 chunks │ tab focus · ctrl+p palette ───┘
```

Implemented as a root `Panel(BorderLayout)`:

- **TOP — header:** title, active namespace or `no namespace`, `? help`. A yellow banner line appears under it while a write is blocked by another process (§2.2).
- **LEFT — sidebar:** `Panel(LinearLayout VERTICAL)` with three bordered panes; default width 32 columns, `[`/`]` resize between 24 and 60, `ctrl+b` hides/shows. Namespaces and Documents panes size to content (max 10 rows each, scroll beyond); Pages pane fills the rest.
- **CENTER — main:** `TabBar`, input area, separator, `HistoryList`.
- **BOTTOM — status bar.**

### 8.2 Focus and global keys

Global keys are handled in `BasicWindow.addWindowListener(onUnhandledInput / onInput)` before focused components where noted.

`tab` / `shift+tab` cycle focus: Namespaces → Documents → Pages → TabBar → Input → History.

| Key | Action |
|---|---|
| `alt+1`…`alt+4` (always); `1`…`4` when focus is not a text box | Tool Search / Index Page / Index Tree / Discover |
| `/` (not in a text box) | Focus input |
| `ctrl+p` | Command palette: all actions + `Switch namespace: <name>` |
| `ctrl+b` | Toggle sidebar |
| `[` / `]` | Shrink / grow sidebar |
| `ctrl+r` | Refresh namespaces, documents, pages |
| `ctrl+t` | Toggle theme |
| `escape` | Cancel running operation if one is running and focus is input/history; else close dialog / move focus to history |
| `?` / `F1` | Help dialog listing all bindings |
| `ctrl+q` / `ctrl+c` | Quit (confirm if an operation is running) |

Single-letter pane keys only apply when that pane has focus and no text box is focused. (`q` is not a global quit, so typing `q` into the input is safe.)

### 8.3 Namespaces pane

- `ActionListBox` of namespaces, sorted; active marked `●` and highlighted; incompatible ones (§3.3.1) dimmed with `!`.
- `↑`/`↓`/`j`/`k` move; `enter` → `use_namespace`, then refresh Documents/Pages panes, header, counts.
- `n` → `TextInputDialog` "New namespace" with a validator implementing §3.2; invalid input shows the exact core error text and blocks OK. On success the namespace becomes active.
- `d` → confirm dialog `Delete namespace "<name>"? This removes all indexed data and uploaded files.` Buttons `No` (default focus) / `Yes`. `escape` = No.
- Empty state: `No namespaces yet` (the pane footer already shows `n new`).
- With no active namespace, Documents/Pages panes show `Select a namespace`; tools that need one show that hint instead of submitting.

### 8.4 Documents pane

- `Table`-like list: icon, name (ellipsized), human-readable size right-aligned; title shows count. Files with `indexed = false` are dimmed with a `not indexed` tag, and the title adds `· {n} not indexed`.
- `u` → **Upload dialog**:
  - Path `TextBox` (multi-line) accepting typed or pasted paths, one per line; `~` expanded; quoted paths and backslash-escaped spaces (as terminals paste on drag-and-drop) unescaped.
  - `Browse…` button opens Lanterna `FileDialog` (repeatable to add files), filtered display of supported extensions (`.pdf .docx .xlsx .json .yaml .yml .txt .md`).
  - `Upload` copies each file into uploads and indexes it, sequentially, with a per-file status line (`… indexing`, `✓ Indexed 12 chunks from x.pdf`, red error). Dialog stays open until closed so errors remain visible.
- `d` → confirm `Delete "<name>"? Its search entries will be removed.` → `delete_document`.
- `enter` / `v` → viewer (§8.8). `o` → open with system default app (`open` on macOS, `xdg-open` on Linux, `Desktop.open` fallback where available).
- `r` → re-index the selected document (`reindex_documents(filename)`); no confirm. `R` → confirm `Re-index all {n} documents in "<ns>"?` → `reindex_documents()`. Both run as the current operation (§8.10, `escape` cancels) and add a **Re-index** history entry (§8.7) with one status line per file (errors red) and the summary.
- After upload/delete/re-index: refresh Documents and Pages panes and counts.

### 8.5 Indexed Pages pane

- `TreeView` from `list_indexed_pages()`; title shows page count.
- Grouping: top level = host (with port if non-default); `file://` sources grouped under `Uploaded files`; then path segments as folders; last segment (or host for `/`) as leaf label. URLs that fail to parse are skipped.
- Leaf suffix: `API` for OpenAPI sources, dim `· {chunks}`.
- Folders collapsed by default; children built lazily on expand (handles 10,000+ sources).
- Keys: `→`/`l` expand, `←`/`h` collapse/parent, `enter`/`v` on leaf → viewer, `o` → open URL in browser, `y` → copy URL, `f` → filter box (substring on URL; matching leaves shown with ancestors expanded), `C` → confirm `Clear all indexed content in "<ns>"? Uploaded files stay on disk; press R in Documents to re-index them.` → `clear_index`.
- Opening and copying: browser via `open`/`xdg-open`/`Desktop.browse`; clipboard via `pbcopy` (macOS), `wl-copy` or `xclip -selection clipboard` (Linux), else status-bar message `No clipboard tool found`.

### 8.6 Tool bar and input area

Tabs: **Search** (default), **Index Page**, **Index Tree**, **Discover**. `←`/`→` when TabBar focused, number keys, or click.

| Tool | Hint | Placeholder | Extra fields | Needs namespace |
|---|---|---|---|---|
| Search | Search passages in the indexed content | `Search…` | Results (1–50, default 5) | yes |
| Index Page | Index a single documentation page | `https://docs.example.com/page` | JS | yes |
| Index Tree | Recursively index a full documentation site | `https://docs.example.com/` | Depth (1–10, default 2), Force `CheckBox`, JS | yes |
| Discover | Discover all reachable links on a domain | `https://docs.example.com/` | Depth (1–10, default 2), JS | no |

**JS** is a `ComboBox` with `never` / `auto` / `always` (§4.15), initialized from the process default and shared by the three tools. While a render downloads the browser, the status bar shows `Downloading browser (first run)… {done}/{total} MB`.

- Input is a single-line `TextBox`; placeholder drawn by a custom renderer when empty and unfocused. Numeric fields are `TextBox` with digit-only validation pattern and clamping.
- `enter` submits; whitespace-only ignored; input cleared after submit.
- URL tools require `http://` or `https://`; otherwise inline red hint, no submit.
- Input history per tool with `↑`/`↓` in the input (last 50, persisted, §8.9).
- One operation at a time: while running, input and submit are disabled, status bar shows spinner + operation name. `escape` cancels.
- Depth > 3 shows dim `Large depths can crawl many pages.`

### 8.7 History list

Newest on top, session-only. Each entry:

**Header:** tool label (Search cyan, Index Page green, Index Tree yellow/orange, Discover magenta, Re-index blue), query/URL truncated, ` · depth N` where applicable, right-aligned summary:

| State | Summary |
|---|---|
| running | spinner (Index Tree: live `indexed/skipped/failed/blocked` counters) |
| error | `✗ error` (red) |
| cancelled | `⊘ cancelled` |
| Search done | `{n} results` |
| Index Page / Tree done | `✓ done` |
| Discover done | `{n} links` |
| Re-index done | `{ok}/{total} re-indexed` (red if any failed) |

**Body:**

- **Search:** per result `#{i}` with a 10-cell score bar (`████████░░ 0.81`), source URL, text in `MarkdownView` clamped to 8 lines (`enter` expands); references footer.
- **Index Page:** the result string verbatim.
- **Index Tree:** `LogView` (max 10 rows, auto-scroll while running): `[failed]` red, `[blocked]` yellow, `[skipped]` dim, `[indexed]` default. On completion the summary line appears above the log and the Pages pane refreshes.
- **Discover:** live URL list; done → full list with count.

**Interaction:** `↑`/`↓` between entries, `space`/`enter` toggles collapse; all but the newest start collapsed and dimmed. Inside an entry, `tab` steps through its URLs; on a URL `o` opens, `y` copies, `v` views (if indexed). `x` removes the entry; `ctrl+l` clears history.

Progress callbacks from core append to an in-memory entry model; the GUI is updated on `Dispatchers.Gui`, coalesced to at most one redraw per 50 ms during fast crawls.

### 8.8 Viewer

Full-screen modal window for reading stored content without leaving the terminal.

- **Web page / text upload:** `store.recordsFor(ns, url)` ordered by `chunk_index`, concatenated with blank lines, shown in `MarkdownView`. Header shows URL, chunk count, `indexed_at`.
- **OpenAPI source:** left `ActionListBox` of `METHOD path` (method colored), sorted by path then method; right `MarkdownView` of the selected operation. `/` filters the list. If the source also has text chunks (§4.6.4), the list starts with a `Page text` entry showing them.
- **Binary upload (PDF/DOCX/XLSX):** extracted chunks as above, hint `o open original`.
- Keys: `escape` close, `o` open original externally, `y` copy URL, `/` find with `n`/`N` next/previous, `PgUp`/`PgDn`/`g`/`G` scroll.

### 8.9 Persistence: `data/tui_state.json`

```json
{
  "lastNamespace": "payments-api",
  "sidebarWidth": 32,
  "theme": "dark",
  "inputHistory": {"search": [], "index-page": [], "index-tree": [], "discover": []}
}
```

Loaded at start (missing/corrupt → defaults, corrupt file renamed to `.bak`); `lastNamespace` activated if it still exists. Written debounced (1 s) on change and on exit, via temp file + atomic move.

### 8.10 Concurrency inside the TUI

- App scope: `CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler)`.
- Each user operation is one `Job` stored as `currentOperation`; `escape` calls `cancel()`. Core crawl loops check `ensureActive()` per URL.
- Read-only refreshes (namespaces, documents, pages, counts) run concurrently in their own jobs; a refresh in flight is cancelled and restarted if triggered again.
- No widget access off `Dispatchers.Gui`.

### 8.11 Errors

- Core returns a sealed result (`Ok(value)` / `Err(message)`); the TUI shows `Err` messages in red in the relevant place. Message texts are the shared constants from `scraper.core.Messages`, identical to MCP output.
- Unexpected exceptions: red status-bar message for 5 s plus full stack trace in `data/logs/scraper.log`.
- Network failures during a crawl never abort it; they count as `[failed]`.
- On fatal error or exit, the Lanterna screen is always stopped (`screen.stopScreen()` in `finally` and a shutdown hook) so the terminal is restored.

### 8.12 CLI

Implemented with **Clikt**.

```
scraper [tui] [--namespace NAME] [--data-dir PATH] [--request-interval-ms N] [--render MODE] [--chrome PATH] [--emoji] [--no-state]
scraper mcp [--data-dir PATH] [--request-interval-ms N] [--render MODE] [--chrome PATH]
scraper --version
```

- `--namespace` activates on start; unknown name → exit code 2 with the core error message.
- `--data-dir` overrides the data directory (index, uploads, models, logs, state).
- `--request-interval-ms` sets the per-origin minimum interval between requests (§4.1.2; default 1000, minimum 100).
- `--render never|auto|always` sets the default render mode (§4.15; default `never`, env `SCRAPER_RENDER`).
- `--chrome PATH` uses this browser executable for rendering (§4.15.1; env `SCRAPER_CHROME`).
- `--emoji` enables emoji icons.
- `--no-state` neither reads nor writes `tui_state.json`.

---

## 9. Non-functional requirements

| Area | Requirement |
|---|---|
| Responsiveness | GUI thread never blocked by core work; input handled within 100 ms during indexing. |
| Startup | TUI usable within 2 s on a warm JVM; in the TUI the model loads lazily on first embed, and the browser starts lazily on first render. The MCP server answers `initialize` without waiting for the model and warms it up in the background (§6). |
| Memory | Default JVM heap `-Xmx1g` set in launcher `DEFAULT_JVM_OPTS` (§10). |
| Large namespaces | Pages tree handles 10,000+ sources via lazy expansion. |
| Security | The application opens no network listener. While rendering is in use, the headless browser it starts listens for DevTools on a random port bound to `127.0.0.1` only, with a throwaway profile; rendering executes the site's JavaScript inside the browser sandbox. Upload filenames sanitized. Only `http`/`https` fetched. The application never sends indexed content anywhere; its only outbound traffic is fetches of user-supplied URLs (and, when rendering, the scripts and data those pages load), the one-time model download, and the one-time browser download if needed. (An MCP client may forward search results to its own model provider.) |
| Logging | SLF4J + Logback to `data/logs/scraper.log`; never to stdout. |
| Portability | macOS and Linux required; Windows best-effort (Lanterna on Windows needs a terminal with VT support). |
| Runtime | JDK 25. |

---

## 10. Build and dependencies

Gradle (Kotlin DSL) with a version catalog `gradle/libs.versions.toml`; plugins `kotlin("jvm")`, `kotlin("plugin.serialization")`, `application`. `application.mainClass = "scraper.MainKt"`, `applicationName = "scraper"`. Kotlin 2.3+ (JVM target 25), Gradle 9.1+ (runs on and targets Java 25), JVM toolchain 25.

Launcher `DEFAULT_JVM_OPTS` (set via `application.applicationDefaultJvmArgs`; also applied to `run` and `test` tasks):

| Flag | Reason |
|---|---|
| `-Xmx1g` | Heap cap (§9). |
| `--add-modules jdk.incubator.vector` | Lets Lucene use SIMD for vector search; without it Lucene falls back to scalar code and logs a warning. |
| `--enable-native-access=ALL-UNNAMED` | ONNX Runtime and Lucene load native code; JDK 24+ warns on native access unless it is enabled. |

| Purpose | Library |
|---|---|
| Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-core` |
| JSON | `org.jetbrains.kotlinx:kotlinx-serialization-json` |
| HTTP | `io.ktor:ktor-client-core`, `ktor-client-cio` (also the WebSocket client for the DevTools Protocol, §4.15) |
| MCP | `io.modelcontextprotocol:kotlin-sdk` |
| HTML parsing | `org.jsoup:jsoup` |
| HTML → Markdown, Markdown parsing | `com.vladsch.flexmark:flexmark-html2md-converter`, `flexmark` (core parser for `MarkdownView`) |
| Tokenizer (chunking) | `com.knuddels:jtokkit` |
| Vector index | `org.apache.lucene:lucene-core` (10.x) |
| Embeddings | `com.microsoft.onnxruntime:onnxruntime`, `ai.djl.huggingface:tokenizers` |
| PDF | `org.apache.pdfbox:pdfbox` (3.x) |
| DOCX / XLSX | `org.apache.poi:poi-ooxml` |
| YAML | `org.snakeyaml:snakeyaml-engine` |
| TUI | `com.googlecode.lanterna:lanterna` (3.x) |
| CLI | `com.github.ajalt.clikt:clikt` |
| Logging | `io.github.oshai:kotlin-logging-jvm`, `ch.qos.logback:logback-classic` |

Test: JUnit 5 (`kotlin("test")` + `junit-jupiter`), `kotlinx-coroutines-test`, `io.mockk:mockk`, `io.ktor:ktor-client-mock`.

Exact versions are pinned in the version catalog at implementation time (latest stable compatible with JDK 25). Rendering adds no library: Playwright for Java was rejected because its driver bundle adds ~220 MB to the distribution and runs a Node.js process.

Commands:

```bash
./gradlew build            # compile + test
./gradlew test             # tests only
./gradlew test --tests 'scraper.core.index.IndexerTest'
./gradlew installDist      # launcher at build/install/scraper/bin/scraper
./gradlew run --args="tui --data-dir /tmp/scraper-dev"
```

**Distribution:** `./gradlew installDist` only (launcher script + jars in `build/install/scraper/`). Users need JDK 25 installed. No bundled runtime (jlink) and no native image (GraalVM).

**Java check in the launcher:** the start script (Gradle `startScripts`, Unix template customized; Windows `.bat` best-effort) checks Java before starting the JVM and, on failure, prints one clear message to stderr and exits with code 1. It does not try to locate or install Java.

| Situation | Message |
|---|---|
| No `JAVA_HOME` and no `java` on `PATH` | `scraper: Java 25 not found. Install JDK 25 and set JAVA_HOME or add java to PATH.` |
| `JAVA_HOME` points to a directory without `bin/java` | `scraper: JAVA_HOME is set to '{dir}' but no java executable was found there. Point JAVA_HOME to a JDK 25.` |
| Java found but older than 25 (major version from `java -version`) | `scraper: Java 25 or newer required, found Java {major} at '{path}'. Point JAVA_HOME to a JDK 25.` |

Same messages in TUI and MCP mode. Nothing is written to stdout, so MCP clients never get a garbled protocol stream.

The project includes a `README.md` covering prerequisites (JDK 25), build, TUI usage, MCP client configuration (§6.4), data location, and troubleshooting (including the Java check messages above and that MCP clients may start servers without the user's shell `PATH`, so `JAVA_HOME` may need to be set in the client config's `env`).

---

## 11. Testing

### 11.1 Test infrastructure

- `TestSession` fixture: `ByteBuffersDirectory`-backed store, `@TempDir` uploads dir, `FakeEmbedder` (deterministic: hashes tokens into a 384-dim bag-of-words vector, L2-normalized, so lexically similar texts score higher).
- HTTP via Ktor `MockEngine` with a route table; no real network.
- One opt-in integration test (`SCRAPER_IT=1`) uses the real ONNX model and checks that a query ranks the semantically matching chunk first.

### 11.2 Core

| Area | Cases |
|---|---|
| Namespaces | valid/invalid names (boundary lengths, leading `-`, case-collision), create idempotent, use missing, delete clears active + uploads, list sorted, incompatible `namespace.json`. |
| Chunker | packing ≤ 200 tokens, 40-token overlap prefix between consecutive chunks (cut at a word boundary), no prefix on the first chunk, single-chunk source has no overlap, oversize paragraph split into 200-token windows with stride 160, no chunk made only of overlap, empty input. |
| HTML | removed elements absent, headings/links/code preserved, link extraction same-host + fragment strip + dedupe. |
| Markdown links | regex extraction, leaves not followed. |
| indexTree | `[blocked]` lines and blocked count in summary, depth limits, skip when indexed, `force` re-indexes, failed fetch counted, OpenAPI not followed, progress prefixes, cancellation keeps committed pages. |
| discoverLinks | order, depth, no writes, disallowed URLs omitted. |
| robots.txt | group selection (`scraper-mcp` vs `*`), longest-match with Allow tie-break, `*` and `$` wildcards, 404 → allow all, 5xx/network error → disallow all (cached 5 min), 24 h cache, `Crawl-delay` raises interval and is capped, redirect hop to a disallowed path → Blocked, `/robots.txt` always allowed. |
| Rate limiter | same-origin requests spaced ≥ interval (virtual time via `kotlinx-coroutines-test`), different origins not delayed, `Crawl-delay` override, `Retry-After` on 429/503 retried once and capped at 60 s, cancellation while waiting. |
| OpenAPI | operation text format, `$ref` resolution, cycles, depth cap, missing `operationId`, Swagger UI initializer + index.js paths, petstore ignored. |
| Re-index | single file, all files, missing file, already-indexed file replaced without duplicates, failure keeps file and old records and continues with next, summary line, `No documents to re-index.`, `indexed` flag in `list_documents` before/after `clear_index`. |
| Files | each extension, OpenAPI YAML/JSON uploads, `.doc` rejection, unsupported type, corrupt file, file removed on failure, filename traversal sanitized. |
| Store | replaceSource removes stale chunks, hasSource, sources aggregation, recordsFor order, deleteAll, cross-process lock retry (two `FSDirectory` writers on one temp dir). |
| Search | relevance conversion (§3.3.6), drops ≤ 0, `k` clamping, references order, error messages. |
| Alternates | `link rel=alternate` used and stored under the page URL; `llms.txt` match (trailing `.md`, trailing `/`); `llms.txt` fetched once per origin; 404 / error → HTML path; blank or non-text alternate → HTML path; crawl links still from HTML; result suffix. |
| Well-known specs | each probe path; YAML spec over HTTP; missing paths silent; skip/force; counts in summary. |
| API viewers | Redoc tag and `Redoc.init`, RapiDoc, Scalar, Stoplight Elements spec URLs resolved and indexed. |
| Embedded specs | YAML and JSON blocks, info string ignored, non-spec code blocks kept as text, remainder chunked, blank remainder, several blocks merged with duplicate IDs dropped, title fallback from `# ` heading; applied to text responses, alternates, converted HTML and uploads; mixed result strings; sources marked OpenAPI; crawl still follows links. |
| Rendering | with a fake `Renderer`: `never` / `auto` (thin vs. non-thin) / `always`; alternate wins over rendering; rendered links followed; render failure falls back; unavailable renderer → note in result and one `[failed]` line; invalid mode message. Request-interception rules as a pure function (type × origin × robots). Browser locator order (flag, env, installed, download), checksum check and extraction with fakes. Opt-in (`SCRAPER_IT=1`): real Chrome renders a local JS-only page (served from a test-only in-process server), XHR data loads, stylesheets and images are blocked; with `SCRAPER_IT_DOWNLOAD=1` also downloads and runs `chrome-headless-shell`. |

### 11.3 MCP

`McpServerTest` connects a client to the server over an in-memory/piped transport and calls all 15 tools, asserting input schemas (including the `render` enum), exact strings, JSON shapes, empty-list behavior with no namespace, and that `index_tree` emits one logging notification per progress line. Progress (§6.0): with a progress token, `index_tree`, `discover_links` and `reindex_documents` emit increasing progress notifications with the documented messages, and a held warm-up emits waiting progress; without a token none are sent. Warm-up (with a fake embedder whose warm-up can be held open): `initialize` and `list_namespaces` respond while warm-up runs; `search_docs` waits and succeeds once warm-up finishes within 20 s; returns the still-downloading message after 20 s (virtual time); a failed warm-up returns the download error and the next call retries; `upload_document` stores nothing when the model isn't ready.

### 11.4 TUI

Lanterna `DefaultVirtualTerminal` (e.g. 120×40) drives the real GUI; tests feed `KeyStroke`s and assert on the terminal's text buffer and component state, with core backed by `TestSession`.

- Empty state → `n`, type name, `enter` → listed, active, header updated.
- Invalid name blocked with exact message.
- Switching namespace refreshes panes.
- Delete namespace: `No` keeps it; `Yes` deletes it.
- Each tool: Search renders scores and references; Index Page result string; Index Tree streams colored log lines and refreshes Pages; Discover count.
- The JS selector's value is passed to Index Page / Index Tree / Discover.
- `escape` cancels a running Index Tree → `⊘ cancelled`.
- Upload dialog: pasted `.md` path indexes and lists it; unsupported file shows error.
- After `C` (clear), documents show `not indexed`; `R` re-indexes them and the tag disappears; `r` re-indexes one.
- Pages tree grouping, `API` tag, filter.
- Viewer: chunks in order; OpenAPI operation list.
- Tools needing a namespace show the hint when none is active.
- Resize below 80×24 shows the size notice.
- Terminal restored after an exception in a handler.
