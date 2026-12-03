# Shipped Icons Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Claude gives the tool windows and actions it builds a shipped IntelliJ icon, picked with
https://intellij-icons.jetbrains.design/, and Apply refuses an `icon="…"` the running IDE cannot load.

**Architecture:** A pure check in `DescriptorRules` collects every `icon` attribute and asks a new `DescriptorContext`
member whether it exists. `ApplyPipeline` answers it: a path (`/icons/x.svg`) against the snapshot's `resources/`, a
reflective reference (`AllIcons.X.Y`) through a new `PlatformGateway.iconExists`. The guidance is a skill in the Claude
plugin, pointed at by one sentence in `customization_create`'s description.

**Tech Stack:** Kotlin (backend, IntelliJ Platform 263), TypeScript (Claude plugin, node:test), Gradle.

**Spec:** `docs/superpowers/specs/2026-12-02-shipped-icons-design.md`

## Global Constraints

- Refusal text, exact: `refused: icon "<ref>" on <element> is not an icon of this IDE; use an AllIcons reference from https://intellij-icons.jetbrains.design/`
  where `<element>` is `<tag> <id>` (e.g. `<toolWindow> Branch Button`, `<action> my.Action`), or `<tag>` alone when the element has no `id`.
- Placeholders, exact: tool window `AllIcons.Toolwindows.ToolWindowPalette`; action or button `AllIcons.Nodes.Plugin`.
- Skill path: `claude-plugin/skills/customization-icons/SKILL.md`. Data file: `https://intellij-icons.jetbrains.design/data.json`.
- A reference containing `/` is a path; anything else is reflective.
- No rule is written in two places (prompt-audit rule): the skill holds the guidance; `tools.json` only points at it.
- Gradle always with `--no-scan`. Never catch `CancellationException` or `ProcessCanceledException` without rethrowing.
- Tests that start an IDE (`./gradlew test`, the root project's light tests) run in a Gradle-started test IDE, never in the
  user's running IntelliJ IDEA.

## Rulings made while planning (the spec leaves them open)

- `DescriptorContext.iconExists` takes the declared plugin ids as a second parameter, `(ref: String, declaredPlugins: List<String>) -> Boolean`,
  because the context is built before the descriptor is read, and a plugin's icon class is found through that plugin's class loader.
- Its default is `{ _, _ -> true }`. Only a **new Apply** passes the real check. Rechecking a stored build (`installApplied`,
  `recordBuild`) and `rebuild` after an IDE update keep the default: a vanished icon falls back to the IDE's generic icon,
  which is harmless, while refusing would take a working customization out. Cost if wrong: a stored build with a missing icon
  shows the generic icon instead of being refused.
- A blank `icon=""` is not checked (the IDE treats it as no icon).

## Review Focus

1. The site's `java` value pasted with its suffix, `AllIcons.Toolwindows.Changes@20x20`: refused with the standard text (Task 2 test).
2. A path that climbs out of `resources/`, `/../plugin.xml` or `/../../x.svg`: refused, never read outside the snapshot (Task 3 test).
3. An icon on a nested `<action>` inside a `<group>`, and on a non-toolWindow extension: checked too (Task 1 test).
4. A plugin icon class whose plugin is not declared (`icons.Nope.X` with no dependency): refused, and no exception from the lookup (Task 2 test).
5. `rebuild` of a stored snapshot whose icon this IDE lacks: still loads (Task 3 test).

---

### Task 1: The icon check in DescriptorRules

**Files:**
- Modify: `backend/src/main/kotlin/com/gafner/monet/descriptor/DescriptorRules.kt` (`DescriptorContext`, `readExtensions`, `readActions`, `apply`)
- Test: `backend/src/test/kotlin/com/gafner/monet/descriptor/DescriptorRulesTest.kt`

**Interfaces:**
- Produces: `DescriptorContext.iconExists: (ref: String, declaredPlugins: List<String>) -> Boolean = { _, _ -> true }` (last
  constructor parameter, so every existing call site compiles unchanged); `DescriptorRules.ICONS_SITE = "https://intellij-icons.jetbrains.design/"`.

- [ ] **Step 1: Write the failing tests** in `DescriptorRulesTest`, with a context whose `iconExists` knows only
  `AllIcons.Nodes.Plugin` and records its calls:

```kotlin
private val seen = mutableListOf<Pair<String, List<String>>>()
private val iconCtx = ctx.copy(iconExists = { ref, plugins -> seen += ref to plugins; ref == "AllIcons.Nodes.Plugin" })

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
@Test fun otherExtensionIconsAreChecked() { /* <statusBarWidgetFactory id="w" implementation="a.W" icon="X.W"/> → one problem "on <statusBarWidgetFactory> w" */ }
@Test fun elementWithoutIdIsNamedByTag() { /* <notificationGroup … icon="X"/> without id → "on <notificationGroup> is not" */ }
@Test fun blankIconIsNotChecked() { /* icon="" → Ok, seen is empty */ }
@Test fun declaredPluginsReachTheCheck() { /* depOn("Git4Idea") with availablePlugins + Git4Idea, an action icon → seen.single().second == listOf("Git4Idea", "com.intellij.modules.platform") in the order Ok.declaredPlugins has */ }
@Test fun defaultContextAcceptsAnyIcon() { assertIs<Ok>(apply(withExtension("""<toolWindow id="H" factoryClass="a.F" icon="AllIcons.Nope.Nope"/>"""))) }
```

- [ ] **Step 2: Run them, expect FAIL** (compile error: no `iconExists`).
  Run: `./gradlew :backend:test --no-scan --tests 'com.gafner.monet.descriptor.DescriptorRulesTest'`

- [ ] **Step 3: Implement.** Add the context member and `ICONS_SITE`. `readExtensions` and `readActions` collect
  `(ref, element label)` pairs for every non-blank `icon` attribute (actions and groups at any depth); after the dependency
  checks, `apply` calls `ctx.iconExists(ref, plugins.toList())` for each and adds the refusal text from Global Constraints.
  Problems keep document order.

- [ ] **Step 4: Run the class again, expect PASS**, then the whole module: `./gradlew :backend:test --no-scan`.

- [ ] **Step 5: Commit** `feat: refuse an icon reference the IDE does not have`.

---

### Task 2: `PlatformGateway.iconExists`

**Files:**
- Modify: `backend/src/main/kotlin/com/gafner/monet/gateway/PlatformGateway.kt`, `backend/src/main/kotlin/com/gafner/monet/gateway/Platform263Gateway.kt`
- Modify: `backend/src/test/kotlin/com/gafner/monet/engine/FakePlatformGateway.kt`
- Create: `src/test/kotlin/com/gafner/monet/gateway/GatewayIconTest.kt` (a `MonetLightTestCase`, like `GatewayQueryTest`)

**Interfaces:**
- Produces: `fun iconExists(reference: String, declaredPlugins: List<String>): Boolean` on `PlatformGateway` — whether the
  IDE's reflective icon lookup resolves `reference` with the core class loader or the class loader of one of
  `declaredPlugins`. Never throws (rethrows only cancellation). Not for paths.
- Fake: `val knownIcons: MutableSet<String> = mutableSetOf("AllIcons.Toolwindows.ToolWindowPalette", "AllIcons.Nodes.Plugin")`,
  `iconExists` = `reference in knownIcons`.

- [ ] **Step 1: Write the failing light test** `GatewayIconTest`:

```kotlin
fun testPlaceholdersExist() {
  assertTrue(gw.iconExists("AllIcons.Toolwindows.ToolWindowPalette", emptyList()))
  assertTrue(gw.iconExists("AllIcons.Nodes.Plugin", emptyList()))
}
fun testShippedToolWindowIconExists() { assertTrue(gw.iconExists("AllIcons.Toolwindows.Changes", emptyList())) }
fun testUnknownIconDoesNotExist() { assertFalse(gw.iconExists("AllIcons.Nope.Nope", emptyList())) }
fun testSiteSuffixIsNotAReference() { assertFalse(gw.iconExists("AllIcons.Toolwindows.Changes@20x20", emptyList())) }
fun testUndeclaredPluginIconClassDoesNotExist() { assertFalse(gw.iconExists("icons.Nope.X", emptyList())) }
fun testNotAReferenceAtAll() { assertFalse(gw.iconExists("Nope", emptyList())); assertFalse(gw.iconExists("", emptyList())) }
```

- [ ] **Step 2: Run, expect FAIL** (no `iconExists`).
  Run: `./gradlew test --no-scan --tests 'com.gafner.monet.gateway.GatewayIconTest'`

- [ ] **Step 3: Implement** in `Platform263Gateway`: the platform's reflective lookup (`IconLoader`'s reflective call in
  263; find the one `ActionManagerImpl` / tool window registration use for `icon` attributes) tried with the core loader
  (`AllIcons::class.java.classLoader`) and then each declared plugin's `pluginClassLoader` (via `PluginManagerCore.getPlugin`),
  true on the first non-null icon. Catch `Exception`/`LinkageError` from the lookup as false; rethrow `CancellationException`
  and `ProcessCanceledException` first. Add the method to `FakePlatformGateway` as above.

- [ ] **Step 4: Run, expect PASS**, then `./gradlew :backend:test --no-scan` (the fake compiles).

- [ ] **Step 5: Commit** `feat: the gateway tells whether an icon reference exists in this IDE`.

---

### Task 3: Apply checks icons on new builds

**Files:**
- Modify: `backend/src/main/kotlin/com/gafner/monet/engine/ApplyPipeline.kt` (`context`, `buildAndSwap`)
- Test: `backend/src/test/kotlin/com/gafner/monet/engine/ApplyPipelineTest.kt`

**Interfaces:**
- Consumes: `DescriptorContext.iconExists` (Task 1), `PlatformGateway.iconExists` and the fake's `knownIcons` (Task 2).
- Produces: `private fun context(id, version, resources: Path? = null)`; with `resources` given, `iconExists` is
  `if ('/' in ref) resourceIcon(resources, ref) else gw.iconExists(ref, plugins)`. `buildAndSwap` passes
  `snapshot.dir.resolve("resources")` only when `rebuilding` is false.
  `resourceIcon`: `ref` without its leading `/`, resolved under `resources` and normalized; true only when it stays inside
  `resources` and is a regular file (links not followed).

- [ ] **Step 1: Write the failing tests** (the source folder gets `resources/icons/x.svg` where a test needs it):

```kotlin
@Test fun unknownIconIsInvalidBeforeCompile() { /* toolWindow icon="AllIcons.Nope.Nope" → INVALID, problem contains "AllIcons.Nope.Nope", compiler never called, gw.swapCalls empty */ }
@Test fun placeholderIconLoads() { /* icon="AllIcons.Toolwindows.ToolWindowPalette" → LOADED */ }
@Test fun ownResourceIconLoads() { /* resources/icons/x.svg + icon="/icons/x.svg" → LOADED */ }
@Test fun missingResourceIconIsInvalid() { /* icon="/icons/none.svg" → INVALID with the refusal text */ }
@Test fun resourcePathCannotLeaveResources() { /* icon="/../plugin.xml" and "/../../x.svg" → INVALID */ }
@Test fun rebuildDoesNotCheckIcons() { /* apply with a known icon, then gw.knownIcons.clear(), rebuild(id, hash) → LOADED */ }
```

- [ ] **Step 2: Run, expect FAIL.** Run: `./gradlew :backend:test --no-scan --tests 'com.gafner.monet.engine.ApplyPipelineTest'`

- [ ] **Step 3: Implement** `context(…, resources)` and `resourceIcon` as in Interfaces; `buildAndSwap` passes the folder for a new Apply.

- [ ] **Step 4: Run, expect PASS**, then the full gate: `./gradlew test :backend:test --no-scan`.

- [ ] **Step 5: Commit** `feat: Apply checks the icons of a new build`.

---

### Task 4: The guidance for Claude

**Files:**
- Create: `claude-plugin/skills/customization-icons/SKILL.md`
- Modify: `claude-plugin/tools.json` (`customization_create` description), `claude-plugin/README.md` ("What it gives Claude")
- Create: `connector/tests/skills.spec.ts`
- Modify: `connector/validate-snapshot.txt` (refresh), `CHANGELOG.md` (`[Unreleased]` → `### Added`), `docs/testing/by-hand-checklist.md`

**Interfaces:**
- Consumes: the placeholders and refusal text (Global Constraints), so the skill's last point matches what Apply says.

- [ ] **Step 1: Write the failing connector test** `skills.spec.ts`:

```ts
test('the icons skill is in the plugin', () => {
  const skill = readFileSync(SKILL, 'utf8')
  assert.match(skill, /^---\nname: customization-icons\ndescription: .+\n---\n/)
  for (const s of ['https://intellij-icons.jetbrains.design/data.json', 'AllIcons.Toolwindows.ToolWindowPalette', 'AllIcons.Nodes.Plugin', '@20x20'])
    assert.ok(skill.includes(s), s)
})
test('the README lists the skill', () => { assert.match(readme, /`customization-icons`/) })
test('customization_create points at the skill, and only there', () => {
  const tools = readJson(TOOLS_JSON).tools
  assert.match(tools.find((t) => t.name === 'customization_create').description, /customization-icons/)
  assert.equal(tools.filter((t) => t.description.includes('customization-icons')).length, 1)
})
```

- [ ] **Step 2: Run, expect FAIL.** Run: `./gradlew connectorTest --no-scan`

- [ ] **Step 3: Write the skill** with the five points of the spec's "Guidance" section, in that order. Its `description`
  says when to use it: whenever a customization gets a tool window, an action, a group or another icon. The data-file search
  is a short `python3 -I` or `jq` filter over a downloaded copy that prints `set`, `name`, `section`, `sizes` and `java` of
  matches, never the whole file. Add the one sentence to `customization_create` (icons come from the IDE's shipped icons;
  see the `customization-icons` skill), a "**The `customization-icons` skill**" bullet to the README, the CHANGELOG line
  `- 🎨 Claude gives tool windows and actions a shipped IntelliJ icon, and Apply refuses an icon the IDE does not have`, and a
  by-hand line: build a tool window with no stated purpose; Claude asks placeholder or job; the tool window shows the chosen icon.

- [ ] **Step 4: Refresh the snapshot and run every connector gate.**
  Run: `claude plugin validate claude-plugin 2>&1 | sed "s#$PWD#<repo>#g" > connector/validate-snapshot.txt`, then
  `claude plugin test claude-plugin` and `./gradlew connectorTest connectorTypecheck checkClaudePluginVersion --no-scan`.
  Expected: all pass; the snapshot still says `Validation passed`.

- [ ] **Step 5: Commit** `feat: a skill that picks shipped IntelliJ icons for customizations`.
