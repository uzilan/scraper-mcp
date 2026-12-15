# Mirrors openspec/specs/mcp-server/spec.md. Scenario names match the spec's scenario names.
# Model-wait scenarios use a 3 s wait instead of the server's 20 s, so the suite stays fast.
@spec-mcp-server
Feature: mcp-server

  Rule: Server identity and transport

    Scenario: Clean stdout
      When the real "scraper mcp" process runs with a model that fails to load and a search is called
      Then the warning "warm-up failed" is in the log file
      And every line the process wrote to stdout is a JSON-RPC message

  Rule: Tool set

    Scenario: Listing
      Given an MCP client connected to the server
      When the client lists tools
      Then it sees exactly the tools "create_namespace, use_namespace, delete_namespace, list_namespaces, current_namespace, index_page, index_tree, discover_links, list_indexed_pages, clear_index, upload_document, list_documents, delete_document, search_docs, reindex_documents"
      And every tool has a description

  Rule: Namespace tools

    Scenario: Missing name
      Given an MCP client connected to the server
      When the client calls "use_namespace" without arguments
      Then the call is an error

  Rule: Indexing tools

    Scenario: Defaults
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And a site where "https://d.com/" links to "/a", and "/a" links to "/a/deep"
      And page "https://d.com/a/deep" links on to "https://d.com/a/deeper"
      And I index page "https://d.com/a"
      When the client calls "index_tree" with url "https://d.com/"
      Then the tool result is "Indexed 2 pages (1 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/"
      And no request was sent to "https://d.com/a/deeper"

  Rule: Render parameter

    Scenario: Schema
      Given an MCP client connected to the server
      When the client lists tools
      Then the "render" parameter of "index_page" has enum "never, auto, always"

  Rule: Document and search tools

    Scenario: Invalid base64
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      When the client uploads "x.md" with content_b64 "%%%not-base64"
      Then the tool result is "Invalid base64 content"
      And the upload folder of "docs" is empty

  Rule: Result encoding

    Scenario: Guidance not an error
      Given an MCP client connected to the server
      When the client calls "use_namespace" with name "missing"
      Then the tool result is "Namespace 'missing' does not exist. Call create_namespace('missing') first."
      And the call is not an error

  Rule: Background model warm-up

    Scenario: First run
      Given an MCP client connected to the server
      And the search model is downloading
      When the client calls "list_namespaces"
      Then it answers within 1 second

  Rule: Embedding tools wait for the model

    Scenario: Slow download
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And the search model is downloading
      When the client searches for "refunds"
      Then the tool result is "Search model is still downloading (50% of 90 MB). Try again in a moment."

    Scenario: Slow load
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And the search model is loading
      When the client searches for "refunds"
      Then the tool result is "Search model is still loading. Try again in a moment."

    Scenario: Ready within the wait
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And the search model is downloading
      When the client searches for "refunds" and the model becomes ready 300 ms later
      Then the search ran and reports the namespace is empty

  Rule: Warm-up failure

    Scenario: Retry
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And the search model download failed with "network down"
      When the client searches for "refunds"
      Then the tool result is "Failed to download embedding model: network down"
      When the client searches for "refunds" again
      Then a new warm-up attempt was started

  Rule: Progress notifications

    Scenario: No token
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And page "https://d.com/" serves HTML "<p>home</p>"
      When the client calls "index_tree" with url "https://d.com/" without a progress token
      Then no progress notifications were received

    Scenario: Wait then crawl
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And page "https://d.com/" serves HTML "<p>home</p>"
      And the search model is downloading
      When the client calls "index_tree" with url "https://d.com/" and a progress token, and the model becomes ready after 2.5 s
      Then progress messages include "Downloading search model… 50%"
      And the last progress message is "{n} · [indexed] https://d.com/"
      And progress values strictly increase

  Rule: Progress per tool

    Scenario: Crawl progress
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And page "https://d.com/" serves HTML "<p>home</p><a href='/a'>a</a>"
      And page "https://d.com/a" serves HTML "<p>alpha</p>"
      When the client calls "index_tree" with url "https://d.com/" and a progress token
      Then the progress messages are "1 · [indexed] https://d.com/, 2 · [indexed] https://d.com/a"

    Scenario: Re-index progress
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And the client uploaded 4 documents
      When the client calls "reindex_documents" with a progress token
      Then 4 progress notifications were received, each with total 4

  Rule: Logging notifications for crawls

    Scenario: One per line
      Given an MCP client connected to the server
      And the client called "create_namespace" with name "docs"
      And a site where "https://d.com/" links to 4 pages
      When the client calls "index_tree" with url "https://d.com/"
      Then 5 logging notifications were received from logger "index_tree"

  Rule: Shutdown

    Scenario: Client disconnects mid-download
      Given an MCP server whose model download is in progress
      When the client disconnects
      Then the server shuts down
      And no partial model file is left in the model directory
