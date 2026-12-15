# Mirrors openspec/specs/fetching/spec.md. Scenario names match the spec's scenario names.
@spec-fetching
Feature: fetching

  Rule: HTTP fetch

    Scenario: Bad scheme
      When I fetch "ftp://x.com/y"
      Then the fetch result is Failed
      And no HTTP request was made

    Scenario: Redirect to disallowed path
      Given robots.txt of "https://d.com" is:
        """
        User-agent: *
        Disallow: /private
        """
      And page "https://d.com/old" redirects to "https://d.com/private/new"
      When I fetch "https://d.com/old"
      Then the fetch result is Blocked
      And no request was sent to "https://d.com/private/new"

  Rule: robots.txt applies to every request

    Scenario: Disallowed page
      Given namespace "docs" is active
      And robots.txt of "https://x.com" is:
        """
        User-agent: *
        Disallow: /private
        """
      When I index page "https://x.com/private"
      Then no request was sent to "https://x.com/private"

  Rule: robots.txt fetching and caching

    Scenario: Not found
      Given robots.txt of "https://d.com" returns HTTP 404
      And page "https://d.com/anything" serves text "hello"
      When I fetch "https://d.com/anything"
      Then the fetch result is Ok

    Scenario: Server error
      Given robots.txt of "https://d.com" returns HTTP 503
      And page "https://d.com/a" serves text "hello"
      When I fetch "https://d.com/a", wait 5 minutes, and fetch it again
      Then both fetches were Blocked
      And robots.txt of "https://d.com" was requested 2 times

  Rule: robots.txt group selection

    Scenario: Specific group wins
      Given robots.txt rules:
        """
        User-agent: *
        Disallow: /

        User-agent: scraper-mcp
        Allow: /docs
        """
      Then path "/docs/a" is allowed

  Rule: robots.txt rule matching

    Scenario: Tie goes to Allow
      Given robots.txt rules:
        """
        User-agent: *
        Allow: /a
        Disallow: /a
        """
      Then path "/a" is allowed

    Scenario: Wildcard and anchor
      Given robots.txt rules:
        """
        User-agent: *
        Disallow: /*.pdf$
        """
      Then path "/docs/a.pdf" is blocked
      And path "/docs/a.pdf?x=1" is allowed

  Rule: Rate limiting

    Scenario: Crawl-delay
      Given robots.txt of "https://d.com" is:
        """
        User-agent: *
        Crawl-delay: 2.5
        """
      And page "https://d.com/1" serves text "one"
      And page "https://d.com/2" serves text "two"
      When "https://d.com/1" and then "https://d.com/2" are fetched with a 1000 ms interval
      Then the second request started at least 2500 ms after the first

    Scenario: Retry-After
      Given page "https://d.com/x" returns HTTP 429 with Retry-After "120"
      When "https://d.com/x" is fetched with a 1000 ms interval
      Then the fetch result is Failed
      And the fetch waited 60 seconds
      And "https://d.com/x" was requested 2 times

  Rule: Content-type classification

    Scenario: YAML spec by extension
      Given namespace "docs" is active
      And page "https://x.com/api.yml" serves YAML:
        """
        openapi: 3.0.0
        info: {title: Y}
        paths:
          /a:
            get: {summary: A}
        """
      When I index page "https://x.com/api.yml"
      Then source "https://x.com/api.yml" has 1 OpenAPI records

    Scenario: JSON that is not a spec
      Given namespace "docs" is active
      And page "https://x.com/data.json" serves JSON:
        """
        {"name": "not a spec", "items": [1, 2, 3]}
        """
      When I index page "https://x.com/data.json"
      Then source "https://x.com/data.json" has no OpenAPI records

  Rule: Markdown alternate lookup

    Scenario: Link tag wins
      Given namespace "docs" is active
      And page "https://d.com/guide" serves a full HTML page:
        """
        <html><head><link rel="alternate" type="text/markdown" href="/guide.from-link.md"></head>
        <body><p>HTML version</p></body></html>
        """
      And page "https://d.com/guide.from-link.md" serves Markdown "From the link tag"
      And page "https://d.com/llms.txt" serves text "- [Guide](https://d.com/guide.md)"
      And page "https://d.com/guide.md" serves Markdown "From llms.txt"
      When I index page "https://d.com/guide"
      Then the result is "Indexed 1 chunks from https://d.com/guide (Markdown version: https://d.com/guide.from-link.md)"

    Scenario: Cross-origin ignored
      Given namespace "docs" is active
      And page "https://d.com/guide" serves a full HTML page:
        """
        <html><head><link rel="alternate" type="text/markdown" href="https://other.com/guide.md"></head>
        <body><p>HTML version</p></body></html>
        """
      And page "https://other.com/guide.md" serves Markdown "Other origin"
      When I index page "https://d.com/guide"
      Then the result is "Indexed 1 chunks from https://d.com/guide"
      And no request was sent to "https://other.com/guide.md"

  Rule: llms.txt caching

    Scenario: Once per origin
      Given namespace "docs" is active
      And page "https://d.com/llms.txt" serves text "- [Other](https://d.com/other.md)"
      And 20 HTML pages under "https://d.com/p"
      When each of those 20 pages is indexed
      Then "https://d.com/llms.txt" was requested 1 times

  Rule: Using a Markdown alternate

    Scenario: llms.txt match
      Given namespace "docs" is active
      And page "https://x.com/llms.txt" serves text "- [Guide](https://x.com/guide.md)"
      And page "https://x.com/guide.md" serves Markdown "The guide in Markdown."
      And page "https://x.com/guide/" serves HTML "<p>The guide in HTML.</p>"
      When I index page "https://x.com/guide/"
      Then the result is "Indexed 1 chunks from https://x.com/guide/ (Markdown version: https://x.com/guide.md)"
      And the indexed text of "https://x.com/guide/" is:
        """
        The guide in Markdown.
        """

    Scenario: Blank alternate
      Given namespace "docs" is active
      And page "https://x.com/llms.txt" serves text "- [Guide](https://x.com/guide.md)"
      And page "https://x.com/guide.md" serves Markdown "   "
      And page "https://x.com/guide" serves HTML "<p>The guide in HTML.</p>"
      When I index page "https://x.com/guide"
      Then the result is "Indexed 1 chunks from https://x.com/guide"
      And the indexed text of "https://x.com/guide" contains "The guide in HTML."

  Rule: JavaScript rendering mode

    Scenario: Auto on thin page
      Given namespace "docs" is active
      And page "https://d.com/app" serves HTML "<div id='root'></div>"
      And the browser renders "https://d.com/app" with 2000 characters of text
      When I index page "https://d.com/app" with render "auto"
      Then the result ends with " (rendered)"

    Scenario: Auto on full page
      Given namespace "docs" is active
      And page "https://d.com/full" serves HTML with 2000 characters of text
      And the browser renders "https://d.com/full" with 2000 characters of text
      When I index page "https://d.com/full" with render "auto"
      Then the result does not contain "(rendered)"
      And the browser was not used

  Rule: Rendering a page

    # Stand-in: a real 15 s timeout needs Chrome (see ChromeRendererIT); here the renderer reports a failure.
    Scenario: Render timeout
      Given namespace "docs" is active
      And page "https://d.com/full" serves HTML with 2000 characters of text
      And rendering of every page fails
      When I crawl "https://d.com/full" with max depth 0 and render "always"
      Then the result is "Indexed 1 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/full"

  Rule: Render request interception

    Scenario: Stylesheet blocked
      When the rendered page "https://d.com/app" requests a Stylesheet at "https://d.com/site.css"
      Then the request is blocked

    Scenario: Disallowed XHR
      Given robots.txt of "https://d.com" is:
        """
        User-agent: *
        Disallow: /api/
        """
      When the rendered page "https://d.com/app" requests a XHR at "https://d.com/api/data"
      Then the request is blocked

  Rule: Browser process

    Scenario: Lazy start
      Given a Chrome renderer that records browser lookups
      When the renderer is closed without rendering any page
      Then no browser was looked up or started

  Rule: Rendering unavailable

    Scenario: No browser
      Given namespace "docs" is active
      And page "https://d.com/full" serves HTML with 2000 characters of text
      And the browser is unavailable because "no browser found"
      When I index page "https://d.com/full" with render "always"
      Then the result ends with "\n  (JavaScript rendering unavailable: no browser found)"
      And source "https://d.com/full" is indexed

  Rule: Locating a browser

    Scenario: Download disabled
      Given no browser is installed and SCRAPER_NO_BROWSER_DOWNLOAD is "1"
      When a browser is located
      Then locating fails without downloading anything
