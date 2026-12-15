# Mirrors openspec/specs/page-indexing/spec.md. Scenario names match the spec's scenario names.
@spec-page-indexing
Feature: page-indexing

  Background:
    Given namespace "docs" is active

  Rule: HTML cleanup

    Scenario: Navigation removed
      Given page "https://d.com/p" serves HTML:
        """
        <nav>Site menu</nav>
        <div role="banner">Big banner</div>
        <h1>Guide</h1><p>Real content here.</p>
        """
      When I index page "https://d.com/p"
      Then the indexed text of "https://d.com/p" contains "Real content here."
      And the indexed text of "https://d.com/p" does not contain "Site menu"
      And the indexed text of "https://d.com/p" does not contain "Big banner"

  Rule: Layout chrome removal

    Scenario: Sidebar removed
      Given page "https://d.com/p" serves HTML:
        """
        <div class="sidebar-menu">Sidebar links</div>
        <h1>Guide</h1><p>Real content here.</p>
        """
      When I index page "https://d.com/p"
      Then the indexed text of "https://d.com/p" does not contain "Sidebar links"

    Scenario: Wrapper with main content kept
      Given page "https://d.com/p" serves HTML:
        """
        <div class="sidebar-layout"><main><h1>Guide</h1><p>Main content inside the wrapper.</p></main></div>
        """
      When I index page "https://d.com/p"
      Then the indexed text of "https://d.com/p" contains "Main content inside the wrapper."

  Rule: Markdown conversion

    Scenario: Structure preserved
      Given page "https://d.com/p" serves HTML:
        """
        <h2>Setup</h2>
        <p>See <a href="https://d.com/install">the installer</a>.</p>
        <pre><code>npm install scraper</code></pre>
        <table><tr><th>Key</th><th>Value</th></tr><tr><td>a</td><td>1</td></tr></table>
        """
      When I index page "https://d.com/p"
      Then the indexed text of "https://d.com/p" contains "## Setup"
      And the indexed text of "https://d.com/p" contains "[the installer](https://d.com/install)"
      And the indexed text of "https://d.com/p" contains "```"
      And the indexed text of "https://d.com/p" contains "| Key | Value |"

  Rule: Plain-text and Markdown responses

    Scenario: Markdown page
      Given page "https://d.com/readme.md" serves Markdown:
        """
        # Readme

        Some <b>literal</b> text that is not HTML-converted.
        """
      When I index page "https://d.com/readme.md"
      Then the indexed text of "https://d.com/readme.md" is:
        """
        # Readme

        Some <b>literal</b> text that is not HTML-converted.
        """

  Rule: Chunk packing

    Scenario: Small source
      When a text of 50 tokens is chunked
      Then 1 chunk is produced

    Scenario: Empty input
      When a blank text is chunked
      Then 0 chunks are produced

  Rule: Chunk overlap

    Scenario: Overlap between chunks
      When a text of 2 paragraphs about "overlap testing words" is chunked
      Then 2 chunks are produced
      And the second chunk starts with text from the end of the first, cut at a word boundary

  Rule: Oversize paragraphs

    Scenario: Long paragraph
      When a single paragraph of 500 tokens is chunked
      Then every chunk has at most 200 tokens
      And consecutive chunks overlap

  Rule: Link extraction

    Scenario: llms.txt index
      Given page "https://d.com/llms.txt" serves text:
        """
        - [Guide](https://other.com/guide)
        - [API](https://third.com/api)
        """
      And page "https://other.com/guide" serves text "Guide body [next](https://other.com/never)"
      And page "https://third.com/api" serves text "API body"
      When I crawl "https://d.com/llms.txt" with max depth 3
      Then source "https://other.com/guide" is indexed
      And source "https://third.com/api" is indexed
      And no request was sent to "https://other.com/never"

  Rule: Index a page

    Scenario: Page with viewer spec
      Given page "https://d.com/api-docs" serves HTML with 4 paragraphs about "payments api" and a Redoc viewer for "/specs/api.json"
      And "https://d.com/specs/api.json" serves an OpenAPI spec with 6 paths, each with GET and POST
      When I index page "https://d.com/api-docs"
      Then the result is:
        """
        Indexed 4 chunks from https://d.com/api-docs
          + 12 operations from https://d.com/specs/api.json
        """

  Rule: Index page failures

    Scenario: 404
      Given page "https://d.com/gone" returns HTTP 404
      When I index page "https://d.com/gone"
      Then the result is "Failed to fetch https://d.com/gone"

    Scenario: Blocked page
      Given robots.txt of "https://d.com" is:
        """
        User-agent: *
        Disallow: /private
        """
      When I index page "https://d.com/private/x"
      Then the result is "Blocked by robots.txt: https://d.com/private/x"
      And no request was sent to "https://d.com/private/x"

    Scenario: Re-index replaces
      Given page "https://d.com/p" serves text "Some page text."
      And I index page "https://d.com/p"
      When I index page "https://d.com/p"
      Then source "https://d.com/p" has exactly 1 records

  Rule: Index a site tree

    Scenario: Depth limit
      Given a site where "https://d.com/" links to "/a", and "/a" links to "/a/deep"
      When I crawl "https://d.com/" with max depth 1
      Then the indexed pages are "https://d.com/, https://d.com/a"

  Rule: Crawl progress lines

    Scenario: Failed page
      Given a site where "https://d.com/" links to "/a", and "/a" links to "/a/deep"
      And page "https://d.com/a" returns HTTP 500
      When I crawl "https://d.com/" with max depth 2
      Then the crawl reports "[failed] https://d.com/a"
      And the result is "Indexed 1 pages (0 skipped, 1 failed, 0 blocked by robots.txt) starting from https://d.com/"

  Rule: Crawl skipping and link following

    Scenario: Skip without force
      Given a site where "https://d.com/" links to "/a", and "/a" links to "/a/deep"
      And I crawl "https://d.com/" with max depth 2
      When I crawl "https://d.com/" with max depth 2
      Then the crawl reports "[skipped] https://d.com/a"
      And the result is "Indexed 0 pages (3 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/"

    Scenario: Force
      Given a site where "https://d.com/" links to "/a", and "/a" links to "/a/deep"
      And I crawl "https://d.com/" with max depth 2
      When I crawl "https://d.com/" with max depth 2 and force
      Then the result is "Indexed 3 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/"

    Scenario: Spec not followed
      Given page "https://d.com/api.json" serves an OpenAPI spec that mentions "https://d.com/linked"
      When I crawl "https://d.com/api.json" with max depth 2
      Then source "https://d.com/api.json" is indexed
      And no request was sent to "https://d.com/linked"

  Rule: Crawl cancellation

    Scenario: Cancellation
      Given a site where "https://d.com/" links to 15 pages
      When the crawl of "https://d.com/" is cancelled after 10 pages are indexed
      Then 10 pages are indexed

  Rule: Discover links

    Scenario: No namespace needed
      Given a site where "https://d.com/" links to "/a", and "/a" links to "/a/deep"
      And no namespace has been selected
      When I discover links from "https://d.com/" with max depth 1
      Then the discovered links are "https://d.com/, https://d.com/a"
      And nothing was indexed in "docs"
