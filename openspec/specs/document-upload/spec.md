# document-upload Specification

## Purpose
Lets users add local files (PDF, DOCX, XLSX, JSON/YAML, TXT, MD) to a namespace, keeps the originals on disk, and can rebuild their search records from the stored files.

## Requirements

### Requirement: Upload storage
Uploaded files SHALL be stored at `data/uploads/<ns>/<filename>`. Filenames SHALL be reduced to their last path component; empty names, `.`, `..` and paths that resolve outside the namespace folder SHALL be rejected with `Invalid filename '{name}'`. Re-uploading the same name SHALL overwrite and re-index. If indexing a new upload fails or extracts no content, the stored file SHALL be deleted.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|upload_document| Name{"Safe final filename?"}
    Name -->|No| Reject["Reject filename"]
    Name -->|Yes| Store["Store or overwrite in namespace uploads"]
    Store --> Index{"Indexing succeeds with content?"}
    Index -->|Yes| Done["Keep file and indexed records"]
    Index -->|No, new file| Remove["Remove new upload"]
```

#### Scenario: Path traversal
- **WHEN** a file named `../../etc/passwd.txt` is uploaded
- **THEN** it is stored as `data/uploads/<ns>/passwd.txt`, never outside the namespace folder

#### Scenario: Dot name
- **WHEN** a file named `..` is uploaded
- **THEN** the result is `Invalid filename '..'` and nothing is stored

#### Scenario: Failed upload cleaned up
- **WHEN** an uploaded `.pdf` is corrupt
- **THEN** the result is `Failed to read {name}: {message}` and the file is not kept

### Requirement: Supported file types
Files SHALL be indexed under `file://{ns}/{filename}`, chosen by extension (case-insensitive): `.json`, `.yaml`, `.yml`, `.pdf`, `.docx`, `.xlsx`, `.txt`, `.md`. `.doc` SHALL be rejected with `.doc is not supported — convert to .docx first.`; any other type with `Unsupported file type: {suffix}`.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|Upload file| Type{"File extension, ignoring case"}
    Type -->|Supported| Index["Index under the namespace file URL"]
    Type -->|doc| Convert["Ask caller to convert to docx"]
    Type -->|Other| Reject["Report unsupported file type"]
```

#### Scenario: Unsupported
- **WHEN** `image.png` is uploaded
- **THEN** the result is `Unsupported file type: .png`

#### Scenario: Legacy Word
- **WHEN** `notes.doc` is uploaded
- **THEN** the result is `.doc is not supported — convert to .docx first.`

### Requirement: Structured data files
`.json`, `.yaml` and `.yml` files that are OpenAPI specs (object with `paths` and `openapi` or `swagger`) SHALL be indexed as operations. Other such files SHALL be indexed as text: JSON pretty-printed with 2-space indent, YAML as raw text.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|Upload JSON or YAML| API{"OpenAPI object with paths?"}
    API -->|Yes| Operations["Index operations"]
    API -->|No| Text["Index pretty-printed JSON or raw YAML as text"]
```

#### Scenario: OpenAPI upload
- **WHEN** `openapi.yaml` with a valid spec is uploaded
- **THEN** its operations are indexed under `file://{ns}/openapi.yaml`

#### Scenario: Plain JSON
- **WHEN** `config.json` without `paths` is uploaded
- **THEN** its pretty-printed text is chunked

### Requirement: Document text extraction
Text SHALL be extracted from `.pdf` page by page, from `.docx` as non-empty paragraphs, from `.txt`/`.md` as UTF-8, and from `.xlsx` as `# {sheetName}` per sheet followed by each non-empty row's non-blank cells joined with tabs (formula cells as cached values).

```mermaid
flowchart LR
    Caller(["Caller"]) -->|Upload document| Type{"File type"}
    Type -->|PDF| Pages["Extract text page by page"]
    Type -->|DOCX| Paragraphs["Extract non-empty paragraphs"]
    Type -->|TXT or Markdown| Text["Decode UTF-8"]
    Type -->|XLSX| Sheets["Add sheet headings and tab-separated cells; use cached formulas"]
```

#### Scenario: Spreadsheet
- **WHEN** a workbook with sheets `Prices` and `Notes` is uploaded
- **THEN** the text has `# Prices` and `# Notes` sections with tab-separated rows

### Requirement: Upload results
Indexing a file SHALL return `Indexed {n} chunks from {name}`, `Indexed {n} operations from {name}`, `Indexed {n} operations and {m} chunks from {name}` or `No content extracted from {name}`. A parse error SHALL return `Failed to read {name}: {message}`.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|Upload file| Outcome{"Indexing outcome"}
    Outcome -->|Indexed| Counts["Return chunk and/or operation counts"]
    Outcome -->|Empty| Empty["Report no content extracted"]
    Outcome -->|Parse error| Error["Report filename and read failure"]
```

#### Scenario: Empty file
- **WHEN** an empty `.txt` is uploaded
- **THEN** the result is `No content extracted from {name}` and the file is not kept

### Requirement: List documents
Listing SHALL return stored files sorted by name as `{name, size, content_type, indexed}`, where `indexed` is true when the namespace has records for `file://{ns}/{name}`. With no active namespace it SHALL return an empty list.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|list_documents| Active{"Active namespace?"}
    Active -->|No| Empty["Return empty list"]
    Active -->|Yes| Files["Sort stored files by name"]
    Files --> Result["Return name, size, content type, and indexed status"]
```

#### Scenario: After clear
- **WHEN** `clear_index` has run
- **THEN** every listed document has `indexed = false`

### Requirement: Delete document
Deleting a document SHALL remove its records and its file, returning `Deleted {filename}`, or `File {filename} not found` if absent.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|delete_document| Exists{"Stored file exists?"}
    Exists -->|No| Missing["Report file not found"]
    Exists -->|Yes| Remove["Remove file and indexed records"]
    Remove --> Result["Report deletion"]
```

#### Scenario: Delete
- **WHEN** `delete_document("a.pdf")` is called
- **THEN** search no longer returns its chunks and the file is gone

### Requirement: Clear index keeps files
`clear_index` SHALL delete all records in the namespace and keep uploaded files, returning `Deleted {n} documents from index.` or `Index already empty.`

```mermaid
flowchart LR
    Caller(["Caller"]) -->|clear_index| Records{"Index has records?"}
    Records -->|No| Empty["Report index already empty"]
    Records -->|Yes| Clear["Delete records; leave uploads untouched"]
    Clear --> Result["Report deleted record count"]
```

#### Scenario: Clear
- **WHEN** a namespace with 120 records is cleared
- **THEN** the result is `Deleted 120 documents from index.` and `data/uploads/<ns>/` is unchanged

### Requirement: Re-index documents
`reindex_documents(filename?)` SHALL rebuild records from stored files without re-uploading, each file processed exactly as an upload and replacing its records. With a filename, only that file is re-indexed; without, every stored file, sorted by name, sequentially, followed by `Re-indexed {ok} of {total} documents.` The operation SHALL be cancellable between files.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|reindex_documents| Scope{"Filename supplied?"}
    Scope -->|Yes| One["Process only that stored file"]
    Scope -->|No| All["Process files in name order; allow cancellation between files"]
    One --> Replace["Rebuild records without re-uploading"]
    All --> Replace
```

#### Scenario: Missing file
- **WHEN** `reindex_documents("nope.pdf")` is called and it is not stored
- **THEN** the result is `File nope.pdf not found`

#### Scenario: Nothing stored
- **WHEN** `reindex_documents()` runs on a namespace with no uploads
- **THEN** the result is `No documents to re-index.`

#### Scenario: Re-index all after clear
- **WHEN** `clear_index` then `reindex_documents()` run on a namespace with 3 files
- **THEN** each file gets a result line and the summary is `Re-indexed 3 of 3 documents.`

### Requirement: Re-index failures keep data
When re-indexing a stored file fails (unsupported, no content, parse error), the failure SHALL be reported for that file, its stored file and existing records SHALL be kept, and the remaining files SHALL still be processed.

```mermaid
flowchart LR
    Caller(["Caller"]) -->|Re-index stored documents| Result{"File re-indexing failed?"}
    Result -->|Yes| Preserve["Report failure; keep file and prior records"]
    Result -->|No| Replace["Replace records"]
    Preserve --> Next["Continue with remaining files"]
    Replace --> Next
```

#### Scenario: One failure
- **WHEN** one of 3 files is corrupt
- **THEN** the other 2 are re-indexed, the corrupt file stays on disk with its old records, and the summary is `Re-indexed 2 of 3 documents.`
