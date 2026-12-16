# cli Specification

## Purpose
The `scraper` command-line entry point: chooses between the TUI and the MCP server, takes process-wide options, and checks for a suitable Java before starting.

## Requirements

### Requirement: Subcommands
`scraper` and `scraper tui` SHALL start the TUI only; `scraper mcp` SHALL start the MCP stdio server only; `scraper --version` SHALL print the version. The TUI and MCP server SHALL run as separate processes and MAY share one data directory at the same time.

```mermaid
flowchart LR
    Operator(["Operator"]) --> Command{"Run scraper with which command?"}
    Command -->|"Default or tui"| TUI["Start the TUI only"]
    Command -->|mcp| MCP["Start the MCP stdio server only"]
    Command -->|"--version"| Version["Print version"]
```

#### Scenario: Default
- **WHEN** `scraper` is run with no arguments in a terminal
- **THEN** the TUI starts

### Requirement: Options
The CLI SHALL accept:
- `tui`: `--namespace NAME`, `--data-dir PATH`, `--request-interval-ms N`, `--render MODE`, `--chrome PATH`, `--emoji`, `--no-state`.
- `mcp`: `--data-dir PATH`, `--request-interval-ms N`, `--render MODE`, `--chrome PATH`.
`--namespace` with an unknown name SHALL exit with code 2 and the core error message. Env vars `SCRAPER_DATA_DIR`, `SCRAPER_REQUEST_INTERVAL_MS`, `SCRAPER_RENDER`, `SCRAPER_CHROME` SHALL provide defaults for the matching options.

```mermaid
flowchart LR
    Operator(["Operator"]) --> Config["Pass CLI options or use environment defaults"]
    Config --> Validate["Check startup namespace and apply interval floor"]
    Validate -->|Unknown namespace| Error["Print guidance; exit 2"]
    Validate -->|Valid options| Start["Start the selected mode"]
```

#### Scenario: Unknown namespace
- **WHEN** `scraper tui --namespace nope` is run and `nope` does not exist
- **THEN** it exits with code 2 and prints `Namespace 'nope' does not exist. Call create_namespace('nope') first.`

#### Scenario: Interval floor
- **WHEN** `--request-interval-ms 10` is given
- **THEN** the interval is raised to the 100 ms minimum

### Requirement: Java check in launcher
The launcher script SHALL check for Java 25+ before starting the JVM and, on failure, print one message to stderr (never stdout) and exit with code 1. It SHALL NOT try to locate or install Java.

```mermaid
flowchart LR
    Operator(["Operator"]) --> Check{"Launcher can use Java 25 or newer?"}
    Check -->|Yes| Start["Start JVM"]
    Check -->|No| Exit["Print one stderr message; exit 1"]
```

#### Scenario: No Java
- **WHEN** `JAVA_HOME` is unset and no `java` is on `PATH`
- **THEN** it prints `scraper: Java 25 not found. Install JDK 25 and set JAVA_HOME or add java to PATH.`

#### Scenario: Bad JAVA_HOME
- **WHEN** `JAVA_HOME` points to a directory without `bin/java`
- **THEN** it prints `scraper: JAVA_HOME is set to '{dir}' but no java executable was found there. Point JAVA_HOME to a JDK 25.`

#### Scenario: Old Java
- **WHEN** the Java found is older than 25
- **THEN** it prints `scraper: Java 25 or newer required, found Java {major} at '{path}'. Point JAVA_HOME to a JDK 25.`

#### Scenario: Old Java under MCP
- **WHEN** an MCP client starts `scraper mcp` with Java 21
- **THEN** the old-Java message goes to stderr, nothing to stdout, and the exit code is 1

### Requirement: JVM defaults
The launcher SHALL run the JVM with `-Xmx1g`, `--add-modules jdk.incubator.vector` and `--enable-native-access=ALL-UNNAMED`.

```mermaid
flowchart LR
    Operator(["Operator"]) --> Launcher["Run scraper launcher"]
    Launcher --> JVM["Start JVM with 1 GiB heap, incubator vector module, and native access"]
```

#### Scenario: No native-access warnings
- **WHEN** the application loads ONNX Runtime and Lucene
- **THEN** the JVM prints no native-access or vector-module warnings
