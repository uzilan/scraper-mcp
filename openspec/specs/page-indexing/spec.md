# page-indexing Specification

## Purpose
Turns fetched web pages into searchable records: HTML cleanup and conversion to Markdown, token-based chunking, link extraction, and the `index_page`, `index_tree` and `discover_links` operations.

## Requirements

### Requirement: HTML cleanup
Before conversion, HTML pages SHALL have `nav`, `footer`, `script`, `style`, `header`, `aside`, `noscript`, `template` and `button` elements removed, plus ARIA `navigation`, `banner`, `contentinfo`, `complementary` and `search` regions.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> HTML["Prepare fetched HTML"]
    HTML --> Cleanup["Remove boilerplate elements and ARIA regions"]
    Cleanup --> Convert["Pass cleaned HTML to conversion"]
```

#### Scenario: Navigation removed
- **WHEN** a page has a `<nav>` and a `<div role="banner">`
- **THEN** neither appears in the indexed text

### Requirement: Layout chrome removal
Elements whose class or id words (split on `-`, `_`, `:`, `/`) start with `sidebar`, `sidenav`, `breadcrumb` or `navbar`, or equal `toc`, SHALL be removed, unless they contain `main`, `article`, `[role=main]` or `h1`.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> Match{"Element class or ID matches layout chrome?"}
    Match -->|No| Keep["Keep element"]
    Match -->|Yes| Main{"Contains main content or h1?"}
    Main -->|Yes| Keep
    Main -->|No| Remove["Remove element"]
```

#### Scenario: Sidebar removed
- **WHEN** a page has `<div class="sidebar-menu">`
- **THEN** it does not appear in the indexed text

#### Scenario: Wrapper with main content kept
- **WHEN** `<div class="sidebar-layout">` contains `<main>`
- **THEN** it is not removed

### Requirement: Markdown conversion
The cleaned body SHALL be converted to Markdown keeping ATX headings, inline links, code blocks and GFM tables.

```mermaid
flowchart LR
    Indexer(["Indexer"]) -->|Convert cleaned body| Markdown["Produce Markdown"]
    Markdown --> Preserve["Preserve headings, inline links, code blocks, and tables"]
```

#### Scenario: Structure preserved
- **WHEN** a page has `<h2>`, a link, a `<pre><code>` block and a table
- **THEN** the text has a `## ` heading, an inline Markdown link, a fenced code block and a GFM table

### Requirement: Plain-text and Markdown responses
Plain-text and Markdown responses SHALL have embedded specs extracted (see `openapi-indexing`), then the rest chunked.

```mermaid
flowchart LR
    Indexer(["Indexer"]) -->|Process plain text or Markdown| Extract["Extract embedded specs"]
    Extract --> Chunk["Chunk remaining text without HTML conversion"]
```

#### Scenario: Markdown page
- **WHEN** a `text/markdown` page is indexed
- **THEN** its body is chunked directly, without HTML conversion

### Requirement: Chunk packing
Text SHALL be split on blank lines into trimmed, non-empty paragraphs, which are packed greedily into chunks of at most 200 `cl100k_base` tokens, joined with blank lines. A source that fits in one chunk SHALL yield exactly one chunk.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> Split["Split on blank lines; trim and drop empty paragraphs"]
    Split --> Pack["Pack in order within 200 tokens per chunk"]
    Pack --> Result["Return one chunk when all content fits"]
```

#### Scenario: Small source
- **WHEN** a source has 50 tokens
- **THEN** exactly one chunk is produced, with no overlap

#### Scenario: Empty input
- **WHEN** the text is blank
- **THEN** no chunks are produced

### Requirement: Chunk overlap
Each chunk after the first SHALL start with the last 40 tokens of the previous chunk, decoded to text with any leading partial word dropped, counting toward its 200-token budget. The first chunk SHALL have no overlap, and no chunk SHALL consist only of overlap text.

```mermaid
flowchart LR
    Chunker(["Chunker"]) --> First{"First chunk?"}
    First -->|Yes| Text["Start without overlap"]
    First -->|No| Overlap["Take previous 40 tokens; drop any partial leading word"]
    Overlap --> Budget["Count overlap in the 200-token limit; require new text"]
```

#### Scenario: Overlap between chunks
- **WHEN** a source produces two chunks
- **THEN** the second starts with text from the end of the first, cut at a word boundary

### Requirement: Oversize paragraphs
A paragraph over 200 tokens SHALL flush the current chunk and be split into 200-token windows with a stride of 160, so consecutive windows share 40 tokens.

```mermaid
flowchart LR
    Chunker(["Chunker"]) -->|Paragraph exceeds 200 tokens| Flush["Emit current chunk"]
    Flush --> Windows["Split into windows of up to 200 tokens with stride 160"]
```

#### Scenario: Long paragraph
- **WHEN** a single paragraph has 500 tokens
- **THEN** it is split into overlapping windows of at most 200 tokens

### Requirement: Link extraction
From HTML, links SHALL be every `a[href]` outside `header`/`footer`, made absolute, fragment stripped, same host and port, `http`/`https`, deduplicated in order. From plain text or Markdown, links SHALL be Markdown links `[..](http(s)://...)` on any domain, and these SHALL be leaves: indexed but not followed. Link extraction SHALL use the full page, not the cleaned one.

```mermaid
flowchart LR
    Crawler(["Crawler"]) --> Type{"Full page content type"}
    Type -->|HTML| HTML["Take links outside header and footer"]
    HTML --> Local["Normalize; keep unique same-host and same-port HTTP or HTTPS links"]
    Type -->|Text or Markdown| Markdown["Take HTTP or HTTPS Markdown links on any domain"]
    Markdown --> Leaves["Treat links as leaves; index but do not follow"]
```

#### Scenario: llms.txt index
- **WHEN** an `llms.txt` page lists 300 links to other domains
- **THEN** they are indexed but none of their links are followed

### Requirement: Index a page
`index_page(url, render)` SHALL fetch the URL, index it, and return `Indexed {n} chunks from {url}`, `Indexed {n} operations from {url}` or `Indexed {n} operations and {m} chunks from {url}`. It SHALL append ` (Markdown version: {altUrl})` or ` (rendered)` when applicable, `\n  + {n} operations from {specUrl}` per API-viewer spec indexed, and the rendering-unavailable note (see `fetching`).

```mermaid
flowchart LR
    Caller(["Caller"]) -->|index_page| Fetch["Fetch and index source"]
    Fetch --> Count["Return chunk and/or operation counts"]
    Count --> Notes["Add applicable alternate, rendering, and viewer-spec notes"]
```

#### Scenario: Page with viewer spec
- **WHEN** a page yields 4 chunks and links a Redoc spec with 12 operations
- **THEN** the result is `Indexed 4 chunks from {url}\n  + 12 operations from {specUrl}`

### Requirement: Index page failures
`index_page` SHALL return `Failed to fetch {url}` on fetch failure, `Blocked by robots.txt: {url}` when disallowed, and `No content extracted from {url}` when nothing was indexed.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|index_page| Outcome{"Indexing outcome"}
    Outcome -->|Robots disallows| Blocked["Report blocked; send no request"]
    Outcome -->|Fetch failed| Failed["Report failed to fetch"]
    Outcome -->|Nothing indexed| Empty["Report no content extracted"]
```

#### Scenario: 404
- **WHEN** the URL returns 404
- **THEN** the result is `Failed to fetch {url}`

#### Scenario: Blocked page
- **WHEN** robots.txt disallows the URL
- **THEN** the result is `Blocked by robots.txt: {url}` and no request is sent to it

#### Scenario: Re-index replaces
- **WHEN** a page already indexed is indexed again
- **THEN** its old records are replaced, not duplicated

### Requirement: Index a site tree
`index_tree(url, max_depth = 2, force = false, render)` SHALL crawl breadth-first from depth 0, following same-domain links up to `max_depth`, and return `Indexed {i} pages ({s} skipped, {f} failed, {b} blocked by robots.txt) starting from {url}`. Before the crawl, well-known OpenAPI paths SHALL be probed (see `openapi-indexing`).

```mermaid
flowchart LR
    Caller(["Caller"]) -->|index_tree| Probe["Probe well-known OpenAPI paths"]
    Probe --> Crawl["Crawl same-domain links breadth-first from depth zero"]
    Crawl --> Limit["Stop at requested depth; default 2"]
    Limit --> Totals["Return indexed, skipped, failed, and blocked totals"]
```

#### Scenario: Depth limit
- **WHEN** `max_depth = 1`
- **THEN** the start page and the pages it links to are indexed, and no deeper pages

### Requirement: Crawl progress lines
Each visited URL SHALL produce exactly one progress line prefixed `[indexed] `, `[skipped] `, `[failed] ` or `[blocked] `. Fetch or processing errors SHALL count as failed and never abort the crawl.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|index_tree| Visit["Visit each URL"]
    Visit --> Status["Emit one indexed, skipped, failed, or blocked line"]
    Status --> Next["Continue crawl even after a fetch or processing error"]
```

#### Scenario: Failed page
- **WHEN** one page of a crawl times out
- **THEN** it reports `[failed] {url}`, counts in `failed`, and the crawl continues

### Requirement: Crawl skipping and link following
Without `force`, already-indexed sources SHALL be skipped but their links still followed. OpenAPI responses and leaves SHALL NOT have their links followed. Rendered pages SHALL contribute links from the rendered DOM; pages indexed from a Markdown alternate take links from the HTML.

```mermaid
flowchart LR
    Crawler(["Crawler"]) --> Existing{"Already indexed without force?"}
    Existing -->|Yes| Skip["Skip indexing"]
    Existing -->|No| Index["Index page"]
    Skip --> Follow{"Standalone OpenAPI response or leaf?"}
    Index --> Follow
    Follow -->|Yes| Stop["Do not follow links"]
    Follow -->|No| Links["Use rendered DOM when rendered; original HTML for Markdown alternates"]
```

#### Scenario: Skip without force
- **WHEN** `index_tree` runs on a site already indexed, with `force = false`
- **THEN** each page reports `[skipped] {url}` and nothing is re-embedded

#### Scenario: Force
- **WHEN** `force = true`
- **THEN** every page is re-fetched and re-indexed

#### Scenario: Spec not followed
- **WHEN** a crawled URL returns an OpenAPI spec
- **THEN** it is indexed and no links are taken from it

### Requirement: Crawl cancellation
The crawl SHALL be cancellable between URLs, and each page SHALL be committed as it is indexed so pages already done stay.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|index_tree| Commit["Commit each completed page"]
    Commit --> Cancel{"Cancelled between URLs?"}
    Cancel -->|Yes| Stop["Stop; keep committed pages"]
    Cancel -->|No| Commit
```

#### Scenario: Cancellation
- **WHEN** the crawl is cancelled after 10 pages
- **THEN** those 10 pages remain searchable

### Requirement: Discover links
`discover_links(url, max_depth = 2, render)` SHALL use the same crawl and link rules as `index_tree`, write nothing, and require no namespace. It SHALL return the ordered list of visited URLs that robots.txt allows (including the start URL), reporting each as found. Disallowed URLs SHALL be left out and not followed. Pages at `max_depth` and leaves SHALL NOT be fetched.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|discover_links| Robots{"Robots allows URL?"}
    Robots -->|No| Skip["Omit URL and do not follow it"]
    Robots -->|Yes| Report["Report URL in discovery order"]
    Report --> Expand{"Below max depth and not a leaf?"}
    Expand -->|Yes| Fetch["Fetch to find further links"]
    Expand -->|No| Stop["Do not fetch"]
```

#### Scenario: No namespace needed
- **WHEN** `discover_links` is called with no active namespace
- **THEN** it returns the URL list and the index is unchanged
