# fetching Specification

## Purpose
Fetches web content politely and safely: HTTP(S) GET only, robots.txt honored for every request, per-origin rate limiting, manual redirects, preference for machine-readable page versions, and optional JavaScript rendering in headless Chrome.

## Requirements

### Requirement: HTTP fetch
Fetches SHALL use `GET` only, only for `http` and `https` URLs, with `User-Agent: scraper-mcp/{version} (+robots.txt-aware documentation indexer)` and a 15 s timeout per hop. Redirects SHALL be followed manually up to 10 hops, each hop robots-checked and rate-limited. The result SHALL be `Ok(page)`, `Blocked` (disallowed by robots.txt, no request sent) or `Failed` (non-2xx, timeout, network error, bad scheme, too many redirects). The charset SHALL come from the header, else UTF-8.

```mermaid
flowchart LR
    Caller(["Fetcher caller"]) --> Scheme{"HTTP or HTTPS?"}
    Scheme -->|No| Fail["Return Failed"]
    Scheme -->|Yes| Gate{"Robots allows this hop?"}
    Gate -->|No| Block["Return Blocked without sending"]
    Gate -->|Yes| Get["Rate-limit and GET with 15 s timeout"]
    Get -->|"Redirect within 10 hops"| Gate
    Get -->|Success| Page["Return page; default charset UTF-8"]
    Get -->|Error or hop limit| Fail
```

#### Scenario: Bad scheme
- **WHEN** `ftp://x/y` is fetched
- **THEN** the result is `Failed` and no request is made

#### Scenario: Redirect to disallowed path
- **WHEN** a page redirects to a path disallowed by robots.txt
- **THEN** the result is `Blocked`

### Requirement: robots.txt applies to every request
Every request (pages, specs, viewer scripts, alternates, well-known spec paths, renderer subresources) SHALL be checked against its origin's robots.txt per RFC 9309. There SHALL be no option to ignore robots.txt.

```mermaid
flowchart LR
    Requester(["Page, spec, or renderer requester"]) --> Rules{"Origin robots.txt allows URL?"}
    Rules -->|Yes| Request["Send request"]
    Rules -->|No| Block["Block request; no bypass"]
```

#### Scenario: Disallowed page
- **WHEN** robots.txt disallows `/private` and `index_page("https://x/private")` runs
- **THEN** no request is sent to `/private`

### Requirement: robots.txt fetching and caching
robots.txt SHALL be fetched from `{origin}/robots.txt` before the first request to an origin and cached in memory for 24 h. A 2xx response SHALL be parsed (first 500 KiB only); 4xx SHALL allow everything; 5xx, timeout or network error SHALL disallow everything, with that failure cached for 5 min only. Up to 5 redirects SHALL be followed.

```mermaid
flowchart LR
    Fetcher(["Fetcher"]) --> Cached{"Fresh robots rules cached?"}
    Cached -->|Yes| Reuse["Reuse cached policy"]
    Cached -->|No| Fetch["Fetch origin robots.txt; max 5 redirects"]
    Fetch -->|2xx| Parse["Parse first 500 KiB; cache 24 h"]
    Fetch -->|4xx| Allow["Allow all; cache 24 h"]
    Fetch -->|Server or network failure| Deny["Disallow all; cache 5 min"]
```

#### Scenario: Not found
- **WHEN** robots.txt returns 404
- **THEN** every URL on that origin is allowed

#### Scenario: Server error
- **WHEN** robots.txt returns 503
- **THEN** all URLs on that origin are blocked, and robots.txt is fetched again after 5 min

### Requirement: robots.txt group selection
The rules SHALL come from the group whose `user-agent` matches product token `scraper-mcp` (case-insensitive), else the `*` group, else everything is allowed. Multiple matching groups SHALL be merged.

```mermaid
flowchart LR
    Fetcher(["Fetcher"]) --> Specific{"scraper-mcp groups match?"}
    Specific -->|Yes| Merge["Merge matching groups"]
    Specific -->|No| Wildcard{"Wildcard groups exist?"}
    Wildcard -->|Yes| Merge
    Wildcard -->|No| Allow["Allow all"]
```

#### Scenario: Specific group wins
- **WHEN** robots.txt has `User-agent: *` / `Disallow: /` and `User-agent: scraper-mcp` / `Allow: /docs`
- **THEN** `/docs/a` is allowed

### Requirement: robots.txt rule matching
Rules SHALL match path + query with normalized percent-encoding, with `*` matching any sequence and `$` anchoring the end. The longest matching rule SHALL win, `Allow` winning ties. No matching rule means allowed. `/robots.txt` itself SHALL always be allowed.

```mermaid
flowchart LR
    Fetcher(["Fetcher"]) --> Robots{"Request is for robots.txt itself?"}
    Robots -->|Yes| Allow["Allow request"]
    Robots -->|No| Match["Match normalized path and query"]
    Match -->|No rule| Allow
    Match -->|Rules match| Decide["Use longest match; Allow wins ties"]
```

#### Scenario: Tie goes to Allow
- **WHEN** `Allow: /a` and `Disallow: /a` both match
- **THEN** the URL is allowed

#### Scenario: Wildcard and anchor
- **WHEN** the rule is `Disallow: /*.pdf$`
- **THEN** `/docs/a.pdf` is blocked and `/docs/a.pdf?x=1` is allowed

### Requirement: Rate limiting
Requests to the same origin SHALL start at least the configured interval apart (default 1000 ms, minimum 100 ms; `--request-interval-ms` or `SCRAPER_REQUEST_INTERVAL_MS`). The effective interval SHALL be the larger of that and robots.txt `Crawl-delay` (capped at 30 s). Different origins SHALL NOT throttle each other. Waiting SHALL be cancellable. On HTTP 429 or 503 with `Retry-After`, the fetch SHALL wait that long (capped at 60 s) and retry once. The limiter is per process.

```mermaid
flowchart LR
    Fetcher(["Fetcher"]) --> Origin["Apply interval and crawl-delay for this origin"]
    Origin --> Wait["Wait cancellably"]
    Wait --> Request["Send request"]
    Request -->|"429 or 503 with Retry-After"| Retry["Wait up to 60 s; retry once"]
```

#### Scenario: Crawl-delay
- **WHEN** robots.txt sets `Crawl-delay: 2.5` and the interval is 1000 ms
- **THEN** same-origin requests start at least 2.5 s apart

#### Scenario: Retry-After
- **WHEN** a response is 429 with `Retry-After: 120`
- **THEN** the fetch waits 60 s and retries once; a second failure yields `Failed`

### Requirement: Content-type classification
Responses SHALL be handled in order OpenAPI → plain text → HTML:
- OpenAPI: (content type contains `json` and body parses as JSON) or (contains `yaml`, or the URL path ends in `.yaml`/`.yml`, and body parses as YAML), and the result is an object with `paths` and `openapi` or `swagger`.
- Plain text: content type contains `text/plain` or `text/markdown`.
- HTML: content type contains `text/html`, or is absent.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> API{"Response is OpenAPI?"}
    API -->|Yes| Operations["Index operations"]
    API -->|No| Plain{"Plain text or Markdown?"}
    Plain -->|Yes| Text["Process text"]
    Plain -->|No| HTML["Evaluate HTML fallback"]
```

#### Scenario: YAML spec by extension
- **WHEN** `https://x/api.yml` is served with a content type containing `yaml` and a valid OpenAPI YAML body
- **THEN** it is indexed as OpenAPI records under its URL

#### Scenario: JSON that is not a spec
- **WHEN** a JSON response has no `paths` key
- **THEN** it falls through to the HTML branch

### Requirement: Markdown alternate lookup
For HTML pages, the indexer SHALL look for a Markdown version, in order: (1) a same-origin `<link rel="alternate" type="text/markdown">` in the page head; (2) a same-origin `.md` link in `{origin}/llms.txt` whose URL minus `.md` equals the page URL (fragment stripped, trailing `/` ignored). There SHALL be no option to disable alternates.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> Head{"Same-origin Markdown link in HTML head?"}
    Head -->|Yes| Alternate["Use that alternate URL"]
    Head -->|No| Lookup{"Matching same-origin Markdown URL in llms.txt?"}
    Lookup -->|Yes| Alternate
    Lookup -->|No| HTML["Continue without an alternate"]
```

#### Scenario: Link tag wins
- **WHEN** a page has a `rel="alternate"` Markdown link and `llms.txt` also lists one
- **THEN** the link tag's URL is used

#### Scenario: Cross-origin ignored
- **WHEN** the alternate link points to another origin
- **THEN** it is ignored

### Requirement: llms.txt caching
`llms.txt` SHALL be fetched at most once per origin per process, through robots.txt and the rate limiter, and cached for 24 h. 4xx or non-text responses SHALL yield no entries; 5xx, timeout or network errors SHALL yield no entries and be retried after 5 min. Only the first 2 MiB SHALL be read, and only same-origin links ending in `.md` kept.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> Cache{"Fresh llms.txt result for origin?"}
    Cache -->|Yes| Reuse["Reuse result"]
    Cache -->|No| Fetch["Fetch with robots checks and rate limit"]
    Fetch -->|Text| Links["Keep same-origin Markdown links from first 2 MiB"]
    Fetch -->|4xx or non-text| Empty["No entries"]
    Fetch -->|Server or network failure| Retry["No entries; retry after 5 min"]
```

#### Scenario: Once per origin
- **WHEN** 20 pages on one origin are indexed
- **THEN** `llms.txt` is requested once

### Requirement: Using a Markdown alternate
A usable alternate (`Ok`, plain text, non-blank) SHALL be chunked and stored under the **page** URL, not the alternate's. Otherwise the normal HTML path SHALL be used. API viewers SHALL still be detected on the HTML page, and crawl links SHALL always come from the HTML page.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> Check{"Alternate fetched as non-blank plain text?"}
    Check -->|Yes| Store["Chunk Markdown under original page URL"]
    Check -->|No| HTML["Use normal HTML path"]
    Store --> Links["Detect API viewers and crawl links from HTML"]
    HTML --> Links
```

#### Scenario: llms.txt match
- **WHEN** `llms.txt` lists `https://x/guide.md` and `https://x/guide/` is indexed
- **THEN** the Markdown is stored under `https://x/guide/` and the result ends with ` (Markdown version: https://x/guide.md)`

#### Scenario: Blank alternate
- **WHEN** the alternate is empty
- **THEN** the page is indexed from its HTML

### Requirement: JavaScript rendering mode
Render mode SHALL be `never` (default), `auto` or `always`, set per process with `--render` or `SCRAPER_RENDER` and overridable per call. `auto` SHALL render only thin pages: fewer than 200 non-whitespace visible characters after HTML cleanup. Rendering SHALL apply only to the HTML branch after the alternate lookup; OpenAPI, plain-text and pages with a usable alternate are never rendered. An invalid mode SHALL return `Invalid render mode '{value}'. Use never, auto or always.`

```mermaid
flowchart LR
    Caller(["Caller"]) --> Mode{"Effective render mode valid?"}
    Mode -->|No| Error["Report invalid mode"]
    Mode -->|Yes| Eligible{"HTML without a usable alternate?"}
    Eligible -->|No| Skip["Do not render"]
    Eligible -->|Yes| Render{"Always, or auto and thin after cleanup?"}
    Render -->|No| Skip
    Render -->|Yes| Browser["Render in browser"]
```

#### Scenario: Auto on thin page
- **WHEN** mode is `auto` and the static page has 50 visible characters
- **THEN** the page is rendered and the result ends with ` (rendered)`

#### Scenario: Auto on full page
- **WHEN** mode is `auto` and the static page has 2000 visible characters
- **THEN** the static HTML is used

### Requirement: Rendering a page
The browser SHALL navigate to the final URL of the already-made static fetch, wait for `load`, then until no request has been in flight for 500 ms (capped at 15 s from navigation), and use `document.documentElement.outerHTML` in place of the static HTML. Renders SHALL run one at a time per process. A failed or timed-out render SHALL fall back to the static HTML without counting as a failure.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> Navigate["Navigate to final fetched URL in single render slot"]
    Navigate --> Wait{"Load and 500 ms idle within 15 s?"}
    Wait -->|Yes| DOM["Use rendered document HTML"]
    Wait -->|No or render error| Static["Use static HTML without counting a failure"]
```

#### Scenario: Render timeout
- **WHEN** a page keeps requests in flight past 15 s
- **THEN** the static HTML is indexed and nothing is counted as failed

### Requirement: Render request interception
Requests made by a rendered page SHALL be intercepted: `data:` and `blob:` allowed; images, media, fonts, stylesheets and other documents (navigations, frames) blocked; other `http(s)` subresources allowed only if robots.txt allows them. Subresources SHALL NOT be rate-limited.

```mermaid
flowchart LR
    Browser(["Rendered page"]) --> Type{"Request category"}
    Type -->|data or blob| Allow["Allow"]
    Type -->|Navigation, frame, or blocked resource type| Block["Block"]
    Type -->|Other HTTP or HTTPS subresource| Robots{"Robots allows it?"}
    Robots -->|Yes| Allow
    Robots -->|No| Block
```

#### Scenario: Stylesheet blocked
- **WHEN** a rendered page loads a CSS file
- **THEN** the request is blocked

#### Scenario: Disallowed XHR
- **WHEN** a rendered page fetches `/api/data` and robots.txt disallows it
- **THEN** the request is blocked

### Requirement: Browser process
One headless browser per process SHALL start lazily on the first render and be reused. It SHALL listen for DevTools only on `127.0.0.1` on a random port, with a throwaway temp profile, and be terminated with its profile deleted on session close. If it exits, the next render SHALL start a new one.

```mermaid
flowchart LR
    Renderer(["Renderer"]) --> Alive{"Browser running in this process?"}
    Alive -->|Yes| Render["Reuse for render"]
    Alive -->|No| Start["Start headless with temp profile and localhost DevTools"]
    Start --> Render
    Render -->|Session closes| Cleanup["Terminate browser and delete profile"]
```

#### Scenario: Lazy start
- **WHEN** a process never renders a page
- **THEN** no browser is started

### Requirement: Rendering unavailable
If no browser can be started, pages SHALL be indexed from static HTML. `index_page` SHALL append `\n  (JavaScript rendering unavailable: {reason})`; `index_tree` SHALL emit one `[failed] JavaScript rendering unavailable: {reason}` line that is not counted.

```mermaid
flowchart LR
    Caller(["Caller"]) --> Request["Request rendering but browser cannot start"]
    Request --> Static["Index static HTML"]
    Static -->|index_page| Note["Append unavailable note"]
    Static -->|index_tree| Progress["Emit one uncounted failed progress line"]
```

#### Scenario: No browser
- **WHEN** rendering is requested and no browser can be found or downloaded
- **THEN** the static page is indexed and the result notes rendering was unavailable

### Requirement: Locating a browser
The browser SHALL be located in order: `--chrome PATH` or `SCRAPER_CHROME` (error if missing); an installed Chrome, Chromium or Edge at standard locations; else download Chrome for Testing `chrome-headless-shell` at a pinned version, SHA-256-verified, into `data/browsers/chrome-headless-shell-{version}/`. `SCRAPER_NO_BROWSER_DOWNLOAD=1` SHALL skip the download. Download failure SHALL report `Failed to download browser: {reason}`.

```mermaid
flowchart LR
    Renderer(["Renderer"]) --> Explicit{"Explicit browser path?"}
    Explicit -->|Yes| Check["Use path or report it missing"]
    Explicit -->|No| Installed{"Supported browser installed?"}
    Installed -->|Yes| Use["Use installed browser"]
    Installed -->|No| Download{"Downloading allowed?"}
    Download -->|No| Skip["Skip download"]
    Download -->|Yes| Verify["Download pinned headless shell and verify SHA-256"]
```

#### Scenario: Download disabled
- **WHEN** no browser is installed and `SCRAPER_NO_BROWSER_DOWNLOAD=1`
- **THEN** nothing is downloaded and rendering is unavailable
