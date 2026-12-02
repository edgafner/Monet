# Fewer IntelliJ internal API usages (cheap + medium) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Cut Monet's internal API usages from 193 to about 123 without changing what Monet does, and fail the build if the count ever grows again.

**Architecture:** Every change stays inside the two classes that already hold the internal calls (`Platform263Gateway`, `PlatformUiQuiescer`) and their callers in the engine. Each internal read is swapped for a public call or for data Monet owns: its own class loader, its own `product-info.json` parser, its own pending marks, its own log tap, its own jar names and its own extension-point listeners. A Gradle check pins the verifier's count.

**Tech Stack:** Kotlin 2.x, IntelliJ Platform 263 (2026.3), IntelliJ Platform Gradle Plugin (`verifyPlugin`), kotlinx.serialization, JUL.

**Spec:** `docs/superpowers/specs/2026-11-30-internal-api-reduction-design.md` (approved 2026-11-30). Item numbers below (#1 to #13) are the spec's.

## Global Constraints

- Branch `feature/internal-api-reduction` (local; based on `main` at `41781a4`). Never detach HEAD. Never push without Jonathan's go-ahead.
- `--no-scan` on every Gradle call. Never put the path component `ide-tests` on a command line.
- Never install into, restart or kill the running IntelliJ IDEA (other sessions share it). Tier b launches its own IDEs through Starter.
- Never catch `CancellationException` or `ProcessCanceledException` without rethrowing. No `GlobalScope`.
- Anti-goal: no "fix" that hides a usage from the verifier (reflection, method handles, string class names standing in for the same internal call).
- Behaviour stays identical, except for the spec's three accepted trade-offs:
  - another plugin's pending startup command no longer blocks a live apply;
  - errors thrown at IDE startup are no longer reported;
  - the old build's jar stays mapped in the zip cache until restart.
- Nothing may pin Monet's class loader after its own unload. The leak tests (tier a, and tier b's `OwnUnloadTest` and `ToolWindowLeakTest`) stay green.
- Gates:
  - tier a: `./gradlew verifyTestCounts -Ptier=a --no-scan`.
  - tier b: `./gradlew verifyTestCounts -Ptier=b --no-scan`.
  - verifier: `./gradlew checkInternalApiBaseline --no-scan`, from Task 1 on. It runs `verifyPlugin` on IU platformVersion, IU 2026.3 and RR 263.7307.349.
- `docs/testing/test-counts.properties` minimums may go up, never down without a ledgered ruling.
- Light tests (`src/test`) extend `MonetLightTestCase` (JUnit 3 style `fun testX()`, `run { }` for suspend code). Backend unit tests (`backend/src/test`) have no IDE application.
- Commit trailers: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and `Claude-Session: https://claude.ai/code/session_01L4jyYKwVrWXzFBnhPwJyZM`.

## Review Focus

1. **A customization installed under the old name `monet-<hash12>.jar`.** Version 2026.3.1 installed under this name, and so does every restart-staged install. Monet must still find, replace, unstage and delete it. Pinned in Task 8 by `testLegacyNamedJarIsStillHandled`.
2. **Two jars of one customization in the plugins folder.** The IDE would then see a duplicate plugin id at the next start. After any live install or disabled copy, exactly one `monet-<hash12>*.jar` remains. Pinned in Task 8 by `testReplacedBuildGetsANewNameAndOnlyOneJarStays` and `testDisabledCopyReplacesAnEarlierJar`.
3. **A pending mark that has gone.** Preflight must read the marks live on every call, so a cleared mark never keeps live applies blocked. Pinned in Task 6 by `testPreflightClearOnceThePendingMarkIsGone`.
4. **A load error attributed at log time.** The error is attributed when the IDE logs it, while the build is still loaded, not when someone asks later. Pinned in Task 7 by the light test `testErrorsAttributedToPlugin`, with a real customization class loader.
5. **Watch listeners left on the IDE's extension points.** This can happen after a failed or cancelled install. Left there, the listeners would pin Monet's loader. Pinned in Task 9 by `testWatchIsClosedWhenTheInstallThrows` (ApplyPipelineTest) and `testClosedWatchStopsListening` (light).

---

### Task 1: The internal-usage baseline check (#13)

**Files:**
- Modify: `gradle.properties` (add `internalApiBaseline`)
- Modify: `build.gradle.kts` (new task, next to `verifyTestCounts`)
- Modify: `.github/workflows/build.yml:152` (verify job)

**Interfaces:**
- Produces: the Gradle task `checkInternalApiBaseline` (depends on `verifyPlugin`) and the property `internalApiBaseline`.

- [ ] **Step 1: Add the property.** In `gradle.properties`, add `internalApiBaseline=193`, with the comment `# Most internal API usages the verifier may report for any IDE (checkInternalApiBaseline). Lower it in the commit that removes usages; never raise it.`
- [ ] **Step 2: Register `checkInternalApiBaseline` in `build.gradle.kts`.**
  - It has `dependsOn("verifyPlugin")`.
  - It reads every `build/reports/pluginVerifier/*/plugins/com.gafner.monet/<pluginVersion>/internal-api-usages.txt` and counts the non-blank lines.
  - It prints `checkInternalApiBaseline <IDE dir>: <count>` for each IDE.
  - It fails when no report is found (`run verifyPlugin first`), or when any count exceeds `internalApiBaseline`. The failure message names each IDE over the limit with its count.
  - Providers are resolved at configuration time, as `verifyTestCounts` does, so the task stays configuration-cache safe.
- [ ] **Step 3: Watch it fail.** Set the property to `192` temporarily.
  - Run: `./gradlew checkInternalApiBaseline --no-scan`
  - Expected: FAIL, naming the 3 IDE folders at 193.
- [ ] **Step 4: Watch it pass.** Put `193` back.
  - Run: `./gradlew checkInternalApiBaseline --no-scan`
  - Expected: PASS, printing 193 for each of the 3 IDEs.
- [ ] **Step 5: Change the CI step.** In `build.yml`'s verify job, replace `./gradlew verifyPlugin --no-scan` with `./gradlew checkInternalApiBaseline --no-scan`. Update the header comment line that names `verifyPlugin`.
- [ ] **Step 6: Commit.**
  - Command: `git add gradle.properties build.gradle.kts .github/workflows/build.yml && git commit -m "build: fail when the verifier reports more internal API usages than the baseline"`

### Task 2: Public plugin-state queries; trimmed gateway types (#1, #3, #4, #10)

**Files:**
- Modify: `backend/src/main/kotlin/com/gafner/monet/gateway/Platform263Gateway.kt`, at:
  - `isDisabled` (:135);
  - `inPluginSetNotLoaded` (:142);
  - `uninstall` (:173, :182);
  - `extensionPoint` (:430-442);
  - `updateSourceOf` (:523-524);
  - `isLoadedAtAll` (:647-648);
  - `loadedDescriptor` (:650-653).
- Modify: `backend/src/main/kotlin/com/gafner/monet/gateway/PlatformGateway.kt`: remove `updateSourceOf`, trim `ExtensionPointInfo`, update the class KDoc.
- Modify: `backend/src/test/kotlin/com/gafner/monet/engine/FakePlatformGateway.kt`: remove `updateSourceOf`, and update `ExtensionPointInfo` constructions.
- Test: `src/test/kotlin/com/gafner/monet/gateway/GatewayInstallTest.kt`, `GatewayQueryTest.kt`

**Interfaces:**
- Produces: `data class ExtensionPointInfo(val name: String, val dynamic: Boolean)`. `PlatformGateway` has no `updateSourceOf`.

- [ ] **Step 1: Pin "loaded but disabled on disk" before changing anything.** Add `GatewayInstallTest.testLoadedButDisabledOnDiskStillCountsAsLoaded`:
  1. `installAndLoad(v1)` returns `Loaded`.
  2. Disable the id with `PluginEnabler.HEADLESS.disableById(setOf(PluginId.getId(ID)))`.
  3. Assert:
     - `gw.isDisabled(ID)`;
     - `gw.loaded(ID) == null`;
     - `gw.installAndLoad(v2) == InstallResult.NeedsRestart("an older version is still loaded")`;
     - `!gw.deleteUnloadedJar(ID)`;
     - `gw.installedJar(ID) != null`.
  4. Re-enable the id in `finally`.
- [ ] **Step 2: Run the pin.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.GatewayInstallTest' --no-scan`
  - Expected: PASS. This is a characterization pin on today's code; it must stay green after Step 3.
- [ ] **Step 3: Swap in the public calls.**
  - `isDisabled` becomes `PluginManagerCore.isDisabled(PluginId.getId(pluginId))`.
  - Every `PluginManagerCore.isLoaded(descriptor)` becomes `PluginManagerCore.isLoaded(PluginId.getId(pluginId))`: in `inPluginSetNotLoaded`, `uninstall` (both places), `isLoadedAtAll` and `loadedDescriptor`.
  - `isLoadedAtAll` no longer reads the descriptor at all.
- [ ] **Step 4: Trim `ExtensionPointInfo`** to `(name, dynamic)`, drop the `ExtensionPointImpl` import, and update its KDoc. In `GatewayQueryTest.testExtensionPointDynamicFlag`, delete the `beanOrInterface` assertion.
- [ ] **Step 5: Move `updateSourceOf` into the tests.** Delete it from the interface, from `Platform263Gateway` and from the fake. Add a private helper `updateSourceOf(pluginId: String): String?` in `GatewayQueryTest`, reading `PluginUpdateSourceService.getInstance().getPluginUpdateSourceId(PluginId.getId(pluginId))?.presentableName`, and use it at :240 and :249.
- [ ] **Step 6: Run the tests.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.*' :backend:test --no-scan`
  - Expected: PASS.
- [ ] **Step 7: Commit.**
  - Command: `git commit -am "refactor(gateway): public disabled/loaded checks; drop unused extension-point and update-source reads"`

### Task 3: Monet's own path and version from its class loader (#2)

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/gateway/OwnPlugin.kt`
- Modify: `Platform263Gateway.kt:510-513`
- Modify: `src/test/kotlin/com/gafner/monet/testing/MonetLightTestCase.kt` (setUp and tearDown)
- Test: `backend/src/test/kotlin/com/gafner/monet/gateway/OwnPluginTest.kt` (new), plus the existing `ToolHandlersTest` version assertion (:241)

**Interfaces:**
- Produces:
  - `object OwnPlugin { fun descriptor(): PluginDescriptor?; @TestOnly fun setForTests(descriptor: PluginDescriptor?) }`.
  - `descriptor()` returns the test override when one is set. Otherwise it returns `(OwnPlugin::class.java.classLoader as? PluginAwareClassLoader)?.pluginDescriptor`.

- [ ] **Step 1: Write the failing unit tests** in `OwnPluginTest`, with a `@AfterTest` that calls `setForTests(null)`:
  - `testNoDescriptorOutsideAPluginClassLoader`: `assertNull(OwnPlugin.descriptor())`.
  - `testOverrideWins`: create a `java.lang.reflect.Proxy` of `PluginDescriptor` whose `getVersion` returns `"9.9"`, pass it to `setForTests`, then assert `OwnPlugin.descriptor()?.version == "9.9"`.
- [ ] **Step 2: Run them.**
  - Run: `./gradlew :backend:test --tests '*OwnPluginTest' --no-scan`
  - Expected: FAIL to compile (`OwnPlugin` unresolved).
- [ ] **Step 3: Implement `OwnPlugin`**, holding the override in a `@Volatile` field. Then change the gateway:
  - `ownPluginPath()` becomes `checkNotNull(OwnPlugin.descriptor()) { "our own plugin's descriptor is not known (not loaded by a plugin class loader)" }.pluginPath`.
  - `ownVersion()` becomes `OwnPlugin.descriptor()?.version ?: "unknown"`.
- [ ] **Step 4: Wire the test override.** In `MonetLightTestCase.setUp`, call `OwnPlugin.setForTests(PluginManagerCore.getPlugin(PluginId.getId("com.gafner.monet")))`. In tearDown, call `setForTests(null)` as its own `failures.step`. Test code may use internal API.
  - Any light test that reaches `ownVersion`/`ownPluginPath` without extending `MonetLightTestCase` gets the same two lines. Find them with `grep -rL MonetLightTestCase src/test --include=*Test.kt`.
- [ ] **Step 5: Run the tests.**
  - Run: `./gradlew :backend:test --tests '*OwnPluginTest' --no-scan && ./gradlew test --tests 'com.gafner.monet.tools.*' --tests 'com.gafner.monet.compiler.*' --no-scan`
  - Expected: PASS. `ToolHandlersTest:241` still sees the plugin set's version, and the compiler tests still locate `compiler/`.
- [ ] **Step 6: Commit.**
  - Command: `git add -A backend/src src/test && git commit -m "refactor(gateway): own path and version from our plugin class loader"`

### Task 4: The IDE's jar layout from Monet's own `product-info.json` parser (#6)

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/gateway/BundledLayout.kt`. It moves the private class out of `Platform263Gateway.kt:747-772` and makes it public.
- Modify: `Platform263Gateway.kt`: drop the `IdeProductInfo` and `ProductInfoLayoutItemKind` imports.
- Test: `backend/src/test/kotlin/com/gafner/monet/gateway/BundledLayoutTest.kt` (new), and `GatewayQueryTest.testBundledLayoutMatchesTheIdesOwnReading` (new)

**Interfaces:**
- Produces: `class BundledLayout(val coreJars: List<Path>, val pluginJars: Map<String, List<Path>>, val moduleJars: Map<String, List<Path>>)`, with these companion functions:
  - `read(home: Path = Path.of(PathManager.getHomePath())): BundledLayout`;
  - `parse(json: String, home: Path): BundledLayout`;
  - `productInfoFile(home: Path): Path?`.

- [ ] **Step 1: Write the failing unit tests.** All use a fixture string. `home` is a temp directory.
  - `testParsesCoreJarsFromTheFirstLaunch`:
    - Fixture: `launch: [{bootClassPathJarNames: ["a.jar","b.jar"]}, {bootClassPathJarNames: ["z.jar"]}]`.
    - Expected: `coreJars == [home/lib/a.jar, home/lib/b.jar]`.
  - `testParsesPluginAndModuleLayout`:
    - Fixture: `layout` items with kind `plugin` (`com.x`, classPath `plugins/x/lib/x.jar`), `moduleV2` (`intellij.y`), `productModuleV2` (`intellij.z`), `pluginAlias` (`com.alias`), an unknown kind `"futureKind"`, and a `plugin` with an empty `classPath`.
    - Expected: `pluginJars == {com.x: [home/plugins/x/lib/x.jar]}`, and `moduleJars` holds exactly `intellij.y` and `intellij.z`.
  - `testIgnoresUnknownFields`: the fixture has extra top-level and per-item keys.
  - `testFindsProductInfoAtHomeOrUnderResources`:
    - `home/product-info.json` is found;
    - with only `home/Resources/product-info.json` (macOS `Contents`), that file is found;
    - with neither, the result is null.
  - `testReadFailsClearlyWithoutProductInfo`: `read(emptyHome)` throws `IllegalStateException`, whose message contains `product-info.json`.
- [ ] **Step 2: Run them.**
  - Run: `./gradlew :backend:test --tests '*BundledLayoutTest' --no-scan`
  - Expected: FAIL to compile.
- [ ] **Step 3: Implement the parser** with `@Serializable` private DTOs and `Json { ignoreUnknownKeys = true }`.
  - `kind` stays a `String`: `plugin` goes to plugins, `moduleV2`/`productModuleV2` go to modules, anything else is ignored.
  - Classpath entries resolve against `home`; boot jar names against `home/lib`.
  - The lookup order mirrors `IdeProductInfoImpl`: `home/product-info.json`, then `home/Resources/product-info.json`.
  - `compileClasspath` calls `BundledLayout.read()` as before.
- [ ] **Step 4: Write the parity light test.** `GatewayQueryTest.testBundledLayoutMatchesTheIdesOwnReading` builds the expected maps from `IdeProductInfo.getInstance().currentProductInfo`, the way the deleted code did (test code may use internal API). It asserts `BundledLayout.read()` has equal `coreJars`, `pluginJars` and `moduleJars`.
- [ ] **Step 5: Run the tests.**
  - Run: `./gradlew :backend:test --tests '*BundledLayoutTest' --no-scan && ./gradlew test --tests 'com.gafner.monet.gateway.GatewayQueryTest' --no-scan`
  - Expected: PASS, including the three existing `testClasspath*` tests.
- [ ] **Step 6: Commit.**
  - Command: `git add -A backend/src src/test && git commit -m "refactor(gateway): read product-info.json ourselves for the compile classpath"`

### Task 5: The Plugins page check by class name only (#5)

**Files:**
- Modify: `backend/src/main/kotlin/com/gafner/monet/engine/PlatformUiQuiescer.kt:218-236` and its imports (`SettingsEditor`, `SettingsNonModalDialog`, `PluginManagerConfigurable`).
- Test: tier b `src/uiTest/kotlin/com/gafner/monet/ui/OpenDialogsTest.kt` (`openDialogsBlockApply` covers both a modal Settings dialog and a non-modal Settings window on the Plugins page). Light tests are headless and cannot show windows (`PlatformUiQuiescerTest` KDoc).

- [ ] **Step 1: Run the pinning test on today's code.**
  - Run: `./gradlew uiTest --tests 'com.gafner.monet.ui.OpenDialogsTest' --no-scan`
  - Expected: PASS. It is the same probe the test bridge already uses (`MonetTestBridge.pluginsPageShowing`, which matches by class name over all windows).
- [ ] **Step 2: Rewrite `pluginsPageTitle()`.** It visits every showing `Window`, not only dialogs and settings windows. A window shows the Plugins page when `walk` meets a showing component whose class name starts with `PLUGINS_UI_PACKAGE`. Remove the `SettingsEditor` clause and the three imports.
- [ ] **Step 3: Run the test again.**
  - Run: `./gradlew uiTest --tests 'com.gafner.monet.ui.OpenDialogsTest' --no-scan && ./gradlew test --tests 'com.gafner.monet.engine.PlatformUiQuiescerTest' --no-scan`
  - Expected: PASS. The non-modal case's message still names the Plugins page.
- [ ] **Step 4: Commit.**
  - Command: `git commit -am "refactor(ui-quiescer): find the Plugins page by its UI classes only"`

### Task 6: "Restart already pending" from Monet's own marks (#7)

**Files:**
- Modify: `Platform263Gateway.kt`: the constructor, `preflight` (:323-331), and the deletion of `pendingStartupActions` (:588-599).
- Modify: `PlatformGateway.kt`: the `preflight` KDoc.
- Modify: `backend/src/main/kotlin/com/gafner/monet/engine/CustomizationEngine.kt:99` (gateway construction).
- Test: `src/test/kotlin/com/gafner/monet/gateway/GatewayQueryTest.kt`

**Interfaces:**
- Produces: `class Platform263Gateway(errors: LoadErrorSource = LoadErrorSource.NONE, private val pendingRestart: () -> List<String> = { emptyList() })`. In this task, add only `pendingRestart` (Task 7 adds `errors` in front of it).
  - `pendingRestart` returns the customization plugin ids that the applied store marks as waiting for a restart.

- [ ] **Step 1: Write the failing tests.**
  - `testPreflightRestartWhenAnEarlierInstanceStaged`: a gateway `Platform263Gateway(pendingRestart = { listOf(OTHER) })`, with nothing staged in this instance. Assert that `preflight(v1, null)` is `RestartNeeded` with `otherPlugins == listOf(OTHER)`.
  - `testPreflightClearOnceThePendingMarkIsGone`: one gateway over a mutable list. Holding `OTHER`, preflight returns `RestartNeeded`; after the list is cleared, the same gateway returns `Clear`.
  - Replace `testPreflightRestartWhenAnyoneStagedAnInstall` with `testAnotherPluginsStagedInstallDoesNotBlock`: the same setup (installAfterRestart of `other`, not through the gateway), but the assertion is `assertEquals(Preflight.Clear, gw.preflight(v1, null))`. This pins the accepted trade-off, so add a comment naming the spec item.
- [ ] **Step 2: Run them.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.GatewayQueryTest' --no-scan`
  - Expected: FAIL, both to compile and on the changed expectation.
- [ ] **Step 3: Rewrite the quick checks in `preflight`.**
  - Compute `val waiting = (stagedByUs() + pendingRestart()).distinct()`.
  - If `waiting` is not empty, return `RestartNeeded(waiting, "customizations are already waiting for the next restart: ${waiting.joinToString()}")`.
  - Then check `isRestartRequired` as today.
  - Delete `pendingStartupActions` and its `IOException` import if it is unused.
  - In the engine, construct the gateway with `pendingRestart = { AppliedStore(paths).pending().map { it.first.pluginId } }`, building the store the same way `CustomizationEngine.kt:185` does.
- [ ] **Step 4: Run the tests.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.GatewayQueryTest' --tests 'com.gafner.monet.engine.EngineEndToEndTest' --no-scan && ./gradlew :backend:test --no-scan`
  - Expected: PASS.
- [ ] **Step 5: Commit.**
  - Command: `git commit -am "refactor(gateway): pre-flight reads our own pending marks, not the IDE's startup script"`

### Task 7: Load errors from Monet's log tap, not the IDE's error pool (#9)

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/gateway/LoadErrorSource.kt`
- Modify: `backend/src/main/kotlin/com/gafner/monet/engine/CustomizationLogTap.kt`
- Modify: `Platform263Gateway.kt`, at:
  - `errorsOf` / `settledErrorsOf` (:444-479);
  - the `DialogAppender` / `MessagePool` imports;
  - the constructor.
- Modify: `PlatformGateway.kt`: the `errorsOf` / `settledErrorsOf` KDoc.
- Modify: `CustomizationEngine.kt`: declare `tap` before `gw` (:99-104), and update `errors()` (:220-231), including its KDoc.
- Test:
  - `backend/src/test/kotlin/com/gafner/monet/engine/ErrorsAndLogTapTest.kt`;
  - `src/test/kotlin/com/gafner/monet/gateway/GatewayQueryTest.kt` (:216-234);
  - `src/test/kotlin/com/gafner/monet/engine/EngineEndToEndTest.kt` (:170-176, :485).

**Interfaces:**
- Produces:
  - `fun interface LoadErrorSource { fun loadErrorsOf(pluginId: String, sinceMillis: Long): List<AttributedError>; companion object { val NONE: LoadErrorSource } }`.
  - `class CustomizationLogTap(private val findPluginId: (Throwable) -> String? = { PluginUtil.getInstance().findPluginId(it)?.idString }) : Handler(), LoadErrorSource`.
  - `Platform263Gateway(errors: LoadErrorSource = LoadErrorSource.NONE, pendingRestart: …)`.
- Rule (spec #9; ledger it): a record is a load error when `record.level.intValue() >= Level.SEVERE.intValue()`, it has a `thrown`, and `findPluginId(thrown)` starts with `CustomizationId.PLUGIN_ID_PREFIX`.
  - Such records are kept per plugin id: at most `KEEP`, strings only, cut at `MAX_TEXT`. The message is the record's (formatted), else the throwable's message, else its class name.
  - They are kept whether or not owners or a job exist.
  - Logger-name matching (`recordsOf`) is unchanged and never feeds `loadErrorsOf`.
  - The attribution runs under the `looking` guard. A `findPluginId` that throws a `RuntimeException` means "no", except `ProcessCanceledException` and `CancellationException`, which are rethrown (as `definedBy` does).

- [ ] **Step 1: Write the failing unit tests** in `ErrorsAndLogTapTest`. Each builds the tap with a fake finder.
  - `testSevereRecordWithThrowableIsALoadErrorOfItsPlugin`: no owners, no job. Publish `LogRecord(SEVERE, "boom")` whose thrown is attributed to `com.gafner.monet.c.aaaaaaaaaaaa`. Then `loadErrorsOf(thatId, 0)` returns one entry, its message is `"boom"`, and its stack contains the throwable's class name.
  - `testWarningIsNotALoadError`: a `WARNING` record with a thrown leaves `loadErrorsOf` empty.
  - `testNonCustomizationOrUnknownPluginIsIgnored`: the finder returns `"com.intellij"`, then `null`. Both leave it empty.
  - `testFinderThatThrowsIsANo`: the finder throws `IllegalStateException`. `publish` does not throw, and nothing is kept.
  - `testSinceFiltersLoadErrors`: `loadErrorsOf(id, record time + 1)` is empty.
  - `testLoadErrorsStayApartFromLoggerNameRecords`: a SEVERE record from a logger name the owner's loader defines appears in `recordsOf`, and not in `loadErrorsOf` unless the finder attributes its thrown.
  - `testRecordsLoggedBeforeInstallAreNotReported`: log a SEVERE record on the root JUL logger, then `install()` a new tap. `loadErrorsOf` is empty. This pins the accepted loss of startup errors.
- [ ] **Step 2: Run them.**
  - Run: `./gradlew :backend:test --tests '*ErrorsAndLogTapTest' --no-scan`
  - Expected: FAIL to compile.
- [ ] **Step 3: Implement `LoadErrorSource` and the tap changes.**
  - The tap keeps its load errors in `ConcurrentHashMap<String, ArrayDeque<AttributedError>>`.
  - `uninstall()` clears them. `setOwners` keeps only the ids in `known`, by plugin id.
- [ ] **Step 4: Run the tap tests.**
  - Run: `./gradlew :backend:test --tests '*ErrorsAndLogTapTest' --no-scan`
  - Expected: PASS.
- [ ] **Step 5: Rewrite the light test first.** `GatewayQueryTest.testErrorsAttributedToPlugin`:
  1. Create `val tap = CustomizationLogTap().also { it.install() }` and `val gw = Platform263Gateway(errors = tap)`.
  2. Install `v1`. The throwable `t` comes from `t.V.boom()`, as today.
  3. Log `java.util.logging.Logger.getLogger("").log(LogRecord(Level.SEVERE, "boom").apply { thrown = t })`.
  4. Keep the three existing assertions (one for ID, none for OTHER, none for a future `since`).
  5. Call `tap.uninstall()` in `finally`. Drop the `MessagePool` imports.
- [ ] **Step 6: Run it.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.GatewayQueryTest' --no-scan`
  - Expected: FAIL to compile (no `errors` parameter yet).
- [ ] **Step 7: Change the gateway.**
  - `errorsOf` returns `errors.loadErrorsOf(pluginId, since.toEpochMilli())`.
  - `settledErrorsOf` keeps the EDT flush and `logQueueDrained()`, drops the `DialogAppender` and `MessagePool` waits, then reads `errorsOf`. The polling fallback stays.
  - Update the KDoc of the settle path: the tap publishes on the log thread, so once the marker is seen, every earlier record is in the tap.
  - In the engine, construct `Platform263Gateway(errors = tap, pendingRestart = …)` with `tap` declared first. Rename `fromPool` to `fromLoads` in `errors()`, and note in the KDoc that errors from before the engine started are not reported.
  - `EngineEndToEndTest` :170-176 and :485: replace `MessagePool.addErrorMessage` / `clearErrors` with a SEVERE `LogRecord` (thrown = the same throwable) logged on the root JUL logger, which reaches the engine's tap.
- [ ] **Step 8: Run the tests.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.GatewayQueryTest' --tests 'com.gafner.monet.engine.EngineEndToEndTest' --no-scan && ./gradlew :backend:test --no-scan`
  - Expected: PASS, including `testSettledErrorsOfAnswersQuickly…` under 900 ms.
- [ ] **Step 9: Commit.**
  - Command: `git add -A backend/src src/test && git commit -m "refactor(errors): load errors from our own log tap via findPluginId, not the IDE's error pool"`

### Task 8: A file name per build; no zip-cache surgery (#11)

**Files:**
- Modify: `Platform263Gateway.kt`, at:
  - `poolMapField`, `dropFromClassLoaderPool` and `evictFromClassLoaderPool`, all deleted (:78-116, :633-645), together with the `ZipFilePool` and `java.lang.reflect.Field` imports;
  - `uninstall` (:192-193);
  - `installAndLoad` (:206-230);
  - `unstage` / `installsJarNamed` (:253-268, :566-578);
  - `deleteUnloadedJar`, `installedJar` and `installedCustomizations` (:291-312);
  - the companion `jarName` (:743).
- Modify: `PlatformGateway.kt`: the KDoc of `installAndLoad`, `unstage`, `deleteUnloadedJar`, `installedJar` and `installedCustomizations`.
- Delete: `src/test/kotlin/com/gafner/monet/gateway/GatewayZipCacheTest.kt`.
- Test: `src/test/kotlin/com/gafner/monet/gateway/GatewayInstallTest.kt`, including updating :137 (`resolve(FRESH.jarName)` becomes `gw.installedJar(…)`).

**Interfaces:**
- Produces, in the gateway companion:
  - `fun installedJarName(hash12: String, jar: Path): String` returns `"monet-$hash12-${sha256Hex(Files.readAllBytes(jar)).take(12)}.jar"`.
  - `fun isJarNameOf(hash12: String, fileName: String): Boolean` accepts `monet-<hash12>.jar` (the legacy name, also produced by every restart-staged install) and `monet-<hash12>-<12 hex>.jar`.
- Rules (ledger them):
  - The store and packager names are unchanged. `installAndLoad` still requires its input to be named `monet-<hash12>.jar`.
  - A live install copies the input into a fresh temporary directory under `installedJarName`, reads the descriptor from that copy, and hands the copy to the platform (`PluginInstaller.unpackPlugin` keeps the source file name). The temporary directory is deleted in `finally`.
  - Before copying, every other `isJarNameOf` jar of the id is deleted. The id is known not to be loaded at that point.
  - The disabled branch does the same deletion, then copies directly into `pluginsDir` under `installedJarName`.
  - `stageForRestart` keeps the store's file name, because the source must survive until the next start. Such installs therefore come back under the legacy name, which stays valid, so no migration is needed.
  - `installedJar` returns the single match. With several matches, it returns the newest by modification time and logs a warning.
  - `deleteUnloadedJar` deletes every match.
  - `installedCustomizations` lists jars whose name `isJarNameOf` the id their descriptor declares.
  - `unstage` matches a command whose source or target file name `isJarNameOf` the id.

- [ ] **Step 1: Write the failing light tests** in `GatewayInstallTest`:
  - `testLiveInstallUsesTheBuildsOwnFileName`: after `installAndLoad(v1)`, `gw.installedJar(ID)!!.fileName.toString() == installedJarName(hash12, v1)`, and that name is not `CID.jarName`.
  - `testReplacedBuildGetsANewNameAndOnlyOneJarStays`: install v1, uninstall, install v2. Assert:
    - the names differ;
    - exactly one `monet-<hash12>*.jar` is in `pluginsDir`;
    - `classLoaderOf(ID)!!.loadClass("t.V").getMethod("v").invoke(null) == "2"`.
  - `testReapplyingTheSameBytesGivesTheSameName`: install v1, uninstall, install v1 again. The name is the same both times.
  - `testDisabledCopyReplacesAnEarlierJar`: with the id disabled, `installAndLoad(v1)` and then `installAndLoad(v2)` both return `Disabled`. One jar remains, and its bytes equal v2's.
  - `testLegacyNamedJarIsStillHandled`: copy v1 to `pluginsDir/monet-<hash12>.jar` without loading it. Assert:
    - `installedJar` finds it;
    - `installedCustomizations()` lists ID;
    - `installAndLoad(v2)` loads and leaves only v2's content-named jar;
    - in a fresh run, `deleteUnloadedJar(ID)` deletes a legacy-named jar.
  - Then delete `GatewayZipCacheTest.kt`. Its subject is gone.
- [ ] **Step 2: Run them.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.GatewayInstallTest' --no-scan`
  - Expected: FAIL (`installedJarName` unresolved).
- [ ] **Step 3: Implement the rules above** and delete the zip-cache code. `uninstall` no longer evicts. Update the KDoc that cites findings §18.23 to say the cache is now avoided by name.
- [ ] **Step 4: Run the gateway, engine and startup tests.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.*' --tests 'com.gafner.monet.engine.*' --tests 'com.gafner.monet.startup.*' --no-scan && ./gradlew :backend:test --no-scan`
  - Expected: PASS. `GatewayQueryTest`'s unstage tests still pass, since staged installs keep the store name.
- [ ] **Step 5: Run tier b**, which re-applies changed builds in a real IDE (where the zip cache exists).
  - Run: `./gradlew verifyTestCounts -Ptier=b --no-scan`
  - Expected: PASS, uiTest 12 (1 allowed skip) and RR 1.
- [ ] **Step 6: Commit.**
  - Command: `git add -A backend/src src/test && git commit -m "refactor(gateway): install each build under a name of its own; drop the zip-cache reflection"`

### Task 9: Verify a load's extensions with public change listeners (#12)

**Files:**
- Modify: `PlatformGateway.kt`:
  - add `watchExtensionPoints` and `ExtensionWatch`;
  - remove `PluginInfo.extensionNames`.
- Modify: `Platform263Gateway.kt`:
  - implement `watchExtensionPoints`;
  - `toInfo` (:670-677) no longer reads `extensions`.
- Modify: `backend/src/main/kotlin/com/gafner/monet/engine/ApplyPipeline.kt`, at:
  - steps 6-7 (:386-398), where the watch spans `install(jar)` and `settledErrorsOf`;
  - `verify` (:548-552).
- Modify: `FakePlatformGateway.kt`, and every `PluginInfo(...)` construction in the backend tests.
- Test:
  - `src/test/kotlin/com/gafner/monet/gateway/GatewayExtensionWatchTest.kt` (new, light);
  - `backend/src/test/kotlin/com/gafner/monet/engine/ApplyPipelineTest.kt`.

**Interfaces:**
- Produces:
  - `fun watchExtensionPoints(names: List<String>): ExtensionWatch`.
  - `interface ExtensionWatch : AutoCloseable { fun unchanged(): List<String>; override fun close() }`.
  - `data class PluginInfo(val id: String, val version: String, val name: String, val path: Path)`.
  - `ApplyPipeline.verify(pluginId: String, unchanged: List<String>): String?`.
- Rules (ledger them):
  - For each distinct name, listen with `ExtensionPoint.addChangeListener(Runnable, Disposable)`:
    - on the application-level point when one is registered;
    - otherwise on the point in the default project and in every open project that has it.
  - Any firing marks the name as changed.
  - `unchanged()` returns, in the given order, the names that never fired, including names that have no point.
  - `close()` disposes the one parent `Disposable`. It is idempotent.
  - No extension instance is created: never call `getExtensionList`/`extensions` here.
  - `PluginInfo.extensionNames` is removed. With the watch, nothing reads it; the spec's "read it from our own plugin.xml" is superseded by the watch that the same item asks for.
  - `verify` returns `"the IDE said it loaded it, but it is not loaded"` when `gw.loaded` is null. Otherwise, when `unchanged` is not empty, it returns `"its extensions are not registered: ${unchanged.joinToString()}"`. Otherwise null.

- [ ] **Step 1: Write the failing light tests** in `GatewayExtensionWatchTest`. They build jars with `TestPluginJars.customization(…, extraXml = …)`, whose `javaSources` only need plain classes.
  - `testWatchSeesAnApplicationLevelLoad`: the extension is `<applicationConfigurable instance="t.Conf" displayName="Monet watch"/>`, where `t.Conf` is a plain class whose constructor sets `public static boolean created = true`. Watch `com.intellij.applicationConfigurable`, call `installAndLoad`, then assert:
    - `unchanged().isEmpty()`;
    - `classLoaderOf(ID)!!.loadClass("t.Conf").getField("created").getBoolean(null) == false`, which proves no instance was made.
  - `testWatchSeesAProjectLevelLoad`: the same with `<projectConfigurable instance="t.Conf" displayName="Monet watch"/>`, watching `com.intellij.projectConfigurable`. First assert that this point is not application-level.
  - `testWatchReportsPointsTheLoadDidNotTouch`: watch `com.intellij.applicationConfigurable` and install plain `v1`. `unchanged() == listOf("com.intellij.applicationConfigurable")`.
  - `testUnknownPointIsUnchanged`: `unchanged()` contains `com.intellij.noSuchThing`.
  - `testClosedWatchStopsListening`: watch, `close()`, then install the configurable jar. `unchanged()` still lists the name.
- [ ] **Step 2: Write the failing unit tests** in `ApplyPipelineTest`:
  - Replace the current "extensions are not registered" case: when the fake watch reports `["com.intellij.toolWindow"]` unchanged, the apply rolls back with a message containing `its extensions are not registered: com.intellij.toolWindow`.
  - `testWatchIsClosedWhenTheInstallThrows`: the fake `installAndLoad` throws `IOException`, and the fake records that its watch was closed.
- [ ] **Step 3: Run them.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.GatewayExtensionWatchTest' --no-scan; ./gradlew :backend:test --tests '*ApplyPipelineTest' --no-scan`
  - Expected: FAIL to compile.
- [ ] **Step 4: Implement the watch, the field removal and the pipeline change.**
  - The pipeline opens the watch on `plan.extensionNames` right before `install(jar)`.
  - It reads `unchanged()` after `settledErrorsOf`.
  - It closes the watch in a `finally` before computing `failure`.
- [ ] **Step 5: Run the tests.**
  - Run: `./gradlew test --tests 'com.gafner.monet.gateway.*' --tests 'com.gafner.monet.engine.*' --no-scan && ./gradlew :backend:test --no-scan`
  - Expected: PASS. If `testWatchSeesAProjectLevelLoad` fails because 263 registers project-level extensions only in some areas, rule on which areas to watch, keep the test, and ledger it.
- [ ] **Step 6: Commit.**
  - Command: `git add -A backend/src src/test && git commit -m "refactor(apply): verify a load's extensions with change listeners, not the internal descriptor"`

### Task 10: Try the JVM default-method mode for the listener stubs (#8)

**Files:**
- Modify: `backend/build.gradle.kts` (the `kotlin { compilerOptions { … } }` block, added if absent).

- [ ] **Step 1: Record the numbers before.**
  - Run: `./gradlew checkInternalApiBaseline --no-scan`, then `wc -l build/reports/pluginVerifier/*/plugins/com.gafner.monet/*/experimental-api-usages.txt build/reports/pluginVerifier/*/plugins/com.gafner.monet/*/deprecated-usages.txt`
  - Expected: 17 experimental and 4 deprecated per IDE.
- [ ] **Step 2: Set the mode.** Use `compilerOptions { jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY) }` when the Kotlin Gradle plugin supports it; otherwise `freeCompilerArgs.add("-Xjvm-default=all")`.
- [ ] **Step 3: Check the result.**
  - Run: `./gradlew checkInternalApiBaseline --no-scan && ./gradlew verifyTestCounts -Ptier=a --no-scan`, then `wc -l` again.
  - Expected: the experimental and deprecated counts drop (to 0 for the `DynamicPluginListener` bridges), with no new compatibility problem and tier a green.
- [ ] **Step 4: Keep it or revert it.** If Step 3 shows the drop and nothing else changed, commit: `git commit -am "build(backend): JVM default methods, so no generated listener stubs"`. Otherwise revert the file and ledger `Ruling: JVM default mode not kept — <what the verifier or tests showed>`.

### Task 11: Gates, the new baseline, and the records

**Files:**
- Modify: `gradle.properties` (`internalApiBaseline`)
- Modify: `docs/testing/test-counts.properties` (raise the tier a minimums to the new counts)
- Modify: `docs/superpowers/specs/2026-11-30-internal-api-reduction-design.md` (a short "Result" section)
- Modify: every doc that describes the zip-cache eviction or the error pool as current behaviour. Find them with `grep -rln "ZipFilePool\|dropFromClassLoaderPool\|MessagePool" docs CLAUDE.md`. Add a dated note pointing to this change; never rewrite history.

- [ ] **Step 1: Run the full tier a gate without caches.**
  - Run: `./gradlew verifyTestCounts -Ptier=a --no-scan --rerun-tasks --no-build-cache`
  - Expected: PASS. Note the new counts per folder; they are higher than 115, 228 and 17.
- [ ] **Step 2: Run tier b.**
  - Run: `./gradlew verifyTestCounts -Ptier=b --no-scan`
  - Expected: PASS, uiTest 12 (1 allowed skip) and RR 1.
- [ ] **Step 3: Read the new counts.**
  - Run: `./gradlew checkInternalApiBaseline --no-scan`
  - Expected: PASS at 193, printing the new counts (about 123). Then set `internalApiBaseline` to the highest of the three, and run the task again: PASS.
- [ ] **Step 4: Update the records.**
  - Raise the minimums in `test-counts.properties`.
  - Add to the spec: a "Result" section with before and after counts per IDE, plus the rulings of Tasks 7-10.
  - Add the doc notes.
- [ ] **Step 5: Commit.**
  - Command: `git add -A gradle.properties docs && git commit -m "docs: internal API usages <before> → <after>; new baseline and test minimums"`
