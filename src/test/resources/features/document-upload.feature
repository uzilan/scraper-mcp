# Mirrors openspec/specs/document-upload/spec.md. Scenario names match the spec's scenario names.
@spec-document-upload
Feature: document-upload

  Background:
    Given namespace "docs" is active

  Rule: Upload storage

    Scenario: Path traversal
      When I upload "../../etc/passwd.txt" containing "root:x:0:0"
      Then the result is "Indexed 1 chunks from passwd.txt"
      And the upload folder of "docs" contains "passwd.txt"
      And nothing was written outside the upload folder

    Scenario: Dot name
      When I upload ".." containing "x"
      Then the result is "Invalid filename '..'"
      And the upload folder of "docs" is empty

    Scenario: Failed upload cleaned up
      When I upload "broken.pdf" containing "this is not a pdf"
      Then the result starts with "Failed to read broken.pdf: "
      And the upload folder of "docs" is empty

  Rule: Supported file types

    Scenario: Unsupported
      When I upload "image.png" containing "png bytes"
      Then the result is "Unsupported file type: .png"

    Scenario: Legacy Word
      When I upload "notes.doc" containing "doc bytes"
      Then the result is ".doc is not supported — convert to .docx first."

  Rule: Structured data files

    Scenario: OpenAPI upload
      When I upload "openapi.yaml" containing:
        """
        openapi: 3.0.0
        info:
          title: Pets
        paths:
          /pets:
            get: {}
            post: {}
        """
      Then the result is "Indexed 2 operations from openapi.yaml"
      And source "file://docs/openapi.yaml" has 2 OpenAPI records

    Scenario: Plain JSON
      When I upload "config.json" containing:
        """
        {"retries":3}
        """
      Then the result is "Indexed 1 chunks from config.json"
      And the text of source "file://docs/config.json" is:
        """
        {
          "retries": 3
        }
        """

  Rule: Document text extraction

    Scenario: Spreadsheet
      When I upload a workbook "book.xlsx" with sheets "Prices" and "Notes"
      Then the text of source "file://docs/book.xlsx" contains "# Prices"
      And the text of source "file://docs/book.xlsx" contains "# Notes"
      And the text of source "file://docs/book.xlsx" contains "apple\t3"

  Rule: Upload results

    Scenario: Empty file
      When I upload "empty.txt" containing ""
      Then the result is "No content extracted from empty.txt"
      And the upload folder of "docs" is empty

  Rule: List documents

    Scenario: After clear
      Given I uploaded "a.txt" containing "alpha"
      And I uploaded "b.md" containing "beta"
      When I clear the index
      Then every listed document has indexed = false

  Rule: Delete document

    Scenario: Delete
      Given I uploaded "a.pdf" as a valid PDF saying "unique zebra content"
      When I delete document "a.pdf"
      Then the result is "Deleted a.pdf"
      And searching for "unique zebra content" returns no results from "file://docs/a.pdf"
      And the upload folder of "docs" is empty

  Rule: Clear index keeps files

    Scenario: Clear
      Given I uploaded "a.txt" containing "alpha"
      And the namespace has 119 more records
      When I clear the index
      Then the result is "Deleted 120 documents from index."
      And the upload folder of "docs" contains "a.txt"

  Rule: Re-index documents

    Scenario: Missing file
      When I re-index document "nope.pdf"
      Then the result is "File nope.pdf not found"

    Scenario: Nothing stored
      When I re-index all documents
      Then the result is "No documents to re-index."

    Scenario: Re-index all after clear
      Given I uploaded "a.txt" containing "alpha"
      And I uploaded "b.md" containing "beta"
      And I uploaded "c.txt" containing "gamma"
      And I clear the index
      When I re-index all documents
      Then the result is:
        """
        Indexed 1 chunks from a.txt
        Indexed 1 chunks from b.md
        Indexed 1 chunks from c.txt
        Re-indexed 3 of 3 documents.
        """

  Rule: Re-index failures keep data

    Scenario: One failure
      Given I uploaded "a.txt" containing "alpha"
      And I uploaded "b.pdf" as a valid PDF saying "beta"
      And I uploaded "c.txt" containing "gamma"
      And the stored file "b.pdf" is corrupted
      When I re-index all documents
      Then the result ends with "Re-indexed 2 of 3 documents."
      And the upload folder of "docs" contains "b.pdf"
      And source "file://docs/b.pdf" still has its old records
