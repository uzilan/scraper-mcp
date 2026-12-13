# document-upload Specification

## Purpose
Lets users add local files (PDF, DOCX, XLSX, JSON/YAML, TXT, MD) to a namespace, keeps the originals on disk, and can rebuild their search records from the stored files.

## Requirements

### Requirement: Upload storage
Uploaded files SHALL be stored at `data/uploads/<ns>/<filename>`. Filenames SHALL be reduced to their last path component; empty names, `.`, `..` and paths that resolve outside the namespace folder SHALL be rejected with `Invalid filename '{name}'`. Re-uploading the same name SHALL overwrite and re-index. If indexing a new upload fails or extracts no content, the stored file SHALL be deleted.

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

#### Scenario: Unsupported
- **WHEN** `image.png` is uploaded
- **THEN** the result is `Unsupported file type: .png`

#### Scenario: Legacy Word
- **WHEN** `notes.doc` is uploaded
- **THEN** the result is `.doc is not supported — convert to .docx first.`

### Requirement: Structured data files
`.json`, `.yaml` and `.yml` files that are OpenAPI specs (object with `paths` and `openapi` or `swagger`) SHALL be indexed as operations. Other such files SHALL be indexed as text: JSON pretty-printed with 2-space indent, YAML as raw text.

#### Scenario: OpenAPI upload
- **WHEN** `openapi.yaml` with a valid spec is uploaded
- **THEN** its operations are indexed under `file://{ns}/openapi.yaml`

#### Scenario: Plain JSON
- **WHEN** `config.json` without `paths` is uploaded
- **THEN** its pretty-printed text is chunked

### Requirement: Document text extraction
Text SHALL be extracted from `.pdf` page by page, from `.docx` as non-empty paragraphs, from `.txt`/`.md` as UTF-8, and from `.xlsx` as `# {sheetName}` per sheet followed by each non-empty row's non-blank cells joined with tabs (formula cells as cached values).

#### Scenario: Spreadsheet
- **WHEN** a workbook with sheets `Prices` and `Notes` is uploaded
- **THEN** the text has `# Prices` and `# Notes` sections with tab-separated rows

### Requirement: Upload results
Indexing a file SHALL return `Indexed {n} chunks from {name}`, `Indexed {n} operations from {name}`, `Indexed {n} operations and {m} chunks from {name}` or `No content extracted from {name}`. A parse error SHALL return `Failed to read {name}: {message}`.

#### Scenario: Empty file
- **WHEN** an empty `.txt` is uploaded
- **THEN** the result is `No content extracted from {name}` and the file is not kept

### Requirement: List documents
Listing SHALL return stored files sorted by name as `{name, size, content_type, indexed}`, where `indexed` is true when the namespace has records for `file://{ns}/{name}`. With no active namespace it SHALL return an empty list.

#### Scenario: After clear
- **WHEN** `clear_index` has run
- **THEN** every listed document has `indexed = false`

### Requirement: Delete document
Deleting a document SHALL remove its records and its file, returning `Deleted {filename}`, or `File {filename} not found` if absent.

#### Scenario: Delete
- **WHEN** `delete_document("a.pdf")` is called
- **THEN** search no longer returns its chunks and the file is gone

### Requirement: Clear index keeps files
`clear_index` SHALL delete all records in the namespace and keep uploaded files, returning `Deleted {n} documents from index.` or `Index already empty.`

#### Scenario: Clear
- **WHEN** a namespace with 120 records is cleared
- **THEN** the result is `Deleted 120 documents from index.` and `data/uploads/<ns>/` is unchanged

### Requirement: Re-index documents
`reindex_documents(filename?)` SHALL rebuild records from stored files without re-uploading, each file processed exactly as an upload and replacing its records. With a filename, only that file is re-indexed; without, every stored file, sorted by name, sequentially, followed by `Re-indexed {ok} of {total} documents.` The operation SHALL be cancellable between files.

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

#### Scenario: One failure
- **WHEN** one of 3 files is corrupt
- **THEN** the other 2 are re-indexed, the corrupt file stays on disk with its old records, and the summary is `Re-indexed 2 of 3 documents.`
