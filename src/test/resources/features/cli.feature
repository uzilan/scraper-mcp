# Mirrors openspec/specs/cli/spec.md. Scenario names match the spec's scenario names.
@spec-cli
Feature: cli

  Rule: Subcommands

    # Tests have no terminal, so the TUI's "requires an interactive terminal" exit shows the TUI path was taken.
    Scenario: Default
      When "scraper" is run with no arguments and no terminal
      Then it prints "scraper tui requires an interactive terminal" to stderr
      And it exits with code 1

  Rule: Options

    Scenario: Unknown namespace
      When the TUI is started with --namespace "nope"
      Then the TUI exits with code 2
      And it prints "Namespace 'nope' does not exist. Call create_namespace('nope') first." to stderr

    Scenario: Interval floor
      When the request interval is set to 10 ms
      Then the effective request interval is 100 ms

  Rule: Java check in launcher

    Scenario: No Java
      Given JAVA_HOME is unset and no java is on PATH
      When the launcher is run with "--version"
      Then it prints "scraper: Java 25 not found. Install JDK 25 and set JAVA_HOME or add java to PATH." to stderr
      And it exits with code 1

    Scenario: Bad JAVA_HOME
      Given JAVA_HOME points to a directory without bin/java
      When the launcher is run with "--version"
      Then it prints "scraper: JAVA_HOME is set to '{JAVA_HOME}' but no java executable was found there. Point JAVA_HOME to a JDK 25." to stderr
      And it exits with code 1

    Scenario: Old Java
      Given JAVA_HOME points to a Java 21
      When the launcher is run with "--version"
      Then it prints "scraper: Java 25 or newer required, found Java 21 at '{JAVA_HOME}/bin/java'. Point JAVA_HOME to a JDK 25." to stderr
      And it exits with code 1

    Scenario: Old Java under MCP
      Given JAVA_HOME points to a Java 21
      When the launcher is run with "mcp"
      Then it prints "scraper: Java 25 or newer required, found Java 21 at '{JAVA_HOME}/bin/java'. Point JAVA_HOME to a JDK 25." to stderr
      And it prints nothing to stdout
      And it exits with code 1

  Rule: JVM defaults

    Scenario: No native-access warnings
      When a JVM with the launcher's flags loads ONNX Runtime and runs a Lucene vector search
      Then it prints no native-access warning
      And it prints no Lucene vector-module warning
