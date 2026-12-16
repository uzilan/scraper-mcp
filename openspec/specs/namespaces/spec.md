# namespaces Specification

## Purpose
Namespaces are isolated libraries of indexed content. Each has its own vector index and uploads folder, and every indexing and search operation works on the active namespace of the current process.

## Requirements

### Requirement: Namespace naming
A namespace name SHALL match `^[a-zA-Z0-9][a-zA-Z0-9_-]{1,61}[a-zA-Z0-9]$` (3–63 characters, alphanumerics, `-`, `_`, starting and ending with an alphanumeric). Names map 1:1 to directory names. On case-insensitive filesystems, creating a namespace whose name differs from an existing one only by case SHALL treat it as the existing namespace.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|create_namespace with a name| Name{"Valid namespace name?"}
    Name -->|No| Reject["Reject; create nothing"]
    Name -->|Yes| Collision{"Case-only match on a case-insensitive filesystem?"}
    Collision -->|Yes| Reuse["Use the existing namespace"]
    Collision -->|No| Directory["Use the exact name as the directory name"]
```

#### Scenario: Invalid name rejected
- **WHEN** `create_namespace` is called with `-ab` or a 2-character or 64-character name
- **THEN** it returns `Invalid name '{name}'. Use 3-63 chars, alphanumeric + hyphens/underscores only.` and creates nothing

#### Scenario: Case collision
- **WHEN** `Docs` exists on a case-insensitive filesystem and `create_namespace("docs")` is called
- **THEN** no second directory is created and the existing namespace is used

### Requirement: Create namespace
Creating a namespace SHALL create its index directory with `namespace.json` if missing, and make it the active namespace. Creation SHALL be idempotent.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|create_namespace| Exists{"Namespace exists?"}
    Exists -->|Yes| Keep["Leave existing data untouched"]
    Exists -->|No| Create["Create index directory and namespace.json"]
    Keep --> Active["Make it active"]
    Create --> Active
```

#### Scenario: Create new
- **WHEN** `create_namespace("payments-api")` is called and it does not exist
- **THEN** it is created, becomes active, and the result is `Namespace 'payments-api' created and is now active.`

#### Scenario: Create existing
- **WHEN** `create_namespace` is called with an existing name
- **THEN** the same success message is returned, data is untouched, and it becomes active

### Requirement: Use namespace
Switching SHALL set the active namespace only if it exists.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|use_namespace| Exists{"Requested namespace exists?"}
    Exists -->|Yes| Switch["Make it active"]
    Exists -->|No| Keep["Report not found; keep current selection"]
```

#### Scenario: Use existing
- **WHEN** `use_namespace("x")` is called and `x` exists
- **THEN** `x` becomes active and the result is `Using namespace 'x'.`

#### Scenario: Use missing
- **WHEN** `use_namespace("x")` is called and `x` does not exist
- **THEN** the active namespace is unchanged and the result is `Namespace 'x' does not exist. Call create_namespace('x') first.`

### Requirement: Delete namespace
Deleting a namespace SHALL close its index handles, delete its index directory and its uploads folder recursively, and clear the active namespace if it was the one deleted.

```mermaid
flowchart TD
    Caller(["Caller"]) -->|delete_namespace| Exists{"Namespace exists?"}
    Exists -->|No| Missing["Report not found"]
    Exists -->|Yes| Close["Close index handles"]
    Close --> Remove["Delete index and uploads directories recursively"]
    Remove --> Active{"Was it active?"}
    Active -->|Yes| Clear["Clear active namespace"]
    Active -->|No| Keep["Keep current selection"]
```

#### Scenario: Delete active
- **WHEN** the active namespace `x` is deleted
- **THEN** `data/index/x/` and `data/uploads/x/` are gone, no namespace is active, and the result is `Namespace 'x' deleted.`

#### Scenario: Delete missing
- **WHEN** `delete_namespace("x")` is called and `x` does not exist
- **THEN** the result is `Namespace 'x' does not exist.`

### Requirement: List namespaces
Listing SHALL return namespace names sorted, including incompatible ones. A directory under `data/index/` SHALL count as a namespace only if its name is valid and it contains `namespace.json`.

```mermaid
flowchart LR
    Caller(["Caller"]) --> List["list_namespaces"]
    List --> Filter["Valid name and namespace.json"]
    Filter --> Sort["Sort names; include incompatible namespaces"]
```

#### Scenario: Stray directory ignored
- **WHEN** `data/index/tmp/` exists without `namespace.json`
- **THEN** `list_namespaces` does not include `tmp`

### Requirement: Current namespace
`current_namespace` SHALL return the active name or `No namespace selected.`

```mermaid
flowchart LR
    Caller(["Caller"]) -->|current_namespace| Active{"Active namespace?"}
    Active -->|Yes| Selected["Return the active name"]
    Active -->|No| Unselected["No namespace selected."]
```

#### Scenario: No current namespace
- **WHEN** `current_namespace` is called with no active namespace
- **THEN** it returns `No namespace selected.`

### Requirement: Per-process session
Each process SHALL hold one session with its own active namespace. Switching namespace in one process (TUI or MCP server) SHALL NOT affect another. The MCP server SHALL NOT persist the active namespace.

```mermaid
sequenceDiagram
    actor Caller
    participant TUI
    participant MCP
    Caller->>TUI: Select namespace a
    TUI->>TUI: Switch active namespace to a
    Caller->>MCP: Request a tool call
    MCP->>MCP: Next tool call still uses b
    Note right of MCP: Active selection is not persisted
```

#### Scenario: Independent processes
- **WHEN** the TUI switches to `a` while the MCP server has `b` active
- **THEN** MCP tool calls still operate on `b`

### Requirement: No active namespace
Operations that need a namespace SHALL fail with `No namespace selected. Call use_namespace(name) first.` when none is active.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|index_page| Active{"Active namespace?"}
    Active -->|Yes| Continue["Continue in that namespace"]
    Active -->|No| Stop["Ask caller to select a namespace; fetch nothing"]
```

#### Scenario: Index without namespace
- **WHEN** `index_page` is called with no active namespace
- **THEN** it returns `No namespace selected. Call use_namespace(name) first.` and fetches nothing

### Requirement: Data directory
The data directory SHALL default to `./data` relative to the working directory, overridable with `--data-dir` or env `SCRAPER_DATA_DIR`. It SHALL hold `index/<ns>/`, `uploads/<ns>/`, `models/`, `browsers/`, `logs/` and `tui_state.json`.

```mermaid
flowchart TD
    Operator(["Operator"]) -->|Start scraper| Root["Data directory: ./data unless overridden"]
    Root --> Namespaced["Per namespace: index and uploads directories"]
    Root --> Shared["Shared: models, browsers, and logs"]
    Root --> State["tui_state.json"]
```

#### Scenario: Override via env
- **WHEN** `SCRAPER_DATA_DIR=/tmp/s` is set and no `--data-dir` is given
- **THEN** all indexes, uploads, models and logs live under `/tmp/s`
