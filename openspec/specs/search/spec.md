# search Specification

## Purpose
Answers natural-language queries against the active namespace with the most relevant stored passages, their source URLs and relevance scores, so the caller can write an answer with references.

## Requirements

### Requirement: Semantic search
`search_docs(query, n_results = 5)` SHALL embed the query, retrieve `k = min(max(n_results, 1), count)` nearest records, convert scores to relevance (see `vector-store`), drop hits with relevance ≤ 0, and return `{results: [{text, source_url, relevance_score}], references: [...]}` where `references` are the unique source URLs in first-seen order.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|search_docs| Embed["Embed query locally"]
    Embed --> Nearest["Retrieve nearest records within result limit"]
    Nearest --> Filter["Convert scores; drop non-positive relevance"]
    Filter --> Result["Return ranked passages and unique source URLs"]
```

#### Scenario: Results with references
- **WHEN** a query matches 3 chunks from 2 pages
- **THEN** 3 results are returned in relevance order and `references` lists the 2 URLs in order of first appearance

#### Scenario: k clamped
- **WHEN** `n_results = 50` and the namespace has 10 records
- **THEN** at most 10 results are returned

#### Scenario: Non-positive n_results
- **WHEN** `n_results = 0`
- **THEN** it is treated as 1

### Requirement: Search errors
Search SHALL return `{"error": "..."}` with `No namespace selected. Call use_namespace(name) first.` when none is active, and `Namespace is empty. Call index_page(url) first.` when the namespace has no records.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|search_docs| Active{"Active namespace?"}
    Active -->|No| Select["Return error: select a namespace"]
    Active -->|Yes| Records{"Has records?"}
    Records -->|No| Index["Return error: index a page first"]
    Records -->|Yes| Search["Continue search"]
```

#### Scenario: Empty namespace
- **WHEN** `search_docs` runs on a new namespace
- **THEN** it returns `{"error": "Namespace is empty. Call index_page(url) first."}`

### Requirement: No LLM calls
Search SHALL return stored passages only; the application SHALL NOT generate answers or send indexed content to any external service.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|search_docs| Search["Search local index"]
    Search --> Result["Return stored passages; no LLM or external service"]
```

#### Scenario: Offline after setup
- **WHEN** the model is downloaded and the network is unavailable
- **THEN** search still works
