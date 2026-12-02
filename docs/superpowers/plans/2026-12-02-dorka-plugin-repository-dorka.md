# dorka: Monet's plugin repository — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** dorka serves `GET /plugins/monet/updatePlugins.xml` (the right Monet line for the asking IDE's build) and
`GET /plugins/monet/download/{version}` (a 302 to the zip on Monet's GitHub release), from a baked-in data file that
Monet's release PRs edit.

**Architecture:** A new routes-only Ktor module `plugins` (package `com.dorka.plugins`), registered in
`application.conf` between `aiKey` and `web`. The data file `src/main/resources/plugins/monet.json` is parsed and
validated once at startup; the XML is built per request from that in-memory data (cheap: at most 3 lines). The access
log skips `/plugins` the way it skips `/api`.

**Tech Stack:** Kotlin, Ktor 3.6.1, kotlinx.serialization (already a dependency), JUnit via `kotlin.test`, Ktor
`testApplication`.

**Spec:** `edgafner/Monet` → `docs/superpowers/specs/2026-11-30-dorka-plugin-repository-design.md` (approved
2026-12-02). Read the sections "dorka: the data", "dorka: the routes", "The first version".

**Where to work:** the checkout `~/IdeaProjects/edgafner/services/dorka` may be in use by another session. Create a
worktree: `git -C ~/IdeaProjects/edgafner/services/dorka worktree add .worktrees/monet-plugin-repository -b
feature/monet-plugin-repository origin/main`, and work there. Every Gradle command takes `--no-scan`. Local test runs
need `DORKA_LOCAL_DOCS_ZIP` (see dorka's CLAUDE.md; the `combine-dependabot` skill notes building it from
`src/main/resources/docs`).

## Global Constraints

- Paths, exactly: `/plugins/monet/updatePlugins.xml` and `/plugins/monet/download/{version}`.
- Download URL inside the XML: `https://dorkag.com/plugins/monet/download/<version>` (absolute).
- Data file: `src/main/resources/plugins/monet.json`, fields `pluginId`, `name`, `description`, `lines[]`; each line
  `branch`, `version`, `sinceBuild`, `untilBuild`, `zipUrl`. Monet's release script (other plan) writes this file with
  `JSON.stringify(data, null, 2) + "\n"` and lines sorted by numeric `branch` ascending: keep that shape.
- Refused data: more than 3 lines; a duplicate `branch`; a duplicate `version`; overlapping build ranges; a `zipUrl`
  that does not start with `https://github.com/edgafner/Monet/releases/download/`.
- `build` query: strip a product prefix (`IU-`, `RR-`, any `[A-Z]+-`), then match `sinceBuild <= build <= untilBuild`
  (`*` in `untilBuild` matches any component). No `build` or an unparsable one → every line. No match → no
  `<plugin>` elements.
- Response: `Content-Type: application/xml; charset=UTF-8`, `Cache-Control: max-age=300`.
- Download: 302 (not permanent) to `zipUrl`; 404 for an unknown version. Counted as App Insights event
  `MonetDownload` with properties `version` and `branch` only — never an IP, header or user agent.
- Rule from dorka's CLAUDE.md: application-level plugins are installed only in `common()`; `plugins()` only adds
  routes.
- Neither route appears in the access log.
- The first shipped `monet.json` has `"lines": []`. Tests of the shipped file must not depend on it staying empty:
  Monet's release PRs change only that file *(fix wave, 2026-12-02)*.

## Review Focus

1. **A build with a snapshot or odd form** (`IU-263.SNAPSHOT`, `263.7307`, `IU-263`): must not throw; a parsable
   prefix of numbers is matched, anything else gets every line. Test in Task 2 (`oddBuildForms`).
2. **XML-special characters in `name`/`description`** (`&`, `<`, quotes): the XML must still parse. Test in Task 2
   (`descriptionIsEscaped`).
3. **Encoded or case-variant paths reaching the access log** (`/%70lugins/...`): `isCallLogged` decodes the first
   segment like it does for `api`. Test in Task 2 (`pluginsPathsAreNotLogged`).
4. **A version path segment with dots or traversal** (`/plugins/monet/download/..%2F..`): 404, never a redirect to
   anything but a listed `zipUrl`. Test in Task 2 (`unknownOrStrangeVersionIs404`).
5. **The shipped data file itself** being invalid would stop dorka from starting (the docs site with it): the real
   resource is parsed in a test, and `BootTest` boots with it. Tests in Tasks 1 and 2.

---

### Task 1: The data model, its rules, and the shipped data file

**Files:**
- Create: `src/main/kotlin/com/dorka/plugins/PluginRepositoryData.kt`
- Create: `src/main/resources/plugins/monet.json`
- Test: `src/test/kotlin/com/dorka/plugins/PluginRepositoryDataTest.kt`

**Interfaces:**
- Produces:
  - `@Serializable data class PluginLine(val branch: String, val version: String, val sinceBuild: String, val untilBuild: String, val zipUrl: String)`
  - `@Serializable data class PluginRepositoryData(val pluginId: String, val name: String, val description: String, val lines: List<PluginLine>)`
  - `fun parsePluginRepository(json: String): PluginRepositoryData` — throws `IllegalArgumentException` naming the
    broken rule (message starts with the rule: `"more than 3 lines"`, `"duplicate branch 263"`, `"duplicate version
    2026.3.2"`, `"overlapping builds: 263 and 263"`, `"zipUrl not on Monet's GitHub releases: <url>"`).
  - `class BuildNumber private constructor(val parts: List<Int>) : Comparable<BuildNumber>` with
    `companion object { fun parse(text: String): BuildNumber? }` — dotted non-negative integers; a trailing `*`
    component means "any" (compares greater than every number); a `SNAPSHOT` component is treated as `*`. Returns null
    for anything else (empty, letters, a leading product prefix).
  - `fun PluginLine.accepts(build: BuildNumber): Boolean` — `since <= build && build <= until`, comparing component by
    component; a shorter `since` is padded with 0, a shorter `until` without `*` is padded with 0 too.
  - `const val MONET_RESOURCE = "plugins/monet.json"`.

- [ ] **Step 1: Write the failing tests** in `PluginRepositoryDataTest`:

```kotlin
private fun line(branch: String, version: String, since: String = branch, until: String = "$branch.*") =
  PluginLine(branch, version, since, until, "https://github.com/edgafner/Monet/releases/download/$version/Monet-$version.zip")
private fun json(vararg lines: PluginLine) =
  Json.encodeToString(PluginRepositoryData("com.gafner.monet", "Monet", "d", lines.toList()))

@Test fun parsesThreeLines() = assertEquals(3, parsePluginRepository(json(line("262", "2026.2.9"), line("263", "2026.3.2"), line("271", "2027.1.0"))).lines.size)
@Test fun refusesFourLines() { assertFailsWith<IllegalArgumentException> { parsePluginRepository(json(line("261","a.1"), line("262","a.2"), line("263","a.3"), line("271","a.4"))) } }
@Test fun refusesDuplicateBranch() { /* two "263" lines, different versions */ }
@Test fun refusesDuplicateVersion() { /* "263" and "271" both "2026.3.2" */ }
@Test fun refusesOverlappingRanges() { /* line("263","a", until="271.*") and line("271","b") */ }
@Test fun refusesZipOutsideMonetReleases() { /* zipUrl "https://example.com/Monet.zip" and "http://github.com/edgafner/Monet/releases/download/x/y.zip" */ }
@Test fun emptyLinesAreValid() = assertTrue(parsePluginRepository(json()).lines.isEmpty())
@Test fun shippedFileIsValid() {
  val text = checkNotNull(javaClass.classLoader.getResource(MONET_RESOURCE)).readText()
  val data = parsePluginRepository(text)
  assertEquals("com.gafner.monet", data.pluginId); assertEquals("Monet", data.name)
  // each zipUrl == "https://github.com/edgafner/Monet/releases/download/<version>/Monet-<version>.zip" for its own version
}
@Test fun buildNumberParsing() {
  assertEquals(listOf(263, 7307, 200), BuildNumber.parse("263.7307.200")!!.parts)
  assertNotNull(BuildNumber.parse("263.*")); assertNotNull(BuildNumber.parse("263.SNAPSHOT")); assertNotNull(BuildNumber.parse("263"))
  assertNull(BuildNumber.parse("IU-263.1")); assertNull(BuildNumber.parse("")); assertNull(BuildNumber.parse("abc"))
}
@Test fun acceptsWithinRange() {
  val l = line("263", "2026.3.2")
  assertTrue(l.accepts(BuildNumber.parse("263.7307.200")!!)); assertTrue(l.accepts(BuildNumber.parse("263")!!))
  assertFalse(l.accepts(BuildNumber.parse("262.9999")!!)); assertFalse(l.accepts(BuildNumber.parse("271.1")!!))
  assertTrue(l.accepts(BuildNumber.parse("263.SNAPSHOT")!!))
}
```

Fill the commented bodies with `assertFailsWith<IllegalArgumentException>` around `parsePluginRepository(json(...))`
using the inputs named.

- [ ] **Step 2: Run and see them fail**

Run: `./gradlew test --tests "com.dorka.plugins.PluginRepositoryDataTest" --no-scan`
Expected: compilation failure (`PluginLine` unresolved).

- [ ] **Step 3: Implement `PluginRepositoryData.kt`** with the interfaces above. Parse with `Json { ignoreUnknownKeys =
  false }`. Overlap check: two lines overlap when `sinceA <= untilB && sinceB <= untilA` on `BuildNumber`.

- [ ] **Step 4: Create `src/main/resources/plugins/monet.json`** exactly:

```json
{
  "pluginId": "com.gafner.monet",
  "name": "Monet",
  "description": "Monet lets Claude Code build small customizations of the IDE you are working in and load them live, with no restart: a tool window, an action, a status bar widget, a settings page, or Compose UI.",
  "lines": []
}
```

(The text is the first sentence of the `<!-- Plugin description -->` section of Monet's README, without markup.)

- [ ] **Step 5: Run the tests**

Run: `./gradlew test --tests "com.dorka.plugins.PluginRepositoryDataTest" --no-scan`
Expected: PASS, 10 tests.

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/com/dorka/plugins src/main/resources/plugins src/test/kotlin/com/dorka/plugins
git commit -m "feat: Monet plugin repository data file and its rules"
```

### Task 2: The `plugins` module: routes, access log, wiring, docs

**Files:**
- Create: `src/main/kotlin/com/dorka/plugins/PluginRepositoryRoutes.kt`
- Modify: `src/main/kotlin/com/dorka/ApiErrors.kt` (`isCallLogged`, its KDoc)
- Modify: `src/main/resources/application.conf` (module list; `dorkaVersion`)
- Modify: `gradle.properties` (`dorkaVersion`), `CHANGELOG.md`, `CLAUDE.md`
- Test: `src/test/kotlin/com/dorka/plugins/PluginRepositoryRoutesTest.kt`, `src/test/kotlin/com/dorka/BootTest.kt`

**Interfaces:**
- Consumes: Task 1's `PluginRepositoryData`, `PluginLine`, `BuildNumber`, `accepts`, `parsePluginRepository`,
  `MONET_RESOURCE`.
- Produces:
  - `fun Application.plugins(dataOverride: PluginRepositoryData? = null, countDownload: ((version: String, branch: String) -> Unit)? = null)`
    — without overrides it parses `MONET_RESOURCE` from the class path (a parse failure throws: dorka must not start
    with a broken file), and counts downloads through
    `AppInsightsClient.fromConnectionString(System.getenv("APPLICATIONINSIGHTS_CONNECTION_STRING"))` as
    `trackEvent("MonetDownload", mapOf("version" to v, "branch" to b))`; with no App Insights it logs nothing per
    download.
  - `fun selectLines(data: PluginRepositoryData, build: String?): List<PluginLine>`
  - `fun updatePluginsXml(data: PluginRepositoryData, lines: List<PluginLine>): String`
  - `const val DOWNLOAD_BASE = "https://dorkag.com/plugins/monet/download/"`

- [ ] **Step 1: Write the failing tests** in `PluginRepositoryRoutesTest` (use `testApplication { application {
  common(); plugins(data, recorder) } }`; parse bodies with `DocumentBuilderFactory` and read `plugin` elements'
  `version` attributes):

```kotlin
private val data = PluginRepositoryData("com.gafner.monet", "Monet", "desc", listOf(
  line("262", "2026.2.9"), line("263", "2026.3.2"), line("271", "2027.1.0")))   // same line() helper as Task 1

@Test fun ideaGetsItsOwnLine()      // ?build=IU-263.7307.200 → versions == ["2026.3.2"]
@Test fun rustRoverGetsItsOwnLine() // ?build=RR-263.7307.349 → ["2026.3.2"]
@Test fun eapGetsTheEapLine()       // ?build=IU-271.2345.12 → ["2027.1.0"]
@Test fun noBuildGetsEveryLine()    // no query → ["2026.2.9","2026.3.2","2027.1.0"]
@Test fun badBuildGetsEveryLine()   // ?build=garbage → all three
@Test fun noMatchGetsNoPlugin()     // ?build=IU-251.1 → 200, zero <plugin> elements, root element "plugins"
@Test fun oddBuildForms()           // IU-263.SNAPSHOT → ["2026.3.2"]; 263.7307 → ["2026.3.2"]; IU-263 → ["2026.3.2"]
@Test fun pluginElementShape() {
  // ?build=IU-263.7307.200: plugin@id == "com.gafner.monet", plugin@version == "2026.3.2",
  // plugin@url == "https://dorkag.com/plugins/monet/download/2026.3.2",
  // idea-version@since-build == "263", idea-version@until-build == "263.*", name == "Monet", description == "desc"
}
@Test fun descriptionIsEscaped()    // description "a & <b> \"c\"" round-trips through the XML parser unchanged
@Test fun headers()                 // Content-Type == "application/xml; charset=UTF-8", Cache-Control == "max-age=300"
@Test fun downloadRedirects()       // client with followRedirects=false: /plugins/monet/download/2026.3.2 → 302,
                                    // Location == the 263 line's zipUrl; recorder got ("2026.3.2", "263")
@Test fun unknownOrStrangeVersionIs404() // 9.9.9, "..%2F..", "2026.3.2.zip" → 404 each; recorder got nothing
@Test fun pluginsPathsAreNotLogged() {
  assertFalse(isCallLogged("/plugins/monet/updatePlugins.xml")); assertFalse(isCallLogged("/%70lugins/monet/download/1"))
  assertTrue(isCallLogged("/dorkag.html")); assertTrue(isCallLogged("/pluginsx/a"))
}
```

In `BootTest.bootsAllModulesFromApplicationConf` add: `client.get("/plugins/monet/updatePlugins.xml")` → 200 and a
body whose root is `plugins` with as many `plugin` children as the shipped file has lines (it starts empty; Monet's
release PRs fill it).

- [ ] **Step 2: Run and see them fail**

Run: `./gradlew test --tests "com.dorka.plugins.*" --tests "com.dorka.BootTest" --no-scan`
Expected: compilation failure (`plugins` unresolved).

- [ ] **Step 3: Implement `PluginRepositoryRoutes.kt`**: the routes inside `routing { }` only. `selectLines` strips
  `^[A-Z]+-` from `build`, parses the rest with `BuildNumber.parse` (null → all lines). If the full form does not
  parse, try its leading dotted-number prefix before the first non-numeric component (so `263.SNAPSHOT` and
  `263.7307` both work as `BuildNumber.parse` allows). `updatePluginsXml` writes
  `<?xml version="1.0" encoding="UTF-8"?>` then `<plugins>` … `</plugins>`, escaping attribute and text values
  (`&`, `<`, `>`, `"`, `'`). The download route looks the version up among `data.lines` by exact string equality.

- [ ] **Step 4: Extend `isCallLogged`** so a first segment (URL-decoded) of `api` **or** `plugins` is not logged;
  update its KDoc and the comment at the `CallLogging` install in `Application.kt` ("Exclude /api and /plugins …").

- [ ] **Step 5: Register the module** in `application.conf`, after `com.dorka.ai.AiKeyKt.aiKey` and before
  `com.dorka.ApplicationKt.web`: `com.dorka.plugins.PluginRepositoryRoutesKt.plugins`.

- [ ] **Step 6: Run the tests**

Run: `./gradlew test --tests "com.dorka.plugins.*" --tests "com.dorka.BootTest" --tests "com.dorka.ApplicationTest" --no-scan`
Expected: PASS.

- [ ] **Step 7: Version, changelog, CLAUDE.md**
  - `dorkaVersion` → the day of the commit (`YYYY.MM.DD`) in `gradle.properties` and `application.conf`, skipping a
    date `gh release list -R edgafner/dorka` already shows.
  - `CHANGELOG.md` under `## [[Unreleased]]` → `### Added`:
    `- Monet's IntelliJ plugin repository: /plugins/monet/updatePlugins.xml and /plugins/monet/download/{version}`
  - `CLAUDE.md`: module order becomes `common, telemetry, aiKey, plugins, web`; add a `plugins()` bullet (routes, data
    file, the 3-line rule, that Monet's release opens the PR that edits `monet.json`, link to the spec in
    `edgafner/Monet`); in "Key Endpoints" add both routes; the logging note says `/api` and `/plugins` are skipped.

- [ ] **Step 8: Full gate**

Run: `./gradlew test --no-scan --rerun-tasks --no-build-cache` (with `DORKA_LOCAL_DOCS_ZIP` set)
Expected: BUILD SUCCESSFUL, 0 failures.

- [ ] **Step 9: Commit**

```bash
git add -A src CHANGELOG.md CLAUDE.md gradle.properties
git commit -m "feat: serve Monet's plugin repository at /plugins/monet"
```

### Task 3 (repo `edgafner.github.io`, public): the dorkag.com page "Install Monet"

Text only now; the screenshot comes from the acceptance run (Monet plan, "Acceptance").

**Files:** in a worktree of `~/IdeaProjects/edgafner/edgafner.github.io` from `origin/main`, branch
`docs/monet-install`:
- Create: `Dorkag/topics/monet/Monet-Install.topic`
- Modify: `Dorkag/dorkag.tree` (one `toc-element` for the topic, placed the way the other plugin sections are)

- [ ] **Step 1:** Read an existing install topic (e.g. under `Dorkag/topics/azd/`) and copy its structure.
- [ ] **Step 2:** Write the topic: title "Install Monet"; three numbered steps, word for word as in Monet's README
  (Monet plan, Task 4): add `https://dorkag.com/plugins/monet/updatePlugins.xml` under Settings → Plugins → ⚙ → Manage
  Plugin Repositories; search "Monet" on the Marketplace tab and install; accept the IDE's third-party notice. One line:
  updates come through the IDE's normal plugin updates.
- [ ] **Step 3:** Build the docs the way that repo's CLAUDE.md says, and check the page renders.
  Expected: the build succeeds and the page appears in the tree.
- [ ] **Step 4:** Commit. Do **not** push or open a PR without Jonathan's go-ahead: this repo is public.

## After the tasks

Push `feature/monet-plugin-repository` and open the dorka PR only when Jonathan says so. Merging and publishing
dorka's release draft makes the (empty) repository live; Monet's first release (2026.3.2) fills it.
