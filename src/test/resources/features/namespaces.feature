# Mirrors openspec/specs/namespaces/spec.md. Scenario names match the spec's scenario names.
@spec-namespaces
Feature: namespaces

  Rule: Namespace naming

    Scenario Outline: Invalid name rejected
      When I create namespace "<name>"
      Then the result is "Invalid name '<name>'. Use 3-63 chars, alphanumeric + hyphens/underscores only."
      And no namespaces exist

      Examples:
        | name                                                             |
        | -ab                                                              |
        | ab                                                               |
        | aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa |

    Scenario: Case collision
      Given namespace "Docs" exists
      When I create namespace "docs"
      Then the namespaces are "Docs"
      And the active namespace is "Docs"

  Rule: Create namespace

    Scenario: Create new
      When I create namespace "payments-api"
      Then the result is "Namespace 'payments-api' created and is now active."
      And the active namespace is "payments-api"
      And namespace "payments-api" has a namespace.json

    Scenario: Create existing
      Given namespace "docs" exists
      And namespace "other" is active
      When I create namespace "docs"
      Then the result is "Namespace 'docs' created and is now active."
      And the active namespace is "docs"
      And the namespaces are "docs, other"

  Rule: Use namespace

    Scenario: Use existing
      Given namespace "x-docs" exists
      When I use namespace "x-docs"
      Then the result is "Using namespace 'x-docs'."
      And the active namespace is "x-docs"

    Scenario: Use missing
      Given namespace "docs" is active
      When I use namespace "nope"
      Then the result is "Namespace 'nope' does not exist. Call create_namespace('nope') first."
      And the active namespace is "docs"

  Rule: Delete namespace

    Scenario: Delete active
      Given namespace "x-docs" is active
      And namespace "x-docs" has an uploaded file "a.txt"
      When I delete namespace "x-docs"
      Then the result is "Namespace 'x-docs' deleted."
      And no namespace is active
      And the index directory of "x-docs" is gone
      And the uploads directory of "x-docs" is gone

    Scenario: Delete missing
      When I delete namespace "x-docs"
      Then the result is "Namespace 'x-docs' does not exist."

  Rule: List namespaces

    Scenario: Stray directory ignored
      Given namespace "docs" exists
      And the index directory has a folder "tmp" without namespace.json
      Then the namespaces are "docs"

  Rule: Current namespace

    Scenario: No current namespace
      Then the current namespace is "No namespace selected."

  Rule: Per-process session

    Scenario: Independent processes
      Given namespaces "a-ns" and "b-ns" exist
      And a second process sharing the data directory has "b-ns" active
      When I use namespace "a-ns"
      Then the second process's active namespace is still "b-ns"

  Rule: No active namespace

    Scenario: Index without namespace
      Given no namespace has been selected
      When I index page "https://docs.example.com/"
      Then the result is "No namespace selected. Call use_namespace(name) first."
      And no HTTP request was made

  Rule: Data directory

    Scenario: Override via env
      Given environment variable SCRAPER_DATA_DIR is "/tmp/s"
      When the data directory is resolved without --data-dir
      Then the data directory is "/tmp/s"
      And the index directory is "/tmp/s/index"
      And the uploads directory is "/tmp/s/uploads"
