# Mirrors openspec/specs/openapi-indexing/spec.md. Scenario names match the spec's scenario names.
@spec-openapi-indexing
Feature: openapi-indexing

  Background:
    Given namespace "docs" is active

  Rule: Operation documents

    Scenario: Spec indexed
      Given "https://d.com/openapi.json" serves an OpenAPI spec with 3 paths, each with GET and POST
      When I index page "https://d.com/openapi.json"
      Then the result is "Indexed 6 operations from https://d.com/openapi.json"

    Scenario: Unsupported method
      Given page "https://d.com/openapi.json" serves JSON:
        """
        {"openapi": "3.0.0", "info": {"title": "T"},
         "paths": {"/items": {"head": {"summary": "probe"}, "get": {"summary": "list"}}}}
        """
      When I index page "https://d.com/openapi.json"
      Then the result is "Indexed 1 operations from https://d.com/openapi.json"
      And the operations of "https://d.com/openapi.json" are "GET /items"

  Rule: Operation record fields

    Scenario: Title fallback
      Given page "https://d.com/pay.md" serves Markdown:
        """
        # Payments

        ```yaml
        openapi: 3.0.0
        info: {}
        paths:
          /charges:
            get:
              summary: List charges
        ```
        """
      When I index page "https://d.com/pay.md"
      Then the indexed text of "https://d.com/pay.md" contains "**API:** Payments"

  Rule: Schema text

    Scenario: Cyclic schema
      Given page "https://d.com/tree.json" serves JSON:
        """
        {"openapi": "3.0.0", "info": {"title": "Tree"},
         "paths": {"/nodes": {"get": {"responses": {"200": {"content": {"application/json":
           {"schema": {"$ref": "#/components/schemas/Node"}}}}}}}},
         "components": {"schemas": {"Node": {"type": "object", "properties": {
           "name": {"type": "string"},
           "children": {"type": "array", "items": {"$ref": "#/components/schemas/Node"}}}}}}}
        """
      When I index page "https://d.com/tree.json"
      Then the result is "Indexed 1 operations from https://d.com/tree.json"
      And the indexed text of "https://d.com/tree.json" contains "children"

  Rule: API viewer discovery

    Scenario: Redoc page
      Given page "https://d.com/docs" serves HTML:
        """
        <p>Our API reference.</p><redoc spec-url="/api.json"></redoc>
        """
      And "https://d.com/api.json" serves an OpenAPI spec with 1 paths, each with GET and POST
      When I index page "https://d.com/docs"
      Then the result ends with "\n  + 2 operations from https://d.com/api.json"
      And source "https://d.com/api.json" has 2 OpenAPI records

    Scenario: Not a spec
      Given page "https://d.com/docs" serves HTML:
        """
        <p>Our API reference.</p><redoc spec-url="/api.json"></redoc>
        """
      And page "https://d.com/api.json" serves HTML "<p>not a spec</p>"
      When I index page "https://d.com/docs"
      Then the result is "Indexed 1 chunks from https://d.com/docs"
      And source "https://d.com/api.json" is not indexed

  Rule: Swagger UI resolution

    Scenario: Petstore default ignored
      Given page "https://d.com/docs" serves HTML:
        """
        <p>API</p><a href="/swagger/index.html">Swagger</a>
        """
      And page "https://d.com/swagger/swagger-initializer.js" serves JavaScript:
        """
        url: "https://petstore.swagger.io/v2/swagger.json"
        """
      And page "https://d.com/swagger/index.js" serves JavaScript:
        """
        var c = JSON.parse('{"urls":[{"url":"/v1/spec.json"}]}');
        """
      And "https://d.com/v1/spec.json" serves an OpenAPI spec with 1 paths, each with GET and POST
      When I index page "https://d.com/docs"
      Then source "https://d.com/v1/spec.json" has 2 OpenAPI records
      And no request was sent to "https://petstore.swagger.io/v2/swagger.json"

    Scenario: Multiple specs
      Given page "https://d.com/docs" serves HTML:
        """
        <p>API</p><a href="/swagger/index.html">Swagger</a>
        """
      And page "https://d.com/swagger/index.js" serves JavaScript:
        """
        var c = JSON.parse('{"urls":[{"url":"/v1/spec.json"},{"url":"/v2/spec.json"}]}');
        """
      And "https://d.com/v1/spec.json" serves an OpenAPI spec with 1 paths, each with GET and POST
      And "https://d.com/v2/spec.json" serves an OpenAPI spec with 2 paths, each with GET and POST
      When I index page "https://d.com/docs"
      Then source "https://d.com/v1/spec.json" has 2 OpenAPI records
      And source "https://d.com/v2/spec.json" has 4 OpenAPI records

  Rule: Well-known spec paths

    Scenario: Spec at well-known path
      Given "https://x.com/openapi.json" serves an OpenAPI spec with 1 paths, each with GET and POST
      And page "https://x.com/docs" serves HTML "<p>Docs home</p>"
      When I crawl "https://x.com/docs" with max depth 1
      Then the crawl reports "[indexed] https://x.com/openapi.json"
      And the result is "Indexed 2 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://x.com/docs"

  Rule: Embedded spec detection

    Scenario: Schema-only spec
      Given page "https://d.com/models.md" serves Markdown:
        """
        # Data model

        ```yaml
        openapi: 3.0.0
        info: {title: Models}
        paths: {}
        components:
          schemas:
            Invoice:
              type: object
        ```
        """
      When I index page "https://d.com/models.md"
      Then the result is "Indexed 1 chunks from https://d.com/models.md"
      And the indexed text of "https://d.com/models.md" contains "Invoice"

    Scenario: Wrong language tag
      Given page "https://d.com/op.md" serves Markdown:
        """
        Intro text.

        ```text
        openapi: 3.0.0
        info: {title: T}
        paths:
          /a:
            get: {summary: A}
        ```
        """
      When I index page "https://d.com/op.md"
      Then the result is "Indexed 1 operations and 1 chunks from https://d.com/op.md"

    Scenario: Non-spec code block
      Given page "https://d.com/cfg.md" serves Markdown:
        """
        Config example:

        ```json
        {"openapi": "not really", "retries": 3}
        ```
        """
      When I index page "https://d.com/cfg.md"
      Then the result is "Indexed 1 chunks from https://d.com/cfg.md"
      And the indexed text of "https://d.com/cfg.md" contains "retries"

  Rule: Embedded spec records

    Scenario: Mixed page
      Given page "https://d.com/mixed.md" serves Markdown:
        """
        Some prose about the users endpoint.

        ```yaml
        openapi: 3.0.0
        info: {title: Users}
        paths:
          /users:
            get: {summary: List}
            post: {summary: Create}
        ```
        """
      When I index page "https://d.com/mixed.md"
      Then the result is "Indexed 2 operations and 1 chunks from https://d.com/mixed.md"

    Scenario: Heading-only remainder
      Given page "https://d.com/create.md" serves Markdown:
        """
        # Create user

        ```yaml
        openapi: 3.0.0
        info: {}
        paths:
          /users:
            post: {summary: Create}
        ```
        """
      When I index page "https://d.com/create.md"
      Then the result is "Indexed 1 operations from https://d.com/create.md"
      And the indexed text of "https://d.com/create.md" contains "**API:** Create user"

    Scenario: Crawl continues
      Given page "https://d.com/start.md" serves Markdown:
        """
        See [next](https://d.com/next).

        ```yaml
        openapi: 3.0.0
        info: {title: T}
        paths:
          /a:
            get: {summary: A}
        ```
        """
      And page "https://d.com/next" serves text "Next page."
      When I crawl "https://d.com/start.md" with max depth 1
      Then source "https://d.com/next" is indexed
