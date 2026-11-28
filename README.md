# Monet

Monet lets Claude Code build small customizations of a running IntelliJ IDEA or RustRover 2026.3 (a tool window, an action,
a status bar widget, a settings page, Compose UI) and load them live, with no restart. Claude writes the Kotlin source and a
`plugin.xml` under `~/.monet/customizations/<id>/`; the IDE plugin checks the descriptor, compiles it with its own bundled
Kotlin compiler, packs it as a small plugin and swaps it in, putting the last good build back when a new one fails to load.

The repository has two halves:

- **The IDE plugin** (`backend/`, `shared/`, `frontend/`, root `src/`): the engine, the signed link on `127.0.0.1`, the
  applied store and the startup check. It runs as one process (`splitMode = false`); `frontend/` is part 2's UI.
- **The Claude Code plugin** (`claude-plugin/`, with its tests in `connector/`): the `mcp__monet__*` tools and `/monet`.
  See [claude-plugin/README.md](claude-plugin/README.md).

The design is in `docs/superpowers/specs/2026-11-27-live-ide-customizations-design.md`, the plan of this part in
`docs/superpowers/plans/2026-11-27-live-ide-customizations-part1.md`.

## Build and run

Always pass `--no-scan` to Gradle.

| What | Command |
|---|---|
| Build the plugin zip | `./gradlew buildPlugin --no-scan` |
| A sandbox IDE with the plugin (never your own IDE) | `./gradlew runIde --no-scan` (or the "Run IDE with Plugin" run configuration) |
| Backend unit tests | `./gradlew :backend:test --no-scan` |
| Platform light tests | `./gradlew :test --no-scan` |
| Connector tests | `./gradlew connectorTest --no-scan` |
| The Claude plugin's own test | `claude plugin test claude-plugin` |

## The test gate

`./gradlew verifyTestCounts -Ptier=a|b` runs a tier's tests and fails when a result folder is missing, any test fails or is
skipped (except the allow-listed ones), or a folder ran fewer tests than `docs/testing/test-counts.properties` demands. Raise
those minimums when tests are added; never lower them.

- **Tier a** (no IDE window): `./gradlew verifyTestCounts -Ptier=a --no-scan --rerun-tasks --no-build-cache`
- **Tier b** (launches real IDEs through IDE Starter, downloads them on first use):
  `./gradlew verifyTestCounts -Ptier=b --no-scan`
- **Tier c** (by hand, with a real Claude Code session): [docs/testing/by-hand-checklist.md](docs/testing/by-hand-checklist.md)

## When a customization breaks the IDE

See "When things go wrong" in [claude-plugin/README.md](claude-plugin/README.md): take the IDE's own "disable plugin" offer,
or, as a last resort, quit the IDE and delete the `monet-*.jar` files from its plugins folder.
