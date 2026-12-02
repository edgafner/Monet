# Monet: fewer IntelliJ internal API usages (cheap + medium)

- **Date:** 2026-11-30. **Status:** approved by Jonathan on 2026-11-30, including dropping the report of errors thrown at IDE
  startup (see "Known trade-offs").
- **Scope picked by Jonathan:** option 2, "cheap plus medium" (about −70 of 193 usages). The remaining ~120 (live install and
  unload, the compile classpath) are a separate discussion and a separate design.

## Why

- JetBrains Marketplace shows Monet 2026.3.1 with "Problems": 193 internal API usages (184 shown, 9 ignored), the same on
  IU-263.8311.100, IU-263.7307.200 and RR-263.7307.349.
- The approval guidelines (v1.3, §2.1.d) list "The Plugin does not violate JetBrains' internal API usage." as a criterion, and
  JetBrains "reserves the right to … withdraw approval". The SDK's Internal API Migration page says to replace them and upload
  a new version.
- Internal API changes without notice. One usage Monet has (`MessagePool.awaitPendingJobs`, `DialogAppender`) is already gone
  in intellij-community `master` (271), so Monet breaks there as it is.

## Goals

1. Remove every internal usage that has a public replacement or a design of Monet's own, guided by what intellij-community's
   own comments say to use instead (the analysis, 2026-11-30, read the 263 sources at tag `idea/263.8311.100`).
2. Keep behaviour identical: every existing test stays green (tier a, tier b, the verifier), and each change gets a test that
   pins the behaviour it must keep.
3. Make the count visible and keep it from growing: a build check fails when the verifier reports more internal usages than
   the recorded baseline.

## Non-goals

- The core usages with no public alternative: `PluginInstaller` (install, uninstall, `installAfterRestart`), `DynamicPlugins`
  (`validateCan*`, `checkCanReconfigureWithoutRestart`, `expectPluginsState`), `loadDescriptor` / `PluginMainDescriptor`,
  `PluginManagerCore.getPlugin` for customizations, `getPluginSet` and the descriptor model behind `compileClasspath`,
  `availablePluginIds` / `availableModuleNames`, `composeClass`, `unstage` (`StartupActionScriptManager` load/save),
  `assignUpdateSource` (`PluginUpdateSourceService`), and the `PluginEnabler` enable/disable workaround in `uninstall`.
  They stay behind the gateway (`Platform263Gateway`, `PlatformUiQuiescer`) and are the subject of the next discussion.
- Any change to what Monet does for the user, the MCP tools, or the Claude plugin.
- Filing YouTrack issues (drafts come with the next discussion; Jonathan posts).

## Anti-goals

- A "fix" that only hides a usage from the verifier (reflection, method handles, string class names standing in for the same
  internal call). Monet already reaches two installer methods through method handles for another reason (no Monet frame on
  the EDT stack, findings §18.23); this work adds none.
- Weaker behaviour passed off as equal: where a replacement covers less (see "Known trade-offs"), the design says so.

## The changes

Line numbers are on `main` at `41781a4`. **G** = `backend/src/main/kotlin/com/gafner/monet/gateway/Platform263Gateway.kt`,
**Q** = `backend/src/main/kotlin/com/gafner/monet/engine/PlatformUiQuiescer.kt`. Counts are the analysis's, per verifier line.

### Cheap

1. **Disabled list.** `isDisabled` (G:135) and every caller use `PluginManagerCore.isDisabled(PluginId)`: public, documented
   "Checks if the plugin with a given id is marked as disabled.", and its body is the same call (`PluginManagerCore.kt:203-207`).
   About −4.
2. **Monet's own path and version** (`ownPluginPath`, `ownVersion`, G:510-513): from Monet's own class loader, cast to the
   public `PluginAwareClassLoader` (the SDK's Internal API Migration page recommends it), reading `pluginDescriptor.pluginPath`
   and `.version`. Light tests do not run Monet in a plugin class loader: the builder picks a test seam (an injected provider
   or a test-only fallback outside the shipped gateway) that adds no internal call to the plugin. About −2.
3. **Extension point info** (G:430-442): keep `dynamic` (see trade-offs), drop `beanOrInterface` and `declaredBy` from
   `ExtensionPointInfo`; only tests read them (`GatewayQueryTest.kt:208`). About −2.
4. **Update source read-back.** `updateSourceOf` (G:523-524) is read only by tests (`GatewayQueryTest.kt:240,249`): it leaves
   the gateway interface and moves into test code. `assignUpdateSource` stays (non-goal). About −7.
5. **The Plugins page check** (Q:220-235): drop `SettingsEditor` and `SettingsNonModalDialog`; decide by the class-name check
   Monet already has (`PLUGINS_UI_PACKAGE`, Q:316) over every showing window, dialog or not. About −6.
6. **The IDE's jar layout** (`BundledLayout`, G:751-772): read `product-info.json` with Monet's own parser instead of
   `IdeProductInfo` and `ProductInfoData.layout` (the `layout` field is `@Internal`, "not used by the launcher"). It lives in
   `<home>/product-info.json`, and under `Resources/` on macOS (`IdeProductInfoImpl.kt:37-56` shows the lookup). Same fields:
   `launch[0].bootClassPathJarNames` and `layout[]` (`name`, `kind`, `classPath`). About −17.
7. **Pending startup actions** (`pendingStartupActions`, G:588-599): replaced by a check Monet owns. `stagedByUs()` is in
   memory only (lost when Monet itself reloads) and `PluginInstaller.installAfterRestart` never sets
   `InstalledPluginsState.isRestartRequired`, so neither covers a customization staged by an earlier Monet instance. `preflight`
   refuses when the applied store has any persisted pending mark (`AppliedStore.pending()`), when this gateway staged anything,
   and when `isRestartRequired`. What is lost: noticing *another* plugin's pending startup commands that did not set the flag;
   accepted (it only makes Monet load live where the IDE would also load live). A test pins "staged by an earlier instance →
   RestartNeeded". *(Builder check, my call.)* About −2.
8. **Kotlin-generated listener stubs:** all 17 experimental and 4 deprecated usages come from Kotlin's generated
   `DynamicPluginListener` default-method bridges in classes that do not override them (`OwnPluginLoadedListener.kt:11`,
   `CustomizationEngine.kt:147`). Try the compiler's JVM default-method mode for the `backend` module; keep it only if the
   verifier stops reporting them and nothing else changes. Not counted in the 70.

### Medium

9. **Errors without the IDE's error pool.** `errorsOf` and `settledErrorsOf` (G:444-479) stop reading `MessagePool`,
   `AbstractMessage` and `DialogAppender` (`MessagePool.kt:21-26`: "shouldn't be accessed from plugins … For receiving
   reports, register own ErrorReportSubmitter"). Instead the engine's existing root-logger handler (`CustomizationLogTap`)
   also attributes a record that carries a throwable to a customization through the public
   `PluginUtil.getInstance().findPluginId(throwable)`, which is what `errorsOf` uses today on the pool's messages. Only
   strings are kept, as the tap already does. `settledErrorsOf` keeps its marker wait (`logQueueDrained`, G:485-508, public
   JUL only) and then reads the tap; the `DialogAppender` / `MessagePool` waits go. About −13.
   - **What counts as a load error** *(builder check, my call)*: the same set the pool held, error-level records only, attributed
     through `findPluginId(throwable)`. Those, and only those, make `settledErrorsOf` report a failed load (`ApplyPipeline`
     rolls back on any, `ApplyPipeline.kt:395-396`). Records matched by logger name (every level) keep feeding only
     `engine.errors` (the `errors` tool), as today. The tap therefore keeps the two kinds apart. In light tests the platform's
     `TestLogger.error` reaches JUL at INFO, so "error level" is decided by what the IDE's logger marks as an error, not by
     `Level.SEVERE` alone; the builder pins how, with a test in each tier.
10. **"Loaded" by id.** Where the descriptor is only used to ask "is it loaded", use the public
    `PluginManagerCore.isLoaded(PluginId)` (`PluginManagerCore.kt:180-184`). The case "loaded but disabled on disk" must keep
    its current answer: a test pins it before the change. About −5.
11. **Unique jar names, no zip-cache surgery.** Each build is installed under a name of its own,
    `monet-<hash12>-<build>.jar` (`<build>`: a short, stable part of the build's content hash, so re-applying the same build
    gives the same name and the same bytes). The IDE's class-loader zip cache keys by path, so a new build is never handed an
    old build's cached jar, and `evictFromClassLoaderPool`, `dropFromClassLoaderPool`, `poolMapField` and the reflection into
    `ZipFilePoolImpl.pool` (G:79-116, 633-645) are deleted. Every place that finds a customization's jar by name follows:
    `installAndLoad`'s name check, `installedJar`, `installedCustomizations`, `deleteUnloadedJar`, `unstage`'s matching, the
    startup check, and the light test that pins the pool's shape. At most one `monet-<hash12>-*.jar` per customization is in
    the plugins folder after any apply, uninstall or startup check. About −3, plus the reflection the verifier cannot see.
12. **Extensions after load, from Monet's own descriptor.** `PluginInfo.extensionNames` (G:670-677, read by
    `ApplyPipeline.verify`, `ApplyPipeline.kt:549-552`) comes from the `plugin.xml` inside the installed jar, which Monet
    generated, instead of `IdeaPluginDescriptorImpl.extensions`. To keep `verify` meaningful (that the IDE really registered
    them) **without creating any extension instance** *(builder check, my call)*: `getExtensionList()` would construct every
    extension on the point, other plugins' too, outside the load-error window. Instead, before the install, a public
    `ExtensionPoint.addChangeListener` goes on each declared point (application- or project-level, as `extensionPoint` finds
    it); `verify` requires that every declared point changed during the load, and the listeners are removed in a `finally`.
    About −2.

### The guard

13. **A baseline check.** A Gradle task (part of `check` after `verifyPlugin`, or run by `build.yml`'s verifier job) counts the
    lines of `internal-api-usages.txt` for the `platformVersion` IDE and fails when the count exceeds the number recorded in
    the repo (one value, updated by hand in the same commit that lowers it). The new baseline is whatever this work reaches.

## Known trade-offs (decided here)

- **`ExtensionPoint.isDynamic` stays (1–2 usages).** `ApplyPipeline.checkInThisIde` (`ApplyPipeline.kt:280-294`) uses it to
  refuse, before compiling, a customization on an extension point that cannot load live, with a clear message. Dropping it
  would move that refusal after a full compile, to the (also internal) `DynamicPlugins` check. Kept; revisited with the core.
- **Unique jar names leave the old build's jar mapped** in the IDE's zip cache until the restart (the cache has no public
  "forget"): small (a customization jar is kilobytes) and bounded by how often a user re-applies in one session.
- **Errors at IDE startup are no longer reported** *(builder check, my call; confirmed by Jonathan 2026-11-30)*. The error pool keeps what a
  customization threw while the IDE loaded it at startup, and the `errors` tool reports it today (`since` is the record's
  `lastLoadedAt`, set only by a live apply, ApplyPipeline.kt:417). The tap starts with the engine, after those loads, so after
  a restart the `errors` tool shows only what happened since. Accepted: the startup check already rebuilds and reloads
  customizations that fail at startup, and a live apply reports its own load errors. A test pins the new behaviour. If this
  must be kept, the tap moves out of the engine into an application listener of Monet's own descriptor (still public API,
  more work).

## Constraints

- Platform: 263 (`since-build` 263, `until-build` 263.*); `main` targets 263.8311.100 today, PR #2 moves it to `2026.3`
  (263.7307.200). Every change must work on both; the verifier runs on both plus RustRover 263.7307.349.
- The family's rules: `--no-scan` on every Gradle call; never catch `CancellationException` / `ProcessCanceledException`
  without rethrowing; no `GlobalScope`; nothing pins Monet's class loader after its own unload (the tool-window and EDT-stack
  findings, §18.21-23, and the existing leak tests stay green).
- Tests: tier a (`verifyTestCounts -Ptier=a`) and tier b (`-Ptier=b`) minimums in `docs/testing/test-counts.properties` may go
  up, never down without a ruling. Light tests run with `runInDispatchThread() = false`.

## Approaches considered

1. **Cheap only** (about −45): small, low risk; leaves the `MessagePool` break on 271 and the zip-cache reflection.
2. **Cheap plus medium** (about −70) — **picked by Jonathan.** Also removes what 271 already breaks and the reflection.
3. **Option 2 plus rebuilding `compileClasspath` on `PluginDetailsService`:** that API has no jars, aliases or module-level
   dependencies in 263, so customizations could fail to compile; another −40 to −60 for a high risk. Deferred to the core
   discussion.

## Left to the builder

- Task order and boundaries; the exact Gradle wiring of the baseline check; the light-test seam for change 2; the exact
  `<build>` part of the jar name and how the startup check migrates a customization installed under the old name
  (`monet-<hash12>.jar`, from 2026.3.1).
- Verification at the end: tier a, tier b on macOS, `verifyPlugin` on the three IDEs, and the new internal-usage count.

## Ships in

The next Marketplace version (2026.3.2, with PR #2's 2026.3 target, PR #12's logo and PR #13's dependencies). The version
bump and changelog line are a separate, small change.

## Result

Built on `feature/internal-api-reduction` (2026-11-30). Counts are the verifier's, the same on all three IDEs:

| | internal | experimental | deprecated |
|---|---|---|---|
| Before (IU-263.7307.200, IU-263.8311.100, RR-263.7307.349) | 193 | 17 | 4 |
| After (same three) | 127 | 1 | 0 |

- **Landed:** all 13 items. 1 to 7 (disabled list, own path and version, extension point info, update source read-back, the
  Plugins page check, the IDE's jar layout, pending startup actions), 8 (the JVM default-method mode: experimental 17 to 1,
  deprecated 4 to 0), 9 (errors from the log tap), 10 ("loaded" by id), 11 (unique jar names), 12 (extensions after load by change
  listeners) and 13 (`checkInternalApiBaseline`, now at 127).
- **Gates:** tier a 128 / 253 / 17 tests (after the final review fixes); tier b `uiTest` 12 (1 allowed skip) and `uiTestRustRover` 1; the minimums in
  `docs/testing/test-counts.properties` are raised to match.
- **Rulings that shaped it:**
  - Item 9: the error level is `Level.SEVERE`. The tap never throws: a `RuntimeException` or a `LinkageError` while it reads a
    record falls back to the class name. `ThrowingLoadTest` is the tier b pin.
  - Item 11: live installs are named `monet-<hash12>-<sha12>.jar`. Restart-staged installs keep `monet-<hash12>.jar`, which
    stays valid, so there is no migration.
  - Item 12: `PluginInfo.extensionNames` was removed in favour of the change-listener watch.
  - Item 8: the JVM default mode was kept.
  - Item 5: the Plugins-page probe walks every showing window, so the Welcome screen's Plugins tab also blocks an apply
    (deliberate).
  - Item 7: a pending mark counts only when it was written in this IDE process (its file is not older than the JVM's start,
    compared by the whole second). A mark of an earlier IDE session has no pending command left (that restart ran the startup
    script), so the startup check installs its build live; a Monet self-reload keeps the JVM, so its marks still count.
- **What remains (127, the next discussion):** the non-goals above. The installer and the dynamic-plugin checks
  (`PluginInstaller`, `DynamicPlugins`, `PluginEnabler`), the descriptor model (`loadDescriptor`, `PluginMainDescriptor`,
  `ContentModuleDescriptor`, `PluginSet`, `PluginModuleId`, `ModuleDependencies`) mostly behind `compileClasspath`, the startup
  action script (`StartupActionScriptManager`), `PluginUpdateSourceService`, and the one kept `ExtensionPoint.isDynamic`.
