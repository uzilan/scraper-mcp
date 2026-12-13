# fetching Specification

## Purpose
Fetches web content politely and safely: HTTP(S) GET only, robots.txt honored for every request, per-origin rate limiting, manual redirects, preference for machine-readable page versions, and optional JavaScript rendering in headless Chrome.

## Requirements

### Requirement: HTTP fetch
Fetches SHALL use `GET` only, only for `http` and `https` URLs, with `User-Agent: scraper-mcp/{version} (+robots.txt-aware documentation indexer)` and a 15 s timeout per hop. Redirects SHALL be followed manually up to 10 hops, each hop robots-checked and rate-limited. The result SHALL be `Ok(page)`, `Blocked` (disallowed by robots.txt, no request sent) or `Failed` (non-2xx, timeout, network error, bad scheme, too many redirects). The charset SHALL come from the header, else UTF-8.

#### Scenario: Bad scheme
- **WHEN** `ftp://x/y` is fetched
- **THEN** the result is `Failed` and no request is made

#### Scenario: Redirect to disallowed path
- **WHEN** a page redirects to a path disallowed by robots.txt
- **THEN** the result is `Blocked`

### Requirement: robots.txt
Every request (pages, specs, viewer scripts, alternates, renderer subresources) SHALL be checked against the origin's robots.txt per RFC 9309. There SHALL be no option to ignore it.
- One robots.txt per origin, fetched before the first request, cached in memory for 24 h.
- 2xx → parse the first 500 KiB. 4xx → allow all. 5xx, timeout or network error → disallow all, cached for 5 min only. Up to 5 redirects followed.
- Group: the one matching product token `scraper-mcp` (case-insensitive), else `*`, else allow all; multiple matching groups merged.
- Matching on path + query with normalized percent-encoding; `*` wildcard and `$` anchor; longest rule wins, `Allow` wins ties; no match → allowed; `/robots.txt` always allowed.

#### Scenario: Specific group wins
- **WHEN** robots.txt has `User-agent: *` / `Disallow: /` and `User-agent: scraper-mcp` / `Allow: /docs`
- **THEN** `/docs/a` is allowed

#### Scenario: Tie goes to Allow
- **WHEN** `Allow: /a` and `Disallow: /a` both match
- **THEN** the URL is allowed

#### Scenario: Server error
- **WHEN** robots.txt returns 503
- **THEN** all URLs on that origin are blocked, and robots.txt is fetched again after 5 min

### Requirement: Rate limiting
Requests to the same origin SHALL start at least the configured interval apart (default 1000 ms, minimum 100 ms; `--request-interval-ms` or `SCRAPER_REQUEST_INTERVAL_MS`). The effective interval SHALL be the larger of that and robots.txt `Crawl-delay` (capped at 30 s). Different origins SHALL NOT throttle each other. Waiting SHALL be cancellable. On HTTP 429 or 503 with `Retry-After`, the fetch SHALL wait that long (capped at 60 s) and retry once. The limiter is per process.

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

#### Scenario: YAML spec by extension
- **WHEN** `https://x/api.yml` is served as `application/octet-stream`... with a valid OpenAPI YAML body and a `yaml` type or `.yml` path
- **THEN** it is indexed as OpenAPI

### Requirement: Markdown alternates
For HTML pages, the indexer SHALL prefer a Markdown version, looked up in order: (1) a same-origin `<link rel="alternate" type="text/markdown">`; (2) a same-origin `.md` link in `{origin}/llms.txt` whose URL minus `.md` equals the page URL (fragment stripped, trailing `/` ignored). `llms.txt` SHALL be fetched at most once per origin per process (cached 24 h; failures retried after 5 min; size limit 2 MiB) through robots.txt and the rate limiter. A usable alternate (`Ok`, plain text, non-blank) SHALL be chunked and stored under the **page** URL; otherwise the HTML path is used. Crawl links SHALL always come from the HTML page. There SHALL be no option to disable alternates.

#### Scenario: llms.txt match
- **WHEN** `llms.txt` lists `https://x/guide.md` and `https://x/guide/` is indexed
- **THEN** the Markdown is stored under `https://x/guide/` and the result ends with ` (Markdown version: https://x/guide.md)`

#### Scenario: Blank alternate
- **WHEN** the alternate is empty
- **THEN** the page is indexed from its HTML

### Requirement: JavaScript rendering mode
Render mode SHALL be `never` (default), `auto` or `always`, set per process with `--render` or `SCRAPER_RENDER` and overridable per call. `auto` SHALL render only thin pages: fewer than 200 non-whitespace visible characters after HTML cleanup. Rendering SHALL apply only to the HTML branch after the alternate lookup; OpenAPI, plain-text and pages with a usable alternate are never rendered. An invalid mode SHALL return `Invalid render mode '{value}'. Use never, auto or always.`

#### Scenario: Auto on thin page
- **WHEN** mode is `auto` and the static page has 50 visible characters
- **THEN** the page is rendered and the result ends with ` (rendered)`

#### Scenario: Auto on full page
- **WHEN** mode is `auto` and the static page has 2000 visible characters
- **THEN** the static HTML is used

### Requirement: Rendering a page
The browser SHALL navigate to the final URL of the static fetch. Page requests SHALL be intercepted: `data:`/`blob:` allowed; images, media, fonts, stylesheets and other documents blocked; other `http(s)` subresources allowed only if robots.txt allows them (not rate-limited). The renderer SHALL wait for `load`, then for 500 ms without requests in flight, capped at 15 s, and use `document.documentElement.outerHTML` in place of the static HTML. Renders SHALL run one at a time per process. A failed or timed-out render SHALL fall back to the static HTML without counting as a failure.

#### Scenario: Render timeout
- **WHEN** a page keeps requests in flight past 15 s
- **THEN** the static HTML is indexed and nothing is counted as failed

### Requirement: Browser process
One headless browser per process SHALL start lazily on the first render, listen for DevTools only on `127.0.0.1` with a random port and a throwaway temp profile, and be terminated (profile deleted) on session close. If it exits, the next render SHALL start a new one. If no browser can be started, pages SHALL be indexed from static HTML: `index_page` appends `\n  (JavaScript rendering unavailable: {reason})`; `index_tree` emits one `[failed] JavaScript rendering unavailable: {reason}` line, not counted.

#### Scenario: No browser
- **WHEN** rendering is requested and no browser can be found or downloaded
- **THEN** the static page is indexed and the result notes rendering was unavailable

### Requirement: Locating a browser
The browser SHALL be located in order: `--chrome PATH` or `SCRAPER_CHROME` (error if missing); an installed Chrome, Chromium or Edge at standard locations; else download Chrome for Testing `chrome-headless-shell` at a pinned version, SHA-256-verified, into `data/browsers/chrome-headless-shell-{version}/`. `SCRAPER_NO_BROWSER_DOWNLOAD=1` SHALL skip the download. Download failure SHALL report `Failed to download browser: {reason}`.

#### Scenario: Download disabled
- **WHEN** no browser is installed and `SCRAPER_NO_BROWSER_DOWNLOAD=1`
- **THEN** nothing is downloaded and rendering is unavailable
