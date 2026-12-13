# openapi-indexing Specification

## Purpose
Detects OpenAPI/Swagger specs — served directly, behind API viewers, at well-known paths, embedded in code blocks, or uploaded — and indexes each operation as its own searchable record.

## Requirements

### Requirement: Operation documents
For each path × method (`get`, `post`, `put`, `patch`, `delete`) in `paths`, the indexer SHALL create one record with text:

```
# {METHOD} {path}
**API:** {info.title}
**Tags:** {tags}
**Summary:** {summary}
{description}
**Parameters:**
- {name} ({in}): {description}
**Request Body:**
{schema text}
**Response:**
{schema text of first 2xx response with content}
```

Absent sections SHALL be omitted. Operations SHALL NOT be chunked.

#### Scenario: Spec indexed
- **WHEN** a spec with 3 paths × 2 methods is indexed
- **THEN** 6 operation records are stored and the result is `Indexed 6 operations from {url}`

#### Scenario: Unsupported method
- **WHEN** a path has `head` and `get` operations
- **THEN** only `get` is indexed

### Requirement: Operation record fields
Operation records SHALL have `chunk_index = -1`, `is_openapi = true`, `api_path` and lower-case `api_method`. When `info.title` is missing or blank, `{info.title}` SHALL be the source's first `# ` Markdown heading, if any.

#### Scenario: Title fallback
- **WHEN** an embedded spec without `info.title` appears on a page headed `# Payments`
- **THEN** each operation shows `**API:** Payments`

### Requirement: Schema text
Schemas SHALL be rendered as property lines `{indent}- {name}{"*" if required} ({type})[: description]` with two spaces of indent per depth, arrays as `array[itemType]`, untyped objects with properties as `object`. `$ref` of the form `#/components/schemas/<Name>` SHALL be resolved; `allOf`/`anyOf`/`oneOf`, `properties` and `items` recursed into, to max depth 4, with cycle protection. For request/response content, the first media type with a schema SHALL be used.

#### Scenario: Cyclic schema
- **WHEN** schema `Node` has property `children: array[Node]`
- **THEN** rendering terminates and does not repeat `Node` indefinitely

### Requirement: API viewer discovery
When an HTML page (static or rendered) is indexed, spec URLs SHALL be collected, deduplicated and resolved against the page, from Redoc (`<redoc spec-url>` or `Redoc.init("…"` in an inline script), RapiDoc (`<rapi-doc spec-url>`), Scalar (`<script id="api-reference" data-url>`), Stoplight Elements (`<elements-api apiDescriptionUrl>`) and Swagger UI. Each spec that fetches as OpenAPI SHALL be indexed under the spec URL.

#### Scenario: Redoc page
- **WHEN** a page contains `<redoc spec-url="/api.json">`
- **THEN** `/api.json` is fetched and its operations indexed under its absolute URL, and the page result adds `\n  + {n} operations from {specUrl}`

#### Scenario: Not a spec
- **WHEN** a viewer's spec URL returns HTML
- **THEN** nothing is indexed for it

### Requirement: Swagger UI resolution
For each link ending `/swagger/index.html`, the indexer SHALL fetch `{base}/swagger-initializer.js` and use its `url: "…"` value (resolved against the origin) unless it contains `petstore`; otherwise it SHALL fetch `{base}/index.js` and use every `urls[].url` from its `JSON.parse('…')` argument.

#### Scenario: Petstore default ignored
- **WHEN** `swagger-initializer.js` still points at the petstore example
- **THEN** it is not indexed, and `index.js` is tried

#### Scenario: Multiple specs
- **WHEN** `index.js` lists two `urls`
- **THEN** both specs are indexed under their own URLs

### Requirement: Well-known spec paths
At the start of `index_tree`, the start URL's origin SHALL be probed at `/openapi.json`, `/openapi.yaml`, `/swagger.json`, `/v3/api-docs`, `/swagger/v1/swagger.json`, in order, through robots.txt and the rate limiter. Specs found SHALL be indexed under their URL (skipped if already indexed without `force`) and reported and counted like pages. Missing paths SHALL produce no output. `index_page` and `discover_links` SHALL NOT probe.

#### Scenario: Spec at well-known path
- **WHEN** `https://x/openapi.json` serves a spec and `index_tree("https://x/docs")` runs
- **THEN** progress shows `[indexed] https://x/openapi.json` and it counts in `indexed`

### Requirement: Embedded spec detection
Every text that is chunked (plain-text and Markdown responses, Markdown alternates, converted HTML, uploaded file text) SHALL be scanned for fenced code blocks, ignoring the info string. A block SHALL count as a spec if it contains `openapi` or `swagger` and `paths`, parses as JSON or YAML into an object with `paths` and `openapi` or `swagger`, and yields at least one operation. A spec without operations (e.g. schema-only) SHALL stay in the text so its content is still indexed.

#### Scenario: Schema-only spec
- **WHEN** a data-model page's code block holds an OpenAPI document with empty `paths` and only `components.schemas`
- **THEN** the block stays in the chunked text and the page is indexed

#### Scenario: Wrong language tag
- **WHEN** a spec block's fence has info string `text`
- **THEN** it is still detected

#### Scenario: Non-spec code block
- **WHEN** a code block contains JSON without `paths`
- **THEN** it stays in the chunked text

### Requirement: Embedded spec records
Each embedded spec SHALL yield operation records under the **source** URL. Operations from several blocks SHALL be merged, the first winning on duplicate IDs. Spec blocks SHALL be removed and the remainder chunked under the same source; if the remainder is blank or only Markdown headings, only operations SHALL be stored. Such a source SHALL count as OpenAPI, and its links SHALL still be followed when crawling.

#### Scenario: Mixed page
- **WHEN** a Markdown page has prose and a YAML spec block with 2 operations
- **THEN** the result is `Indexed 2 operations and {m} chunks from {url}`

#### Scenario: Heading-only remainder
- **WHEN** a page is just `# Create user` plus a spec block
- **THEN** only operation records are stored, titled from the heading when `info.title` is missing

#### Scenario: Crawl continues
- **WHEN** `index_tree` reaches a page with an embedded spec
- **THEN** the page's links are still followed
