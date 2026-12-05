# Shipped Icons Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Claude gives the tool windows and actions it builds a shipped IntelliJ icon, picked with
https://intellij-icons.jetbrains.design/, and Apply refuses an `icon="…"` the running IDE cannot load.

**Architecture:** A pure check in `DescriptorRules` collects every `icon` attribute and asks a new `DescriptorContext`
member whether it exists. `ApplyPipeline` answers it for a new Apply: a path against the jar names of the snapshot's
`resources/`, a reflective reference through a new `PlatformGateway.iconExists` (the public `IconLoader.findIcon` with the
core class loader and the loaders of the declared plugins and modules). The guidance is a skill in the Claude plugin,
pointed at by one sentence in `customization_create`'s description.

**Tech Stack:** Kotlin (backend, IntelliJ Platform 263), TypeScript (Claude plugin, node:test, strict tsc), Gradle.

**Spec:** `docs/superpowers/specs/2026-12-02-shipped-icons-design.md` (revised 2026-12-03 after review)

## Global Constraints

- Refusal text, exact: `refused: icon "<ref>" on <element> is not an icon of this IDE; use an AllIcons reference from https://intellij-icons.jetbrains.design/`
  where `<element>` is `<tag> <id>` (e.g. `<toolWindow> Branch Button`, `<action> my.Action`), or `<tag>` alone when the element has no `id`.
- Placeholders, exact: tool window `AllIcons.Toolwindows.ToolWindowPalette`; action or button `AllIcons.Nodes.Plugin`.
- Reflective vs path, the platform's rule (263 `ImageDataByPathLoader.isReflectivePath`): reflective iff
  `!ref.startsWith("/") && !ref.endsWith(".svg") && (ref.contains("Icons.") || ref.startsWith("AllIcons.") || ref.startsWith("Badge."))`.
  Everything else is a path, leading `/` optional.
- Skill path: `claude-plugin/skills/customization-icons/SKILL.md`. Data file: `https://intellij-icons.jetbrains.design/data.json`.
- No rule is written in two places (prompt-audit rule): the skill holds the guidance; `tools.json` only points at it.
- No new `@ApiStatus.Internal` call (`internalApiBaseline=127` in `gradle.properties` only goes down): `IconLoader.findIcon` is public.
- Gradle always with `--no-scan`; root-project tests are `:test` (an unqualified `test --tests` also hits `:backend:test`).
- Never catch `CancellationException` or `ProcessCanceledException` without rethrowing.
- New tests raise the minimums in `docs/testing/test-counts.properties` (never lowered).

## Rulings made while planning

- `iconExists` gets the declared plugins and modules: `(ref: String, plugins: List<String>, modules: List<String>) -> Boolean`,
  because the context is built before the descriptor is read, and icon classes live in plugin and module class loaders
  (Git's is `com.intellij.vcs.git.icons.GitIcons` in `vcs-git.jar`; `icons.SpellcheckerIcons` sits in a content module).
- Its default is `{ _, _, _ -> true }`. Only a **new Apply** passes the real check; `installApplied`, `recordBuild` and
  `rebuild` keep the default (spec: a vanished icon falls back to the generic one instead of taking a customization out).
- A blank `icon=""` is not checked. Icon problems come after every other problem; the check runs even when other problems
  exist, so Claude gets every refusal in one round.
- Paths are checked against a set of names, never the file system: no `InvalidPathException`, case-sensitive like the jar,
  and the same `PluginPackager.resourceName` rule the packager uses (so `Resources/` on Linux is found too).

## Review Focus

1. The site's `java` value pasted with its suffix, `AllIcons.Toolwindows.ToolWindowChanges@20x20`: refused (Task 2 test).
2. A path that names nothing packed: `/../plugin.xml`, `/icons/../icons/x.svg`, `//icons/x.svg`, `/icons/X.svg` for `x.svg`,
   or a NUL character: refused, never an exception (Task 3 tests).
3. A path without a leading slash, `icons/x.svg`, for a packed file: accepted, as the IDE loads it (Task 3 test).
4. An icon class reachable only through a declared plugin or module: refused without the declaration, accepted with it (Task 2 test).
5. `rebuild` of a stored snapshot whose icon this IDE lacks: still loads (Task 3 test).

---

### Task 1: The icon check in DescriptorRules

**Files:**
- Modify: `backend/src/main/kotlin/com/gafner/monet/descriptor/DescriptorRules.kt` (`DescriptorContext`, `readExtensions`, `readActions`, `apply`)
- Test: `backend/src/test/kotlin/com/gafner/monet/descriptor/DescriptorRulesTest.kt`

**Interfaces:**
- Produces: `DescriptorContext.iconExists: (ref: String, plugins: List<String>, modules: List<String>) -> Boolean = { _, _, _ -> true }`
  (last constructor parameter, so the five existing call sites compile unchanged);
  `DescriptorRules.isReflectiveIcon(ref: String): Boolean` (the rule in Global Constraints);
  `DescriptorRules.ICONS_SITE = "https://intellij-icons.jetbrains.design/"`.

- [ ] **Step 1: Write the failing tests** in `DescriptorRulesTest`, with a context whose `iconExists` knows only
  `AllIcons.Nodes.Plugin` and records its calls:

```kotlin
private val seen = mutableListOf<Triple<String, List<String>, List<String>>>()
private val iconCtx = ctx.copy(iconExists = { ref, p, m -> seen += Triple(ref, p, m); ref == "AllIcons.Nodes.Plugin" })

@Test fun knownIconPasses() {
  assertIs<Ok>(apply(withExtension("""<toolWindow id="Health" factoryClass="a.F" icon="AllIcons.Nodes.Plugin"/>"""), iconCtx))
}
@Test fun unknownToolWindowIconIsRefused() {
  val r = apply(withExtension("""<toolWindow id="Health" factoryClass="a.F" icon="AllIcons.Nope.Nope"/>"""), iconCtx) as Invalid
  assertEquals(listOf("""refused: icon "AllIcons.Nope.Nope" on <toolWindow> Health is not an icon of this IDE; use an AllIcons reference from https://intellij-icons.jetbrains.design/"""), r.problems)
}
@Test fun actionGroupAndNestedActionIconsAreChecked() {
  val xml = withChild("""<actions><group id="g" icon="X.G"><action id="a" class="a.A" icon="X.A"/></group><action id="b" class="a.B" icon="AllIcons.Nodes.Plugin"/></actions>""")
  val r = apply(xml, iconCtx) as Invalid
  assertEquals(2, r.problems.size); assertContains(r.problems[0], "on <group> g"); assertContains(r.problems[1], "on <action> a")
}
@Test fun elementWithoutIdIsNamedByTag() { /* <typeIcon className="a.T" icon="X.T"/> → "on <typeIcon> is not" */ }
@Test fun blankIconIsNotChecked() { /* icon="" → Ok, seen is empty */ }
@Test fun iconProblemsComeAfterTheOthers() { /* a <depends> problem plus an unknown icon → problems[0] is the <depends> one, problems[1] the icon */ }
@Test fun declaredPluginsAndModulesReachTheCheck() {
  /* availablePlugins + "Git4Idea"; the XML is depOn("Git4Idea") with <module name="intellij.platform.vcs.dvcs"/> in <dependencies>
     (availableModules + it) and an action icon="AllIcons.Nodes.Plugin" added to THAT string →
     seen.single() == Triple("AllIcons.Nodes.Plugin", listOf("com.intellij.modules.platform", "Git4Idea"), listOf("intellij.platform.vcs.dvcs")) */
}
@Test fun defaultContextAcceptsAnyIcon() { assertIs<Ok>(apply(withExtension("""<toolWindow id="H" factoryClass="a.F" icon="AllIcons.Nope.Nope"/>"""))) }
@Test fun reflectiveRule() {
  assertTrue(DescriptorRules.isReflectiveIcon("AllIcons.Nodes.Plugin")); assertTrue(DescriptorRules.isReflectiveIcon("com.intellij.vcs.git.icons.GitIcons.Worktree"))
  assertFalse(DescriptorRules.isReflectiveIcon("/icons/x.svg")); assertFalse(DescriptorRules.isReflectiveIcon("icons/x.svg"))
  assertFalse(DescriptorRules.isReflectiveIcon("x.svg")); assertFalse(DescriptorRules.isReflectiveIcon("AllIcons.X.svg")); assertFalse(DescriptorRules.isReflectiveIcon("Nope"))
}
```

- [ ] **Step 2: Run them, expect FAIL** (compile error: no `iconExists`).
  Run: `./gradlew :backend:test --no-scan --tests 'com.gafner.monet.descriptor.DescriptorRulesTest'`

- [ ] **Step 3: Implement.** `readExtensions` and `readActions` collect `(ref, element label)` for every non-blank `icon`
  attribute in pre-order (actions and groups at any depth). After every other check, `apply` calls
  `ctx.iconExists(ref, plugins.toList(), modules.toList())` for each and appends the refusal text.

- [ ] **Step 4: Run the class again, expect PASS**, then `./gradlew :backend:test --no-scan`.

- [ ] **Step 5: Commit** `feat: refuse an icon reference the IDE does not have`.

---

### Task 2: `PlatformGateway.iconExists`

**Files:**
- Modify: `backend/src/main/kotlin/com/gafner/monet/gateway/PlatformGateway.kt`, `backend/src/main/kotlin/com/gafner/monet/gateway/Platform263Gateway.kt`
- Modify: `backend/src/test/kotlin/com/gafner/monet/engine/FakePlatformGateway.kt`
- Create: `src/test/kotlin/com/gafner/monet/gateway/GatewayIconTest.kt` (a `MonetLightTestCase`, like `GatewayQueryTest`)

**Interfaces:**
- Consumes: `DescriptorRules.isReflectiveIcon` (Task 1).
- Produces: `fun iconExists(reference: String, declaredPlugins: List<String>, declaredModules: List<String>): Boolean` on
  `PlatformGateway`: false for a non-reflective reference; otherwise true when `IconLoader.findIcon(reference, loader)` is
  non-null for the core loader (`AllIcons::class.java.classLoader`) or the class loader of a declared plugin or module. Never
  throws (rethrows only cancellation).
- Fake: `val knownIcons: MutableSet<String> = mutableSetOf("AllIcons.Toolwindows.ToolWindowPalette", "AllIcons.Nodes.Plugin")`,
  `iconExists` = `reference in knownIcons`.

- [ ] **Step 1: Write the failing light test** `GatewayIconTest`. `PLUGIN_ICON` and its plugin or module are the builder's
  pick: an icon class enabled in the test IDE but not visible to the core loader (check `icons.SpellcheckerIcons` and its
  content module first).

```kotlin
fun testPlaceholdersExist() {
  assertTrue(gw.iconExists("AllIcons.Toolwindows.ToolWindowPalette", emptyList(), emptyList()))
  assertTrue(gw.iconExists("AllIcons.Nodes.Plugin", emptyList(), emptyList()))
}
fun testSiteSuffixIsNotAReference() {
  assertTrue(gw.iconExists("AllIcons.Toolwindows.ToolWindowChanges", emptyList(), emptyList()))
  assertFalse(gw.iconExists("AllIcons.Toolwindows.ToolWindowChanges@20x20", emptyList(), emptyList()))
}
fun testUnknownIconDoesNotExist() { assertFalse(gw.iconExists("AllIcons.Nope.Nope", emptyList(), emptyList())) }
fun testPluginIconNeedsItsDeclaration() {
  assertFalse(gw.iconExists(PLUGIN_ICON, emptyList(), emptyList()))
  assertTrue(gw.iconExists(PLUGIN_ICON, PLUGIN_ICON_PLUGINS, PLUGIN_ICON_MODULES))
}
fun testPathIsNotAskedHere() { assertFalse(gw.iconExists("/icons/x.svg", emptyList(), emptyList())); assertFalse(gw.iconExists("", emptyList(), emptyList())) }
```

- [ ] **Step 2: Run, expect FAIL.** Run: `./gradlew :test --no-scan --tests 'com.gafner.monet.gateway.GatewayIconTest'`

- [ ] **Step 3: Implement** in `Platform263Gateway`. Find the loaders as `compileClasspath` finds plugins and modules
  (enabled only, never ours, aliases resolved through the plugin set), then try `IconLoader.findIcon` per loader. Catch
  `Exception`/`LinkageError` from a lookup as false, after rethrowing `CancellationException` and `ProcessCanceledException`.
  Add the method to `FakePlatformGateway` as above.

- [ ] **Step 4: Run, expect PASS**, then `./gradlew :backend:test --no-scan` (the fake compiles).

- [ ] **Step 5: Commit** `feat: the gateway tells whether an icon reference exists in this IDE`.

---

### Task 3: Apply checks icons on new builds

**Files:**
- Modify: `backend/src/main/kotlin/com/gafner/monet/engine/ApplyPipeline.kt` (`context`, `buildAndSwap`)
- Test: `backend/src/test/kotlin/com/gafner/monet/engine/ApplyPipelineTest.kt`
- Modify: `docs/testing/test-counts.properties` (raise `a.backend/build/test-results/test` and `a.build/test-results/test` by the tests Tasks 1–3 add)

**Interfaces:**
- Consumes: `DescriptorContext.iconExists`, `DescriptorRules.isReflectiveIcon` (Task 1); `PlatformGateway.iconExists`, the fake's `knownIcons` (Task 2).
- Produces: `private fun context(id, version, snapshot: Snapshot? = null)`. With a snapshot, `iconExists` is
  `if (isReflectiveIcon(ref)) gw.iconExists(ref, plugins, modules) else ref.removePrefix("/") in packed`, where
  `packed = snapshot.files.mapNotNull(PluginPackager.resourceName).toSet()`. `buildAndSwap` passes the snapshot only when
  `rebuilding` is false.

- [ ] **Step 1: Write the failing tests.** Resource files go in the source folder before `apply(xml)` (it hashes the source).

```kotlin
@Test fun unknownIconIsInvalidBeforeCompile() { /* toolWindow icon="AllIcons.Nope.Nope" → INVALID, problem contains "AllIcons.Nope.Nope", compiler.calls empty, gw.swapCalls empty */ }
@Test fun placeholderIconLoads() { /* icon="AllIcons.Toolwindows.ToolWindowPalette" → LOADED */ }
@Test fun ownResourceIconLoads() { /* resources/icons/x.svg + icon="/icons/x.svg" → LOADED; icon="icons/x.svg" → LOADED */ }
@Test fun pathsThatNameNothingPackedAreInvalid() {
  /* resources/icons/x.svg present; each of "/icons/none.svg", "/../plugin.xml", "/icons/../icons/x.svg", "//icons/x.svg",
     "/icons/X.svg", "/icons/x\u0000.svg" → INVALID with the refusal text, no exception */
}
@Test fun rebuildDoesNotCheckIcons() { /* apply with icon="AllIcons.Nodes.Plugin" → LOADED; gw.knownIcons.clear(); rebuild(id, records.get(id)!!.appliedHash!!) → LOADED */ }
```

- [ ] **Step 2: Run, expect FAIL.** Run: `./gradlew :backend:test --no-scan --tests 'com.gafner.monet.engine.ApplyPipelineTest'`

- [ ] **Step 3: Implement** `context(…, snapshot)` as in Interfaces; `buildAndSwap` passes the snapshot for a new Apply.
  Raise the two backend/root minimums in `test-counts.properties` to the new counts.

- [ ] **Step 4: Run, expect PASS**, then `./gradlew :test :backend:test --no-scan`.

- [ ] **Step 5: Commit** `feat: Apply checks the icons of a new build`.

---

### Task 4: The guidance for Claude

**Files:**
- Create: `claude-plugin/skills/customization-icons/SKILL.md`
- Modify: `claude-plugin/tools.json` (`customization_create` description), `claude-plugin/README.md` ("What it gives Claude")
- Create: `connector/tests/skills.spec.ts`
- Modify: `build.gradle.kts` (`connectorTest`: `inputs.dir(layout.projectDirectory.dir("claude-plugin/skills"))`)
- Modify: `connector/validate-snapshot.txt` (refresh), `docs/testing/test-counts.properties` (`a.build/test-results/connector`),
  `CHANGELOG.md` (`[Unreleased]` → `### Added`), `docs/testing/by-hand-checklist.md`

**Interfaces:**
- Consumes: the placeholders, the refusal text and the reflective rule (Global Constraints), so the skill matches what Apply says.

- [ ] **Step 1: Write the failing connector test** `skills.spec.ts`, in `readme.spec.ts`'s style (`new URL('../../claude-plugin/…', import.meta.url)`,
  `readFileSync`), strict-typed:

```ts
type Tools = { tools: { name: string; description: string }[] }
const skill = readFileSync(SKILL, 'utf8').replace(/\r\n/g, '\n')
const tools = (JSON.parse(readFileSync(TOOLS_JSON, 'utf8')) as Tools).tools

test('the icons skill is in the plugin', () => {
  assert.match(skill, /^---\nname: customization-icons\ndescription: [^\n]+\n(?:[^\n]*\n)*?---\n/)
  for (const s of ['https://intellij-icons.jetbrains.design/data.json', 'AllIcons.Toolwindows.ToolWindowPalette', 'AllIcons.Nodes.Plugin', '@20x20', 'com.intellij.vcs.git.icons.GitIcons'])
    assert.ok(skill.includes(s), s)
})
test('the README lists the skill', () => { assert.match(readFileSync(README, 'utf8'), /`customization-icons`/) })
test('customization_create points at the skill, and only there', () => {
  const create = tools.find((t) => t.name === 'customization_create')
  assert.ok(create, 'customization_create is in tools.json')
  assert.match(create.description, /customization-icons/)
  assert.equal(tools.filter((t) => t.description.includes('customization-icons')).length, 1)
})
```

- [ ] **Step 2: Run, expect FAIL.** Run: `./gradlew connectorTest connectorTypecheck --no-scan`

- [ ] **Step 3: Write the skill** with the five points of the spec's "Guidance" section, in that order. Its `description`
  says when to use it: whenever a customization gets a tool window, an action, a group or another icon. The data-file search
  is a short `python3 -I` or `jq` filter over a copy downloaded to a scratch folder that prints `set`, `name`, `section`,
  `sizes` and `java` of matches, never the whole file. Add the `connectorTest` input, the one sentence to
  `customization_create` (icons come from the IDE's shipped icons; see the `customization-icons` skill), a
  "**The `customization-icons` skill**" bullet to the README, the CHANGELOG line
  `- 🎨 Claude gives tool windows and actions a shipped IntelliJ icon, and Apply refuses an icon the IDE does not have`, a
  by-hand line (build a tool window with no stated purpose; Claude asks placeholder or job; the tool window shows the chosen
  icon), and raise the connector minimum.

- [ ] **Step 4: Refresh the snapshot and run the full gate.** From the repository root:
  `claude plugin validate claude-plugin 2>&1 | sed "s#$PWD#<repo>#g" > connector/validate-snapshot.txt`, then
  `claude plugin test claude-plugin`, then
  `./gradlew verifyTestCounts -Ptier=a checkInternalApiBaseline --no-scan --rerun-tasks --no-build-cache`.
  Expected: all pass; the snapshot still says `Validation passed`; the internal-API count is unchanged.

- [ ] **Step 5: Commit** `feat: a skill that picks shipped IntelliJ icons for customizations`.
