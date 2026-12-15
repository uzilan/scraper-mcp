# Mirrors openspec/specs/tui/spec.md. Scenario names match the spec's scenario names.
# Drives the real TUI on a Lanterna virtual terminal.
@spec-tui
Feature: tui

  Rule: Capability parity

    Scenario: Same message
      Given the TUI is running
      When I create namespace "x" in the TUI
      Then the screen shows "Invalid name 'x'. Use 3-63 chars, alphanumeric + hyphens/underscores only."
      And no namespaces exist

  Rule: Terminal requirements

    Scenario: Too small
      Given the TUI is running
      When the terminal is resized to 70×20
      Then the screen shows "Terminal too small (need 80×24)"
      When the terminal is resized to 120×40
      Then the screen shows "Namespaces"

    Scenario: Crash restores terminal
      Given the TUI is running
      When a GUI handler throws "boom in handler"
      And the TUI is closed
      Then the terminal was restored

  Rule: Layout

    Scenario: No namespace
      Given the TUI is running
      Then the screen shows "ns: no namespace"
      And the screen shows "Select a namespace"

  Rule: Global keys

    Scenario: Quit while busy
      Given namespace "docs" is active
      And a slow site at "https://d.com/" with 30 pages
      And the TUI is running
      When I run tool 3 with "https://d.com/"
      And I press ctrl+q while it runs
      Then the screen shows "An operation is running. Quit anyway?"

  Rule: Pane keys

    Scenario: Typing q
      Given namespace "docs" is active
      And the TUI is running
      When I type "qd" into the search input
      Then the search input contains "qd"
      And the TUI is still running with no dialog open

  Rule: Single running operation

    Scenario: Cancel crawl
      Given namespace "docs" is active
      And a slow site at "https://d.com/" with 30 pages
      And the TUI is running
      When I run tool 3 with "https://d.com/"
      And I press escape once "[indexed] https://d.com/" is shown
      Then the screen shows "⊘ cancelled"
      And 1 or more pages are indexed

  Rule: Tool inputs

    Scenario: JS selector passed through
      Given namespace "docs" is active
      And page "https://d.com/full" serves HTML with 2000 characters of text
      And the browser renders "https://d.com/full" with 2000 characters of text
      And the TUI is running
      When the JS selector is set to "always"
      And I run tool 2 with "https://d.com/full"
      Then the screen shows "(rendered)"
      And the browser rendered "https://d.com/full"

    Scenario: Not a URL
      Given namespace "docs" is active
      And the TUI is running
      When I run tool 2 with "docs.example.com"
      Then the screen shows "Enter a URL starting with http:// or https://"
      And the history is empty

  Rule: History entries

    Scenario: Discover done
      Given a site where "https://d.com/" links to 41 pages
      And the TUI is running
      When I run tool 4 with "https://d.com/"
      Then the screen shows "42 links"

  Rule: History entry bodies

    Scenario: Search entry
      Given namespace "docs" is active
      And 3 pages about "refund policy" are indexed
      And the TUI is running
      When I run tool 1 with "refund policy"
      Then the screen shows "3 results"
      And the screen shows a score bar

  Rule: Documents pane

    Scenario: Pasted path
      Given namespace "docs" is active
      And a local file "My Notes.md" containing "# Notes"
      And the TUI is running
      When I paste the path of "My Notes.md" with escaped spaces into the upload dialog and upload
      Then the screen shows "✓ Indexed 1 chunks from My Notes.md"
      When I close the dialog
      Then the screen shows "Documents (1)"

    Scenario: Re-index after clear
      Given namespace "docs" is active
      And I uploaded "a.md" containing "alpha"
      And I uploaded "b.txt" containing "beta"
      And the TUI is running
      When I clear the index from the Pages pane
      And I press R in the Documents pane and confirm
      Then the screen shows "2/2 re-indexed"
      And the screen does not show "not indexed"

  Rule: Indexed Pages pane

    Scenario: Filter
      Given namespace "docs" is active
      And page "https://d.com/guides/refunds" serves HTML "<p>refunds</p>"
      And page "https://d.com/guides/intro" serves HTML "<p>intro</p>"
      And I index page "https://d.com/guides/refunds"
      And I index page "https://d.com/guides/intro"
      And the TUI is running
      When I filter the Pages pane by "refund"
      Then the Pages pane shows "d.com, guides/, refunds"

  Rule: Viewer

    Scenario: OpenAPI source
      Given namespace "docs" is active
      And page "https://d.com/openapi.json" serves JSON:
        """
        {"openapi":"3.0.0","info":{"title":"T"},"paths":{"/b":{"get":{}},"/a":{"post":{},"get":{}}}}
        """
      And I index page "https://d.com/openapi.json"
      And the TUI is running
      When I open "https://d.com/openapi.json" in the viewer
      Then the viewer lists operations in the order "GET /a, POST /a, GET /b"

  Rule: Responsiveness

    Scenario: Typing during crawl
      Given namespace "docs" is active
      And a slow site at "https://d.com/" with 30 pages
      And the TUI is running
      When I run tool 3 with "https://d.com/"
      And I move focus to the Namespaces pane while it runs
      Then the Namespaces pane has focus
      And the operation is still running

  Rule: Persisted state

    Scenario: Corrupt state
      Given tui_state.json contains "{not json"
      When the TUI state is loaded
      Then the state has default values
      And tui_state.json was renamed to tui_state.json.bak

  Rule: Display options

    Scenario: NO_COLOR
      When the palette is chosen with NO_COLOR set
      Then the monochrome palette is used
      And it has no colors and marks emphasis with reverse video
