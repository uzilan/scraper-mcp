# vector-store Specification

## Purpose
Stores chunk and OpenAPI-operation records with their embeddings in one local Lucene index per namespace, supports atomic per-source replacement, nearest-neighbour queries and per-source aggregation, and lets the TUI and MCP processes share the index safely.

## Requirements

### Requirement: Index per namespace
Each namespace SHALL have one Lucene index at `data/index/<ns>/` with a `namespace.json` holding `name`, `createdAt`, `schemaVersion`, `embeddingModel`, `dimensions` and `similarity`. Each Lucene document SHALL be one record with fields `id`, `source_url`, `chunk_index` (`-1` for OpenAPI operations), `text`, `embedding` (384-dim, cosine), `is_openapi`, `api_path`, `api_method` and `indexed_at`.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|Create or use namespace| Namespace["Open that namespace's Lucene index"]
    Namespace --> Metadata["Read or create namespace metadata"]
    Namespace --> Records["Store one Lucene document per chunk or operation"]
```

#### Scenario: New namespace metadata
- **WHEN** a namespace is created
- **THEN** its `namespace.json` records `sentence-transformers/all-MiniLM-L6-v2`, `384` dimensions, `COSINE` similarity and the current schema version

### Requirement: Incompatible namespaces
If a namespace's `embeddingModel`, `dimensions` or `schemaVersion` differ from the running build, it SHALL still be listed but marked incompatible, and indexing and search SHALL return `Namespace '{ns}' was built with a different embedding model. Clear and re-index it.`

```mermaid
flowchart LR
    Caller(["Caller"]) -->|Access namespace| Check{"Model, dimensions, and schema match?"}
    Check -->|Yes| Work["Index and search normally"]
    Check -->|No| List["Still list it as incompatible"]
    Check -->|No| Block["Block indexing and search; advise clear and re-index"]
```

#### Scenario: Old model
- **WHEN** `namespace.json` has `dimensions: 768` and `search_docs` is called
- **THEN** the incompatible-model message is returned

### Requirement: Deterministic record IDs
Text chunk IDs SHALL be `{source_url}::{chunk_index}` (0-based). OpenAPI operation IDs SHALL be `{source_url}::{operationId}`, or `{source_url}::{method}_{path}` when `operationId` is missing.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> Kind{"Record type"}
    Kind -->|Text chunk| Chunk["Source URL plus zero-based chunk index"]
    Kind -->|Operation with ID| Operation["Source URL plus operation ID"]
    Kind -->|Operation without ID| Fallback["Source URL plus method and path"]
```

#### Scenario: Operation without operationId
- **WHEN** `GET /users/{id}` has no `operationId` in spec `https://x/openapi.json`
- **THEN** its ID is `https://x/openapi.json::get_/users/{id}`

### Requirement: Atomic source replacement
Writing records for a source SHALL, in one commit, delete all existing records with that `source_url` and add the new ones. Writing an empty record list SHALL be a no-op.

```mermaid
flowchart LR
    Indexer(["Indexer"]) --> Records{"Replacement records present?"}
    Records -->|No| Ignore["Leave index unchanged"]
    Records -->|Yes| Replace["Delete old source records and add replacements"]
    Replace --> Commit["Commit both changes together"]
```

#### Scenario: Page got shorter
- **WHEN** a source with 5 chunks is re-indexed and now yields 3
- **THEN** exactly 3 records remain for it, with no duplicates

#### Scenario: Empty write
- **WHEN** a source yields no records
- **THEN** its existing records are left untouched

### Requirement: Cross-process write safety
The store SHALL open a Lucene writer only for the duration of a mutating operation. If another process holds the index lock, it SHALL retry for up to 5 s, then fail with `Namespace '{ns}' is busy: another scraper process is writing to it.` Reads SHALL never block and SHALL see commits from other processes. Long operations (`index_tree`) SHALL hold one writer and commit after every page.

```mermaid
flowchart LR
    Process(["Scraper process"]) --> Work{"Read or mutate?"}
    Work -->|Read| Read["See committed records without blocking"]
    Work -->|Mutate| Lock{"Writer lock acquired within 5 s?"}
    Lock -->|No| Busy["Report namespace busy"]
    Lock -->|Yes| Write["Hold writer for operation; commit each crawled page"]
    Write --> Release["Release writer"]
```

#### Scenario: Concurrent writers
- **WHEN** the MCP server is crawling namespace `x` and the TUI tries to write to `x` for over 5 s
- **THEN** the TUI write fails with the busy message, and the crawl continues

#### Scenario: Reader sees other process
- **WHEN** one process commits a page
- **THEN** the next read in the other process includes it

### Requirement: Relevance score
Relevance SHALL be the cosine similarity between query and record embeddings, computed from Lucene's COSINE score as `round(max(0, 2 * score - 1), 3)`.

```mermaid
flowchart LR
    Search(["Search"]) --> Score["Read Lucene COSINE score"]
    Score --> Convert["Double score and subtract one"]
    Convert --> Relevance["Clamp to zero and round to three decimals"]
```

#### Scenario: Conversion
- **WHEN** Lucene returns score `0.905`
- **THEN** relevance is `0.81`

### Requirement: Source aggregation
The store SHALL list sources as `{url, chunks, isOpenapi}` sorted by URL, counting live records per `source_url`. A source with any OpenAPI record SHALL count as OpenAPI. Records for one source SHALL be retrievable ordered by `chunk_index`, then `id`.

```mermaid
flowchart LR
    Caller(["Caller"]) --> View{"Browsing sources or one source?"}
    View -->|All sources| Group["Group by source URL; count live records"]
    Group --> List["Sort by URL and flag sources with any API record"]
    View -->|One source| Records["Return records ordered by chunk index, then ID"]
```

#### Scenario: Mixed source
- **WHEN** a source has 2 operations and 1 text chunk
- **THEN** its summary shows 3 records and `isOpenapi = true`

### Requirement: Embeddings
Embeddings SHALL come from `sentence-transformers/all-MiniLM-L6-v2` run locally with ONNX Runtime on CPU: max 256 tokens with truncation, mean pooling weighted by attention mask, L2-normalized, 384 dimensions, batches of 32. The application SHALL never call a remote model or LLM.

```mermaid
flowchart LR
    Caller(["Indexer or search"]) --> Text["Batch inputs by 32; truncate at 256 tokens"]
    Text --> Model["Run local ONNX MiniLM on CPU"]
    Model --> Pool["Mean-pool using attention mask"]
    Pool --> Result["Return normalized 384-dimensional vectors"]
```

#### Scenario: Unit vectors
- **WHEN** any text is embedded
- **THEN** the result has 384 components and unit length

### Requirement: Model download and warm-up
On first use the model and tokenizer SHALL be downloaded from a pinned Hugging Face revision into `data/models/all-MiniLM-L6-v2/` (or `SCRAPER_MODEL_DIR`), via temp file and atomic move, with SHA-256 verification. Failure SHALL report `Failed to download embedding model: {reason}`. Warm-up SHALL run at most once at a time per process and be shared by all embed calls; after a failure, the next embed call SHALL retry.

```mermaid
flowchart LR
    Caller(["Embedding caller"]) --> Warm["Join shared per-process warm-up"]
    Warm --> Fetch["On first use, download pinned model and tokenizer to temp files"]
    Fetch --> Check{"Download and SHA-256 checks succeed?"}
    Check -->|Yes| Install["Move into place atomically"]
    Check -->|No| Error["Report failure; next embed call retries"]
```

#### Scenario: Corrupt download
- **WHEN** the downloaded model's SHA-256 does not match
- **THEN** no model file is left in place and the download-failed message is reported

#### Scenario: Retry after failure
- **WHEN** warm-up failed and `embed` is called again
- **THEN** a new warm-up attempt starts
