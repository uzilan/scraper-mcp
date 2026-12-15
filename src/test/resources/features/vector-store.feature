# Mirrors openspec/specs/vector-store/spec.md. Scenario names match the spec's scenario names.
@spec-vector-store
Feature: vector-store

  Rule: Index per namespace

    Scenario: New namespace metadata
      When I create namespace "meta-ns"
      Then namespace.json of "meta-ns" has embeddingModel "sentence-transformers/all-MiniLM-L6-v2"
      And namespace.json of "meta-ns" has dimensions 384
      And namespace.json of "meta-ns" has similarity "COSINE"
      And namespace.json of "meta-ns" has the current schema version

  Rule: Incompatible namespaces

    Scenario: Old model
      Given namespace "old-ns" is active
      And namespace.json of "old-ns" says dimensions 768
      When I search for "anything" with 5 results
      Then the result is "Namespace 'old-ns' was built with a different embedding model. Clear and re-index it."

  Rule: Deterministic record IDs

    Scenario: Operation without operationId
      Given namespace "docs" is active
      And "https://x/openapi.json" serves an OpenAPI spec with "GET /users/{id}" without operationId
      When I index page "https://x/openapi.json"
      Then source "https://x/openapi.json" has a record with ID "https://x/openapi.json::get_/users/{id}"

  Rule: Atomic source replacement

    Scenario: Page got shorter
      Given namespace "docs" is active
      And source "https://d.com/p" is stored with 5 chunks
      When source "https://d.com/p" is stored with 3 chunks
      Then source "https://d.com/p" has exactly 3 records
      And no record IDs are duplicated

    Scenario: Empty write
      Given namespace "docs" is active
      And source "https://d.com/p" is stored with 2 chunks
      When source "https://d.com/p" is stored with 0 chunks
      Then source "https://d.com/p" has exactly 2 records

  Rule: Cross-process write safety

    Scenario: Concurrent writers
      Given namespace "docs" is active
      And another process holds the write lock on "docs"
      When this process writes to "docs"
      Then the result is "Namespace 'docs' is busy: another scraper process is writing to it."
      And the other process can still finish its write

    Scenario: Reader sees other process
      Given namespace "docs" is active
      And another process commits source "https://d.com/other" with 2 chunks to "docs"
      Then this process sees source "https://d.com/other" with 2 records

  Rule: Relevance score

    Scenario: Conversion
      When Lucene returns score 0.905
      Then relevance is 0.81

  Rule: Source aggregation

    Scenario: Mixed source
      Given namespace "docs" is active
      And source "https://d.com/mixed" is stored with 2 operations and 1 text chunk
      Then the source summary for "https://d.com/mixed" shows 3 records and is OpenAPI

  Rule: Embeddings

    Scenario: Unit vectors
      When the model's token vectors for a text are pooled
      Then the embedding has 384 components and unit length

  Rule: Model download and warm-up

    Scenario: Corrupt download
      Given the model download serves files with the wrong SHA-256
      When the embedding model warms up
      Then the warm-up fails with a checksum mismatch
      And no model file is left in the model directory

    Scenario: Retry after failure
      Given a warm-up that fails on its first attempt
      When warm-up is started, fails, and is started again
      Then a second attempt runs and succeeds
