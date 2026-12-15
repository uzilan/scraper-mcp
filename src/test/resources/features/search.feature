# Mirrors openspec/specs/search/spec.md. Scenario names match the spec's scenario names.
@spec-search
Feature: search

  Rule: Semantic search

    Scenario: Results with references
      Given namespace "docs" is active
      And page "https://d.com/refunds" with 2 chunks about "refunds issued post endpoint" is indexed
      And page "https://d.com/charges" with 1 chunk about "charges refunds follow" is indexed
      And page "https://d.com/cats" with 1 chunk about "felines whiskers" is indexed
      When I search for "how are refunds issued" with 5 results
      Then the search returns 3 results in descending relevance
      And the references are "https://d.com/refunds, https://d.com/charges"

    Scenario: k clamped
      Given namespace "docs" is active
      And 10 pages about "common topic" are indexed
      When I search for "common topic" with 50 results
      Then the search returns 10 results in descending relevance

    Scenario: Non-positive n_results
      Given namespace "docs" is active
      And 3 pages about "common topic" are indexed
      When I search for "common topic" with 0 results
      Then the search returns 1 results in descending relevance

  Rule: Search errors

    Scenario: Empty namespace
      Given namespace "docs" is active
      When I search for "anything" with 5 results
      Then the result is "Namespace is empty. Call index_page(url) first."

  Rule: No LLM calls

    Scenario: Offline after setup
      Given namespace "docs" is active
      And page "https://d.com/refunds" with 1 chunk about "refunds issued" is indexed
      And the network is unavailable
      When I search for "refunds" with 5 results
      Then the search returns 1 results in descending relevance
      And no HTTP request was made during the search
