# Monet from dorka (Monet side) — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Monet gives itself the update source that matches the dorka repository the user configured, and its release
workflow stops publishing to Marketplace and instead opens a PR on `edgafner/dorka` that sets this release's IDE line
(plus dorka's version and changelog line).

**Architecture:** A pure chooser (`ownUpdateRepository`) picks the source URL from the IDE's configured repositories
(public `RepositoryHelper.getCustomPluginRepositoryHosts()`); the gateway uses it for our own plugin only. The dorka
edit is a small TypeScript library plus CLI under `.github/scripts/dorka-pr/`, run by Node 24 directly (type
stripping, as the connector specs are), tested by `node --test` specs inside the existing `connectorTest` task.
`release.yml` builds, uploads the zip, opens the changelog PR on the tag's own branch, and runs the CLI.

**Tech Stack:** Kotlin (IntelliJ Platform 263), TypeScript on Node 24 (`node --test`), GitHub Actions, `gh`.

**Spec:** `docs/superpowers/specs/2026-11-30-dorka-plugin-repository-design.md` (approved 2026-12-02). Companion
plan for dorka itself: `docs/superpowers/plans/2026-12-02-dorka-plugin-repository-dorka.md` (it defines the
`monet.json` format this plan writes).

**Before Task 1:** work on branch `feature/dorka-plugin-repository` (holds the spec, `5949318`). Merge `origin/main`
into it first. PR #20 (internal-API baseline, `checkInternalApiBaseline`, baseline 127) should be merged by then; if it
is not, note it in the ledger and skip the baseline step in Task 1 (re-run it after #20 lands).

## Global Constraints

- Canonical repository URL: `https://dorkag.com/plugins/monet/updatePlugins.xml`. Path suffix matched:
  `/plugins/monet/updatePlugins.xml`.
- Our own plugin's source = the first configured repository URL whose path (no query string, trailing `/` trimmed)
  ends with that suffix, **exactly as configured**; none → the canonical URL. Customizations keep
  `updates.monet.invalid`.
- Internal API usages must not rise above the baseline (127): `RepositoryHelper.getCustomPluginRepositoryHosts()` is
  public.
- dorka files the script edits: `src/main/resources/plugins/monet.json`, `gradle.properties` (`dorkaVersion=…`),
  `src/main/resources/application.conf` (`dorkaVersion = "…"`), `CHANGELOG.md` (`## [[Unreleased]]` → `### Changed`).
- `monet.json` written as `JSON.stringify(data, null, 2) + "\n"`, lines sorted by numeric `branch` ascending, at most 3
  (a 4th drops the lowest branch). Line: `branch` (first component of `pluginSinceBuild`), `version`, `sinceBuild`,
  `untilBuild`, `zipUrl` = `https://github.com/edgafner/Monet/releases/download/<version>/Monet-<version>.zip`.
- dorka version: today (UTC, `YYYY.MM.DD`); if that or an earlier day is already a published dorka release, the next
  day after the newest published release; if `main`'s `dorkaVersion` is unreleased and newer than every published
  release, kept. No 4-part suffixes (dorka's changelog parser reads `\d+\.\d+\.\d+`).
- Changelog line: `- Monet <version> for IDE <branch>`. PR title: `Monet <version> for IDE <branch>`, head branch
  `monet-<version>`, base `main` on `edgafner/dorka`.
- Idempotent: nothing is opened when dorka's `main` already has that exact line, or an open PR from `monet-<version>`
  exists. Pre-releases run the same path.
- Secret `DORKA_PR_TOKEN` missing → `::warning::` and skip; never fail the release for it.
- Changelog PR base = the release's `target_commitish` when it is a branch on origin, else `main` with a warning.
- Every Gradle command takes `--no-scan`. Raise `docs/testing/test-counts.properties` minimums by exactly the tests
  added; never lower them.

## Review Focus

1. **The configured URL carries a query string or trailing slash** (`…/updatePlugins.xml?channel=eap`, `…xml/`): it
   must still be chosen, and the stored source must equal what the IDE compares against (the IDE trims both). Tests in
   Task 1 (`queryAndSlashStillMatch`, `testOwnSourceIsTheConfiguredRepository`).
2. **A look-alike only in the query** (`https://x/?next=/plugins/monet/updatePlugins.xml`) or an unparsable entry:
   never chosen, no exception. Task 1 (`lookAlikeInQueryIsIgnored`, `unparsableEntryIsSkipped`).
3. **Re-running a release or promoting a pre-release**: the script changes nothing and reports `changed=false`.
   Task 2 (`sameVersionIsUnchanged`).
4. **Release on a day dorka already released, or at a month/year end**: the version is a valid, unused, newer date.
   Task 2 (`todayAlreadyReleased`, `monthRollover`, `yearRollover`).
5. **dorka's files drift** (no `### Changed` under Unreleased, a missing `dorkaVersion` line): the script fails loudly
   before writing anything rather than producing a half-edited PR. Task 2 (`missingSectionThrows`,
   `missingVersionLineThrows`) and the CLI computes every new text before writing any file.

---

### Task 1: Our own update source follows the configured dorka repository

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/gateway/OwnUpdateRepository.kt`
- Modify: `backend/src/main/kotlin/com/gafner/monet/gateway/Platform263Gateway.kt:515-521` (`assignUpdateSource`)
- Modify: `backend/src/main/kotlin/com/gafner/monet/gateway/PlatformGateway.kt:149-153` (KDoc of `assignUpdateSource`)
- Test: `backend/src/test/kotlin/com/gafner/monet/gateway/OwnUpdateRepositoryTest.kt` (same framework and imports
  style as `backend/src/test/kotlin/com/gafner/monet/engine/ApplyPipelineTest.kt`)
- Test: `src/test/kotlin/com/gafner/monet/gateway/GatewayQueryTest.kt` (light test, JUnit 3 style `fun testX`)
- Modify: `docs/testing/test-counts.properties` (`a.backend/build/test-results/test` +7, `a.build/test-results/test` +3)

**Interfaces:**
- Produces:
  - `const val DORKA_UPDATE_REPOSITORY = "https://dorkag.com/plugins/monet/updatePlugins.xml"`
  - `const val UPDATE_REPOSITORY_PATH = "/plugins/monet/updatePlugins.xml"`
  - `fun ownUpdateRepository(configuredHosts: List<String>): String`

- [ ] **Step 1: Write the failing pure tests** (`OwnUpdateRepositoryTest`):

```kotlin
@Test fun canonicalWhenNothingConfigured() = assertEquals(DORKA_UPDATE_REPOSITORY, ownUpdateRepository(emptyList()))
@Test fun configuredCanonicalIsReturned() = assertEquals(DORKA_UPDATE_REPOSITORY, ownUpdateRepository(listOf(DORKA_UPDATE_REPOSITORY)))
@Test fun mirrorIsReturnedAsConfigured() {
  val mirror = "https://example.test/mirror/plugins/monet/updatePlugins.xml"
  assertEquals(mirror, ownUpdateRepository(listOf("https://other.test/updatePlugins.xml", mirror)))
}
@Test fun queryAndSlashStillMatch() {
  val q = "https://example.test/plugins/monet/updatePlugins.xml?channel=eap"
  assertEquals(q, ownUpdateRepository(listOf(q)))
  val s = "https://example.test/plugins/monet/updatePlugins.xml/"
  assertEquals(s, ownUpdateRepository(listOf(s)))
}
@Test fun firstMatchWins() {
  val a = "https://a.test/plugins/monet/updatePlugins.xml"; val b = "https://b.test/plugins/monet/updatePlugins.xml"
  assertEquals(a, ownUpdateRepository(listOf(a, b)))
}
@Test fun lookAlikeInQueryIsIgnored() =
  assertEquals(DORKA_UPDATE_REPOSITORY, ownUpdateRepository(listOf("https://x.test/?next=/plugins/monet/updatePlugins.xml")))
@Test fun unparsableEntryIsSkipped() =
  assertEquals(DORKA_UPDATE_REPOSITORY, ownUpdateRepository(listOf("not a url ::", "https://x.test/other.xml")))
```

- [ ] **Step 2: Run and see them fail**

Run: `./gradlew :backend:test --tests "com.gafner.monet.gateway.OwnUpdateRepositoryTest" --no-scan`
Expected: compilation failure (`ownUpdateRepository` unresolved).

- [ ] **Step 3: Implement `OwnUpdateRepository.kt`.** Parse each entry with `java.net.URI` (a
  `URISyntaxException`/`IllegalArgumentException` skips the entry); match on `rawPath` with trailing `/` trimmed,
  case-sensitive `endsWith(UPDATE_REPOSITORY_PATH)`; return the entry string unchanged.

- [ ] **Step 4: Run the pure tests**

Run: `./gradlew :backend:test --tests "com.gafner.monet.gateway.OwnUpdateRepositoryTest" --no-scan`
Expected: PASS, 7 tests.

- [ ] **Step 5: Write the failing light tests** in `GatewayQueryTest` (feature switched on via
  `Registry.get(UPDATE_SOURCE_FEATURE).setValue(true, testRootDisposable)`; configured hosts through
  `UpdateSettings.getInstance().storedPluginHosts`, added in the test and removed in `finally`; erase every source the
  test set in `finally` while the feature is still on, as `testUpdateSourceIsStoredWhenFeatureOn` does):

```kotlin
fun testOwnSourceIsTheConfiguredRepository() {
  // stored host "https://example.test/m/plugins/monet/updatePlugins.xml?channel=eap"
  assertTrue(gw.assignUpdateSource(OWN))
  assertEquals("https://example.test/m/plugins/monet/updatePlugins.xml", gw.updateSourceOf(OWN)) // IDE trims the query
}
fun testOwnSourceFallsBackToDorkag() {
  assertTrue(gw.assignUpdateSource(OWN))
  assertEquals("https://dorkag.com/plugins/monet/updatePlugins.xml", gw.updateSourceOf(OWN))
}
fun testCustomizationSourceStaysTheInvalidHost() {
  // stored host as in the first test, customization ID installed as in testUpdateSourceIsStoredWhenFeatureOn
  assertTrue(gw.assignUpdateSource(ID))
  assertEquals("updates.monet.invalid", gw.updateSourceOf(ID))
}
```

`OWN` is `"com.gafner.monet"`; add it next to the test's existing `ID` constants.

- [ ] **Step 6: Run and see the first two fail**

Run: `./gradlew test --tests "com.gafner.monet.gateway.GatewayQueryTest" --no-scan`
Expected: `testOwnSourceIsTheConfiguredRepository` and `testOwnSourceFallsBackToDorkag` FAIL (got
`updates.monet.invalid`); the customization test passes.

- [ ] **Step 7: Change `Platform263Gateway.assignUpdateSource`:** for `OWN_PLUGIN_ID` the host is
  `ownUpdateRepository(RepositoryHelper.getCustomPluginRepositoryHosts())`; for a customization it stays
  `UPDATE_HOST`. Rewrite the KDoc in `PlatformGateway.assignUpdateSource` to say both (spec: "Monet: its own update
  source") and keep the `UPDATE_HOST` KDoc saying it serves customizations only.

- [ ] **Step 8: Run the gates**

Run: `./gradlew verifyTestCounts -Ptier=a --no-scan --rerun-tasks --no-build-cache` (after raising the two minimums)
Expected: BUILD SUCCESSFUL.
Run: `./gradlew checkInternalApiBaseline --no-scan`
Expected: passes at 127 (skip with a ledger note if PR #20 is not merged yet).

- [ ] **Step 9: Commit**

```bash
git add backend/src src/test docs/testing/test-counts.properties
git commit -m "feat: give Monet the update source of the dorka repository the user configured"
```

### Task 2: The dorka-edit script and its specs

**Files:**
- Create: `.github/scripts/dorka-pr/edit.ts` (pure functions)
- Create: `.github/scripts/dorka-pr/main.ts` (CLI)
- Create: `connector/tests/dorkaPr.spec.ts` (one `describe('dorka-pr', …)`, as the other specs)
- Modify: `connector/tsconfig.json` (`include` adds `"../.github/scripts/dorka-pr/**/*.ts"`)
- Modify: `build.gradle.kts` (`connectorTest` and `connectorTypecheck`: `inputs.dir(layout.projectDirectory.dir(".github/scripts/dorka-pr"))`)
- Modify: `docs/testing/test-counts.properties` (`a.build/test-results/connector` +18)

**Interfaces:**
- Produces (`edit.ts`):
  - `export type MonetLine = { branch: string; version: string; sinceBuild: string; untilBuild: string; zipUrl: string }`
  - `export function lineFor(version: string, sinceBuild: string, untilBuild: string): MonetLine`
  - `export function upsertLine(monetJson: string, line: MonetLine): { text: string; changed: boolean; dropped: string | null }`
  - `export function nextDorkaVersion(current: string, today: string, released: string[]): string`
  - `export function setGradleVersion(gradleProperties: string, version: string): string`
  - `export function setConfVersion(applicationConf: string, version: string): string`
  - `export function addChangelogLine(changelog: string, entry: string): string`
- Produces (`main.ts`): `node .github/scripts/dorka-pr/main.ts --dorka <dir> --version <v> --since <s> --until <u> --today <YYYY.MM.DD> --released <file, one tag per line>`;
  prints `key=value` lines for `$GITHUB_OUTPUT`: `changed=true|false`, and when true also `branch=`,
  `dorka_version=`, `dropped=` (empty when none). Computes all four new texts before writing any file.

- [ ] **Step 1: Write the failing specs** (18 tests):

```ts
// upsertLine — base fixture: lines 262 (2026.2.9) and 263 (2026.3.2), plus pluginId/name/description
test('replaces its own branch')            // 263 → 2026.3.3: changed, 262 untouched, dropped null
test('adds a new branch, sorted')          // 271 → order ["262","263","271"]
test('a fourth line drops the lowest')     // fixture 261,262,263 + 271 → ["262","263","271"], dropped "261"
test('sameVersionIsUnchanged')             // 263 → 2026.3.2 again: changed false, text === input byte for byte
test('adds to an empty list')              // lines [] + 263 → one line
test('keeps the other fields')             // pluginId, name, description unchanged; output ends with "\n"
test('lineFor builds the zip url')         // lineFor("2026.3.3","263","263.*") → branch "263",
                                           // zipUrl "https://github.com/edgafner/Monet/releases/download/2026.3.3/Monet-2026.3.3.zip"
test('lineFor takes the first component')  // lineFor("x","263.7307","263.*").branch === "263"
// nextDorkaVersion
test('today when free')                    // ("2026.11.27", "2026.12.02", ["2026.11.27"]) → "2026.12.02"
test('todayAlreadyReleased')               // ("2026.12.02", "2026.12.02", ["2026.11.27","2026.12.02"]) → "2026.12.03"
test('unreleased newer version is kept')   // ("2026.12.01", "2026.12.02", ["2026.11.27"]) → "2026.12.01"
test('monthRollover')                      // ("2026.11.30", "2026.11.30", ["2026.11.30"]) → "2026.12.01"
test('yearRollover')                       // ("2026.12.31", "2026.12.31", ["2026.12.31"]) → "2027.01.01"
// changelog and version lines — fixture: dorka's CHANGELOG head as on origin/main (Unreleased with empty
// Added/Changed/Deprecated/Removed/Fixed/Security, then ## [[2026.11.27]] - 2026-11-27)
test('adds the line under Changed')        // result contains "### Changed\n\n- Monet 2026.3.3 for IDE 263\n\n### Deprecated"
test('appends after existing items, once') // existing "- Bump dependencies" stays first; adding the same entry twice gives one copy
test('missingSectionThrows')               // no "### Changed" under Unreleased → throws; also no "## [[Unreleased]]"
test('sets both version lines')            // gradle "dorkaVersion=2026.11.27" → "dorkaVersion=2026.12.02";
                                           // conf '    dorkaVersion = "2026.11.27"' keeps its indentation
test('missingVersionLineThrows')           // either text without its line → throws
```

- [ ] **Step 2: Run and see them fail**

Run: `./gradlew connectorTest --no-scan`
Expected: FAIL — `dorkaPr.spec.ts` cannot import `../../.github/scripts/dorka-pr/edit.ts`.

- [ ] **Step 3: Implement `edit.ts`.** Dates are `YYYY.MM.DD`, compared as strings after zero-padding; the next day
  is computed with `Date.UTC`. Version lines are matched with `/^dorkaVersion=.*$/m` and
  `/^(\s*)dorkaVersion = ".*"$/m`, each required exactly once. Imports use the `.ts` extension (the connector specs
  run under Node's type stripping: no enums, no parameter properties).

- [ ] **Step 4: Implement `main.ts`** with `node:util` `parseArgs` and `node:fs`; no other dependencies.

- [ ] **Step 5: Run specs and type check**

Run: `./gradlew connectorTest connectorTypecheck --no-scan`
Expected: PASS; junit shows the 18 new tests.

- [ ] **Step 6: Try the CLI on a copy of dorka's main**

```bash
T=$(mktemp -d) && git -C ~/IdeaProjects/edgafner/services/dorka archive origin/main gradle.properties CHANGELOG.md src/main/resources/application.conf | tar -x -C "$T"
mkdir -p "$T/src/main/resources/plugins" && printf '{\n  "pluginId": "com.gafner.monet",\n  "name": "Monet",\n  "description": "d",\n  "lines": []\n}\n' > "$T/src/main/resources/plugins/monet.json"
printf '2026.11.27\n' > "$T/released.txt"
node .github/scripts/dorka-pr/main.ts --dorka "$T" --version 2026.3.2 --since 263 --until '263.*' --today 2026.12.02 --released "$T/released.txt"
git diff --no-index /dev/null "$T/src/main/resources/plugins/monet.json"; grep -n "dorkaVersion" "$T/gradle.properties" "$T/src/main/resources/application.conf"
```
Expected: prints `changed=true`, `branch=263`, `dorka_version=2026.12.02`, `dropped=`; the file has one 263 line;
both version lines say `2026.12.02`. A second identical run prints `changed=false`.

- [ ] **Step 7: Gate and commit**

Run: `./gradlew verifyTestCounts -Ptier=a --no-scan --rerun-tasks --no-build-cache`
Expected: BUILD SUCCESSFUL.

```bash
git add .github/scripts/dorka-pr connector build.gradle.kts docs/testing/test-counts.properties
git commit -m "feat: script that sets a Monet line in dorka's plugin repository"
```

### Task 3: `release.yml` without Marketplace, branch-aware, opening the dorka PR

**Files:**
- Modify: `.github/workflows/release.yml`
- Modify: `build.gradle.kts:176-182` (remove the `publishing { }` block and its comment)
- Modify: `.github/scripts/check-release-tag.sh` (comment line 2: "the version the release builds", not publishPlugin)
- Modify: `.github/scripts/dorka-pr/edit.ts`, `.github/scripts/dorka-pr/main.ts`, `connector/tests/dorkaPr.spec.ts`,
  `docs/testing/test-counts.properties` (`a.build/test-results/connector` +4) — *(added 2026-12-02, ruling: the
  description)*

**Interfaces:**
- Consumes: Task 2's CLI contract (arguments and `key=value` output). Since Task 2's fix round, `upsertLine` returns
  `changed: false, dropped: <incoming branch>` when the incoming line is older than three newer ones; the CLI then
  prints `changed=false` and `dropped=<branch>` and edits nothing.
- Produces (`edit.ts`), *(ruling 2026-12-02: `monet.json`'s `description` is the built plugin.xml's, as the spec says)*:
  - `export function descriptionFromPluginXml(pluginXml: string): string` — the text of the one `<description>`
    element: the inside of a `<![CDATA[…]]>` when present, else the text with the five XML entities unescaped; trimmed.
    Throws when there is no `<description>`.
  - `export function setDescription(monetJson: string, description: string): { text: string; changed: boolean }` —
    unchanged text (byte for byte) when equal.
  - CLI: new required option `--plugin-xml <path>`. After `upsertLine`: if it reported the incoming branch as
    dropped, nothing changes (as now). Otherwise `setDescription` runs on its text, and `changed` is true when either
    changed.

- [ ] **Step 0: The description (TDD).** Add 4 specs to `dorkaPr.spec.ts`: 'description from CDATA' (a plugin.xml
  with `<description><![CDATA[<p>Hi &amp; <b>x</b></p>]]></description>` → `<p>Hi &amp; <b>x</b></p>`),
  'description from escaped text' (`<description>&lt;p&gt;A &amp; B&lt;/p&gt;</description>` → `<p>A & B</p>`),
  'setDescription changes the field' (other fields and lines kept, output ends with "\n"), 'setDescription is
  unchanged when equal' (text === input). Watch them fail, implement, run `./gradlew connectorTest connectorTypecheck
  --no-scan`, raise the connector minimum by 4. Re-run the Task 2 dry run with `--plugin-xml
  build/tmp/patchPluginXml/plugin.xml` (after `./gradlew buildPlugin --no-scan`): `monet.json`'s description is the
  HTML of the README's plugin description.

- [ ] **Step 1: Rewrite the header comment** of `release.yml`: on a GitHub release (or pre-release) it checks the tag,
  patches the changelog, builds the plugin, uploads the zip to the release, opens the changelog PR on the tag's
  branch, and opens the dorka PR (`DORKA_PR_TOKEN`; skipped with a warning without it). Drop the Marketplace and
  first-upload sentences; point to the spec.

- [ ] **Step 2: Replace "Publish Plugin"** with "Build Plugin": `./gradlew buildPlugin --no-scan`. Remove the
  `PUBLISH_TOKEN` env. Remove the `publishing { }` block from `build.gradle.kts`.

- [ ] **Step 3: Branch-aware changelog PR.** In "Create Pull Request" add `TARGET: ${{ github.event.release.target_commitish }}`
  and compute `BASE`: `TARGET` when `git ls-remote --exit-code --heads origin "$TARGET"` succeeds, otherwise
  `main` with `echo "::warning::release target '$TARGET' is not a branch; changelog PR goes to main"`. Use
  `--base "$BASE"`.

- [ ] **Step 4: Add "Setup Node"** (`actions/setup-node@v7.1.0`, `node-version: 24`, same pin as `build.yml`) before
  the new step.

- [ ] **Step 5: Add "Open dorka PR"** as the last step, `env: DORKA_PR_TOKEN: ${{ secrets.DORKA_PR_TOKEN }}`,
  `VERSION: ${{ github.event.release.tag_name }}`. Its script, in order:
  1. `DORKA_PR_TOKEN` empty → `echo "::warning::DORKA_PR_TOKEN is not set; dorka is not updated"`; `exit 0`.
  2. `export GH_TOKEN="$DORKA_PR_TOKEN"`. If `gh pr list -R edgafner/dorka --head "monet-$VERSION" --state open --json number --jq length`
     is not `0` → notice and `exit 0`.
  3. Read `pluginSinceBuild` and `pluginUntilBuild` with the same `./gradlew properties --property … --quiet
     --console=plain --no-scan | tail -n 1 | cut -f2- -d ' '` form the tag check uses.
  4. `gh release list -R edgafner/dorka --exclude-drafts --limit 100 --json tagName --jq '.[].tagName' > "$RUNNER_TEMP/released.txt"`.
  5. `git clone --depth 1 "https://x-access-token:${DORKA_PR_TOKEN}@github.com/edgafner/dorka.git" "$RUNNER_TEMP/dorka"`.
  6. Run the CLI with `--today "$(date -u +%Y.%m.%d)"` and `--plugin-xml build/tmp/patchPluginXml/plugin.xml`,
     capturing its output to `$RUNNER_TEMP/dorka-pr.out` and appending it to `$GITHUB_OUTPUT`. `changed=false` with a
     non-empty `dropped` → `echo "::warning::IDE line $DROPPED is older than the three lines dorka serves; dorka is
     not changed"` and `exit 0`; `changed=false` otherwise → notice and `exit 0`.
  7. In the clone: branch `monet-$VERSION`, `git add -A`, commit "Monet $VERSION for IDE $BRANCH" as the
     `GitHub Action` user the changelog step uses, push, then
     `gh pr create -R edgafner/dorka --base main --head "monet-$VERSION" --title "Monet $VERSION for IDE $BRANCH"`
     with a body listing: the line set, the new `dorkaVersion`, the dropped branch when `dropped` is not empty, and
     "Merge, then publish dorka's release draft to make it live."

- [ ] **Step 6: Lint**

Run: `actionlint .github/workflows/release.yml`
Expected: no output, exit 0.
Run: `./gradlew buildPlugin --no-scan`
Expected: BUILD SUCCESSFUL (the build script still configures without `publishing`).

- [ ] **Step 7: Commit**

```bash
git add .github/scripts/dorka-pr connector/tests docs/testing/test-counts.properties
git commit -m "feat: dorka's Monet description comes from the built plugin.xml"
git add .github/workflows/release.yml .github/scripts/check-release-tag.sh build.gradle.kts
git commit -m "ci: release to dorka instead of Marketplace"
```

### Task 4: Install docs and dated notes

**Files:**
- Modify: `README.md` (the install text outside the `<!-- Plugin description -->` markers; the description block
  itself only if it names Marketplace — it does not today)
- Modify: `claude-plugin/README.md:18-19`
- Modify: `docs/superpowers/specs/2026-11-27-live-ide-customizations-design.md` (§4 near line 197 "B is the path from
  2026.3.1 on", and §6.5 "Update-source warning")
- Modify: `docs/superpowers/specs/2026-11-29-marketplace-release-and-ci-design.md` (one dated note at the top)
- Modify: `docs/release/first-marketplace-upload.md` (dated note; step 5 "Later releases" points to the new flow and
  says how to drop a line by hand: a dorka PR deleting that entry from `monet.json`)
- Modify: `CHANGELOG.md` (`[Unreleased]`, `### Changed`, one emoji bullet in the file's style)

- [ ] **Step 1: The install steps** (README "Install" part and `claude-plugin/README.md`), word for word:
  1. In the IDE: Settings → Plugins → ⚙ → Manage Plugin Repositories → add
     `https://dorkag.com/plugins/monet/updatePlugins.xml`.
  2. On the Marketplace tab, search for "Monet" and install it.
  3. Accept the IDE's notice about third-party plugins.

  Then one line: updates arrive through the IDE's normal plugin updates. Remove the "Once its JetBrains Marketplace
  listing is approved" sentence.

- [ ] **Step 2: Dated notes** (`*(2026-12-02)*`, no earlier text rewritten): main spec §4 — the IDE plugin now comes
  from dorka's custom repository, not Marketplace (link the new spec); §6.5 — our own plugin's source is now the
  configured dorka repository, customizations keep the invalid host; the marketplace-release design and
  `first-marketplace-upload.md` — superseded by the new spec for distribution.

- [ ] **Step 3: CHANGELOG line:** `- 📦 The IDE plugin installs and updates from dorkag.com's plugin repository (Settings → Plugins → Manage Plugin Repositories)`.

- [ ] **Step 4: Gate** (the connector's `readme.spec.ts` reads `claude-plugin/README.md`)

Run: `./gradlew verifyTestCounts -Ptier=a --no-scan --rerun-tasks --no-build-cache`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 5: Commit**

```bash
git add README.md claude-plugin/README.md docs CHANGELOG.md
git commit -m "docs: install Monet from dorkag.com's plugin repository"
```

## Acceptance (by hand, with Jonathan, after both plans' PRs merge and dorka is released)

1. Jonathan adds secret `DORKA_PR_TOKEN` to `edgafner/Monet` (fine-grained, `edgafner/dorka` only, contents and pull
   requests: write).
2. Bump Monet to 2026.3.2 (`gradle.properties` and `claude-plugin/.claude-plugin/plugin.json`), merge, publish GitHub
   release `2026.3.2` from `main`. Check: zip on the release; a dorka PR "Monet 2026.3.2 for IDE 263" with
   `dorkaVersion` bumped and one changelog line; `curl -sI https://github.com/edgafner/Monet/releases/download/2026.3.2/Monet-2026.3.2.zip`
   answers 302 (closes spike constraint 2).
3. Merge the dorka PR, publish dorka's draft. `curl 'https://dorkag.com/plugins/monet/updatePlugins.xml?build=IU-263.7307.200'`
   lists 2026.3.2.
4. In a real IU 2026.3 (not the shared IDE): add the URL, install Monet, accept the notice; Monet loads with no
   restart; after a restart its update source is the dorkag URL.
5. Release 2026.3.3 the same way; the IDE's own update notification offers it.
6. Screenshot for the dorkag.com page (dorka plan, Task 3).
