# Live IDE customizations, part 1: Implementation Plan

> **Note (2026-11-30):** the error pool (`MessagePool`, `DialogAppender`) and the zip-cache eviction (`ZipFilePool`, `dropFromClassLoaderPool`) this plan builds are replaced by the log tap and unique jar names, see docs/superpowers/specs/2026-11-30-internal-api-reduction-design.md

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** **built on the branch `feature/live-customizations-part1`, Tasks 1 to 24 done (2026-11-28).** Gate results: tier a `./gradlew check verifyTestCounts -Ptier=a --no-scan --rerun-tasks --no-build-cache` PASS (backend 213, root light tests 107, connector 17); tier b `./gradlew uiTest uiTestRustRover verifyTestCounts -Ptier=b --no-scan` PASS (uiTest 11 with 1 allow-listed skip, uiTestRustRover 1); `claude plugin validate claude-plugin` and `claude plugin test claude-plugin` (11 pass) PASS. By-hand checklist A to G (`docs/testing/by-hand-checklist.md`): **PENDING, by hand (Jonathan)**. Nothing is pushed. Revision history: revision 4 (2026-11-28), after rulings from executing Tasks 1–11 (folded into Tasks 13–23, listed at the end); revision 3 (2026-11-28) came after the pre-flight scan; approved by Jonathan on 2026-11-28 (revision 2); revision 2 (2026-11-27) came after review round 1 (rulings at the end). Execution: subagent-driven, with progress shown on the JirAI virtual board. The project was renamed from AIntelliJ to Monet before the first commit; every name in this plan uses the new one.

**Goal:** Step 0, step 0b and step 1 part 1 of the design: from a Claude Code prompt, Claude writes a customization, applies it, and it runs live in the IDE, survives a restart, and can be disabled and removed, with the IDE plugin installed by hand.

**Architecture:** An IDE plugin (this repo's `shared` / `frontend` / `backend` modules) holds the engine (snapshot → validate → compile with a bundled Kotlin compiler in its own process → package → pre-flight → swap → verify), a platform gateway that is the only code touching internal IDE calls, and a loopback HTTP endpoint with signed requests and answers. A Claude Code plugin in `claude-plugin/` carries a mod (the connector) that finds the IDE through run files and serves the tools to Claude after Claude Code's permission check. Development tooling for the connector lives in `connector/`.

**Tech Stack:** Kotlin 2.4.0 on a JetBrains Runtime 25 toolchain, IntelliJ Platform Gradle Plugin 2.20.0, IntelliJ IDEA 2026.3.1 (263.8311.100), bundled `kotlin-compiler-embeddable` 2.4.21, `jdk.httpserver`, JUnit 4 + `kotlin-test-junit` + `kotlinx-coroutines-test` 1.10.2, the platform test framework (light tests), IDE Starter + Driver (JUnit 5, `uiTest`), a TypeScript mod for Claude Code 2.1.332 (`node --test` on Node 24, `tsc --noEmit`, `claude plugin test`).

**Spec:** `docs/superpowers/specs/2026-11-27-live-ide-customizations-design.md` (third version). Section numbers (§N) refer to it. Read §5, §6, §7 and §10 before any task.

## Global Constraints

**Product**
- Target IDE: IntelliJ IDEA 2026.3.1, branch 263. Our plugin's `since-build` `263`, `until-build` `263.*`.
- Our plugin loads and unloads without restart: no `require-restart`, no components, only `dynamic="true"` extension points. Never `applicationInitializedListener` (not dynamic in 263).
- No dependency on the Kotlin plugin, the Java plugin, or any `intellij.java.*` module.
- Step 1 runs as one process: `splitMode = false` (§5.1). Placement: engine, gateway, compiler, endpoint, records, applied store in `backend`; DTOs and the RPC interface in `shared`; UI in `frontend` (part 2).
- Package root `com.gafner.monet`; backend sub-packages `engine`, `gateway`, `compiler`, `snapshot`, `descriptor`, `store`, `link`, `tools`, `startup`, `testbridge`.
- Bundled compiler `2.4.21`, packed in `<plugin>/compiler/`, never under `lib/`. The Compose compiler plugin jar sits there too but is **never** on the compiler's `-cp`; it is passed only as `-Xplugin=` (§6.2).
- Customization id: `^[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?$`. Plugin id: `com.gafner.monet.c.` + first 12 lowercase hex chars of SHA-256(id) (`hash12`). Jar file name, everywhere (applied store and plugins folder): `monet-<hash12>.jar`. Shown name: `Customization: ` + descriptor name (§6.1). Prefix matches on customization ids always use `com.gafner.monet.c.` (with the trailing `.c.`), never `com.gafner.monet`, which is our own plugin's id.
- Folders: work `~/.monet/` (`customizations/`, `trash/`, `screenshots/`, `state/`); private `~/Library/Application Support/Monet/` on macOS, `$XDG_DATA_HOME/monet` (default `~/.local/share/monet`) on Linux, `%APPDATA%\Monet` on Windows (with `run/` and `seen-ides/`); applied store `<IDE config>/monet/applied/`. Folders 0700, files 0600, set at creation (§5).
- Endpoint: `127.0.0.1` only, port 0. Headers (matched case-insensitively everywhere) `X-Monet-Nonce`, `X-Monet-Time`, `X-Monet-Session`, `X-Monet-Signature`. Request MAC = lowercase-hex HMAC-SHA256(token, `"monet-req-v1\n" + METHOD + "\n" + path + "\n" + nonce + "\n" + time + "\n" + hex(sha256(body))`). Response MAC = HMAC-SHA256(token, `"monet-resp-v1\n" + nonce + "\n" + status + "\n" + hex(sha256(body))`). Time ±60 s; a nonce once (§7.2). The HMAC key is the token's 32 random bytes; the run file and `connector/contract/signing.json` carry it as lowercase hex, and both sides hex-decode it before signing (test vectors: `openssl dgst -sha256 -mac HMAC -macopt hexkey:<token hex>`).
- Limits: snapshot 2,000 files / 20 MB / 30 s; compile 120 s; quiet-IDE wait 10 s; connector wait request ≤ 25 s; screenshots kept 20; applied snapshots kept 3 per customization.
- Claude Code: oldest supported **2.1.328**; tools answered only in `tool.run`, matched by the regex `/^mcp__monet__/`, registered with `isDeferred: false`; file tools refused in the private folder by a `tool.call` guard; every gating hook has a `.catch` that denies: `tool.run` `.catch(() => ({ deny: … }))`, the `tool.call` guard `.catch(($, e, next) => next.called ? next(e) : { deny: … })` (the generated types' pattern, which are the authority) (§7.3). The guard reads `file_path`, `path` and `notebook_path` (findings §18.12).

**Code rules**
- Coroutines: never catch `CancellationException` or `ProcessCanceledException` without rethrowing; no `GlobalScope`; services take their `CoroutineScope` from the constructor.
- Light services are `@Service` classes and are **not** also declared in XML.
- One-time startup work (link start, reconcile) runs from an app service guarded by an `AtomicBoolean`, triggered by a `postStartupActivity` (`ProjectActivity`) and by an `AppLifecycleListener` (`welcomeScreenDisplayed`, `appFrameCreated`) in `applicationListeners`. In unit-test mode (`Application.isUnitTestMode`) `StartOnce.trigger()` does nothing unless the test called `StartOnce.getInstance().optInForTests(testRootDisposable)` (Task 18): the light-test project opens before `setUp` can swap in temp paths.
- Every notification we create is expired when its owning service is disposed (otherwise our own unload leaks).
- Anything a Driver stub calls takes and returns only `String`, `Long`, `Int`, `Boolean` (no value classes, no `Duration`, no suspend): those live in `testbridge`.
- `@Internal` platform calls appear only in `gateway/` and `engine/PlatformUiQuiescer.kt`.

**Build and tests**
- Gradle: always `--no-scan`. Configuration cache and build cache are on: no `project` access at execution time; inputs declared.
- Pure unit tests (no platform): `backend/src/test` with JUnit 4, `kotlin-test-junit`, `kotlinx-coroutines-test` 1.10.2 (excluding its `kotlinx-coroutines-core`). Use `assertFailsWith`, never `assertThrows`.
- Platform light tests that need our plugin, its services or its `compiler/` folder: **root** `src/test/kotlin` (root `testFramework(TestFrameworkType.Platform)`), run with `./gradlew :test`. They extend `MonetLightTestCase` (Task 2): `runInDispatchThread() = false`, bodies in `timeoutRunBlocking { }`, temp-rooted paths, and a `tearDown` that undoes every platform change. Light tests have block bodies returning `Unit`: `fun testX() { run { ... } }`, never `fun testX() = run { ... }` (JUnit 3 silently skips a test method that does not return `void`).
- `--tests` binds to the task just before it. Each Gradle project gets its own command (`./gradlew :backend:test --no-scan --tests '…'`, then `./gradlew :test --no-scan --tests '…'`), each with its own "PASS, N tests".
- Sandboxes: every copy into the plugin folder is configured on `tasks.withType<PrepareSandboxTask>().configureEach`, so test sandboxes get it too.
- Connector tests: `connector/tests/*.spec.ts` with `node --test`, JUnit XML into `build/test-results/connector/`. Code style is erasable TypeScript only (no enums, no parameter properties); imports use `.ts` extensions.
- No test may write to the real `~/.monet` or the real private folder.
- Never restart the running IntelliJ IDEA, never install anything into it.

**Git**
- The first commit is on `main` (Task 0). All plan work is on `feature/live-customizations-part1`, never a detached HEAD. No remote yet: nothing is pushed.

## Review Focus

1. **A second Claude session applies while the first apply waits on an open dialog.** Expected: the second is queued (or attaches if same hash), the first returns "blocked" after 10 s, both get a result. → Task 13 `secondSessionQueuesBehindBlockedApply`, Task 14 `quietWaitUsesTenSeconds`, Task 16 `testModalDialogBlocksWithinBound`.
2. **The source folder changes while an apply copies it.** Expected: the snapshot's hash is the hash of what was copied and compiled; the next list shows "changed since the last apply". → Task 6 `hashMatchesCopiedTreeNotLiveTree` (edits during the copy), Task 16 `testEditAfterApplyShowsChanged`.
3. **The IDE exits between "old jar deleted" and "new jar in".** Expected: the next start installs the in-flight build and keeps it on. → Task 14 `inFlightMarkedBeforeUninstall`, Task 22 `crashBetweenUninstallAndInstallRecoversAtStartup` (state produced by the real pipeline).
4. **The connector reads a stale run file whose port now belongs to another program.** Expected: any answer without a valid signature is refused, "IDE not reachable", and the request is not sent again. → Task 20 `unsignedAnswerIsRefused` (three bad-answer cases, one fetch each).
5. **A descriptor declares a dependency missing in this IDE.** Expected: "invalid" naming it, before compiling; disabled plugins count as missing. → Task 7 `missingDependencyRefusedByName`, Task 9 `testAvailablePluginsExcludeDisabled`.

---

## Task 0: Workspace (gate)

Decided on 2026-11-28: rename to Monet first, then one first commit on `main` holding the template and `docs/`, then the feature branch.

- [x] **Step 1:** Rename AIntelliJ to Monet in the template, the spec and this plan (descriptor files `Monet.{shared,frontend,backend}.xml`, plugin id `com.gafner.monet`, `rootProject.name = "Monet"`).
- [x] **Step 2:** Add `.superpowers/` to `.gitignore`, make the first commit on `main`, then `git switch -c feature/live-customizations-part1`. Record it in the ledger (`.superpowers/sdd/2026-11-27-live-ide-customizations-part1/progress.md`, gitignored). Done 2026-11-28: first commit `5977ebf` on `main`, branch created.

---

## Task 1: Retarget the build and remove the sample (step 0)

**Files:**
- Modify: `gradle.properties` (`platformVersion=2026.3.1`, `pluginSinceBuild=263`, `pluginUntilBuild=263.*`; add `kotlin.stdlib.default.dependency=false` (absent in the template) with a comment: the platform provides stdlib, and `uiTest` adds stdlib itself)
- Modify: `settings.gradle.kts` (foojay toolchain resolver, as in `~/IdeaProjects/edgafner/JirAI/settings.gradle.kts`)
- Modify: `build.gradle.kts` (drop `application`; `intellijIdea(providers.gradleProperty("platformVersion"))`; `splitMode = false`; remove `pluginInstallationTarget`; `pluginConfiguration.ideaVersion { sinceBuild = …; untilBuild = … }`; `buildSearchableOptions = false` (no settings page in part 1); `kotlin { jvmToolchain { languageVersion = JavaLanguageVersion.of(25); vendor = JvmVendorSpec.JETBRAINS } }` at root and in `subprojects {}`; root `testFramework(TestFrameworkType.Platform)` plus the JUnit 4 / kotlin-test / coroutines-test test dependencies)
- Modify: `backend/build.gradle.kts` (remove both `bundledPlugin` lines; add `compileOnly(libs.kotlin.serialization.core.jvm)`, `compileOnly(libs.kotlin.serialization.json.jvm)`, the unit-test dependencies, `testImplementation(libs.kotlin.serialization.json.jvm)`)
- Modify: `gradle/libs.versions.toml` (versions `junit4 = "4.13.2"`, `coroutines-test = "1.10.2"`, `opentest4j = "1.3.0"`; libraries `junit4` (`junit:junit`), `kotlinx-coroutines-test` (`org.jetbrains.kotlinx:kotlinx-coroutines-test`, used with `exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")`), `opentest4j` (`org.opentest4j:opentest4j`, test runtime: the platform test framework needs it, as in the IntelliJ Platform Plugin Template); `kotlin-test-junit` comes from `kotlin("test-junit")`, versioned by the Kotlin plugin)
- Modify: `backend/src/main/resources/Monet.backend.xml` (remove `intellij.java.frontback.psi`, `<plugin id="org.jetbrains.kotlin"/>`, the sample RPC provider)
- Modify: `frontend/src/main/resources/Monet.frontend.xml` (remove `errorHandler` and the sample `toolWindow`)
- Modify: `src/main/resources/META-INF/plugin.xml` (id stays `com.gafner.monet`; vendor `Jonathan Gafner`; real description; content modules stay optional)
- Modify: `.github/workflows/build.yml` (`java-version: 25` in all four jobs), `.github/workflows/release.yml` and `.github/workflows/code-inspection.yml` (`java-version: 25`)
- Delete: every file of the chat sample (`backend/src/main/kotlin/**`, `frontend/src/main/kotlin/**`, `shared/src/main/kotlin/**`, their bundles and icons)
- Create: `src/test/kotlin/com/gafner/monet/OwnDescriptorRulesTest.kt` (root; reads the descriptors from the test classpath resources, so they are task inputs)

**Interfaces:**
- Produces: an empty, buildable three-module plugin on 2026.3.1; the root `:test` task with the platform test framework.

- [ ] **Step 1: Write the failing test**

```kotlin
class OwnDescriptorRulesTest {
  // the platform test classpath holds many META-INF/plugin.xml: take ours by its id
  private fun res(p: String) = javaClass.classLoader.getResources(p).toList().map { it.readText() }.single { p != "META-INF/plugin.xml" || "<id>com.gafner.monet</id>" in it }
  private val descriptors = listOf("META-INF/plugin.xml", "Monet.backend.xml", "Monet.frontend.xml", "Monet.shared.xml").map(::res)
  @Test fun noRestartAndNoComponents() = descriptors.forEach { assertFalse(it.contains("require-restart")); assertFalse(it.contains("-components>")) }
  @Test fun noJavaOrKotlinPluginDependency() = descriptors.forEach { assertFalse(it.contains("org.jetbrains.kotlin")); assertFalse(it.contains("intellij.java")) }
  @Test fun noMarketplaceErrorReporter() = descriptors.forEach { assertFalse(it.contains("JetBrainsMarketplaceErrorReportSubmitter")) }
  @Test fun noApplicationInitializedListener() = descriptors.forEach { assertFalse(it.contains("applicationInitializedListener")) }
}
```

- [ ] **Step 2:** `./gradlew :test --no-scan --tests '*OwnDescriptorRulesTest*'` → FAIL on `noJavaOrKotlinPluginDependency` and `noMarketplaceErrorReporter` (the test classpath already carries the module resources through `pluginModule(implementation(...))`).
- [ ] **Step 3:** Apply every file change listed above.
- [ ] **Step 4:** `./gradlew :test --no-scan --tests '*OwnDescriptorRulesTest*'` → PASS, 4 tests. `./gradlew buildPlugin --no-scan` → BUILD SUCCESSFUL; `unzip -l build/distributions/Monet-*.zip` lists `Monet/lib/Monet-1.0.0-SNAPSHOT.jar` and `Monet/lib/modules/Monet.{shared,frontend,backend}.jar`, and **no** `kotlin-stdlib*` or `kotlinx-coroutines*` under `lib/`. If `2026.3.1` does not resolve, use `263.8311.100` and record it.
- [ ] **Step 5: Commit** `chore: retarget to 2026.3.1 on JBR 25, drop the chat sample and Java/Kotlin dependencies`

---

## Task 2: Test tiers, the light-test base, and the connector skeleton (step 0)

**Files:**
- Modify: `build.gradle.kts` (root) — the `uiTest` source set and task, copied from `~/IdeaProjects/edgafner/JirAI/build.gradle.kts:224-260` (source set, declared before `dependencies {}`), `:340-353` (Starter `testFramework(TestFrameworkType.Starter, configurationName = "uiTestImplementation")`, `kotlin("stdlib")`, coroutines, kodein, junit-jupiter, platform-launcher, TeamCity service messages) and `:455-520` (the JVM-argument provider and `configureJiraUiTest()`: `testClassesDirs`/`classpath` from the uiTest source set, the zip as a lazy `@InputFile`, `outputs.cacheIf { false }`, `idea.home.path`), with the Jira-specific parts removed. The IDE flags `-Didea.is.internal=true -Dmonet.testBridge=true` are **not** set here: they belong to the IDE JVM, which Task 23's `MonetStarterSupport` configures. `useJUnitPlatform { includeTags("ui") }`. Never part of `check`.
- Modify: `frontend/build.gradle.kts`, `backend/build.gradle.kts`: `intellijPlatform { composeUI() }` (backend needs it too: the light tests resolve Compose/Jewel modules); `Monet.frontend.xml`: the Compose/Jewel `<module>` block of §6.2.
- Create: `src/test/kotlin/com/gafner/monet/testing/MonetLightTestCase.kt`
- Create: `src/test/kotlin/com/gafner/monet/testing/SandboxGuardTest.kt`
- Create: `claude-plugin/.claude-plugin/plugin.json` (`{"name":"monet","version":"1.0.0-SNAPSHOT","description":"…","network":{"hosts":["127.0.0.1"]}}`), `claude-plugin/hooks/hooks.json`, `claude-plugin/hooks/register.tsx` (registers nothing yet), `claude-plugin/hooks/lib/version.ts`, `claude-plugin/tools.json` (`{"protocol":1,"tools":[]}`)
- Create: `connector/package.json` (`"type":"module"`, `"private":true`, devDependencies `typescript` and `@types/node` (24.x line), both exact: the specs import `node:test`, `node:assert/strict`, `node:fs`), `connector/package-lock.json` (from `npm install --save-exact typescript@<current> @types/node@<current 24.x>`), `connector/tsconfig.json` (`"noEmit": true`, `"strict": true`, `"allowImportingTsExtensions": true`, `"erasableSyntaxOnly": true`, `"include": ["../claude-plugin/hooks/lib/**/*.ts", "tests/**/*.ts"]`), `connector/tests/version.spec.ts`
- Modify: root `build.gradle.kts` — `connectorNpmCi` (Exec `npm ci` in `connector/`; inputs `package.json`, `package-lock.json`; output `connector/node_modules`; `outputs.cacheIf { false }`), `connectorTest` (Exec, dependsOn `connectorNpmCi`: `node --test --test-reporter=spec --test-reporter=junit --test-reporter-destination=stdout --test-reporter-destination=<build>/test-results/connector/junit.xml 'tests/*.spec.ts'`, working dir `connector/`), `connectorTypecheck` (Exec `npx tsc -p .`), both in `check`; `checkClaudePluginVersion` (fails if `plugin.json`'s `version` ≠ `providers.gradleProperty("version")`), in `check`.
- Create: `src/uiTest/kotlin/com/gafner/monet/ui/StarterSmokeTest.kt` (`@Tag("ui")`; starts the IDE with the built zip; asserts through the Driver `PluginManager` stub that `com.gafner.monet` is loaded)
- Modify: `.github/workflows/build.yml`: `actions/setup-node@v4` with `node-version: 24` before `./gradlew check`.

**Interfaces:**
- Produces:
  - `versionFits(a: { protocol: number }, b: { protocol: number }): boolean` in `claude-plugin/hooks/lib/version.ts`.
  - `abstract class MonetLightTestCase : BasePlatformTestCase`, minimal here (no reference to any class of a later task; Tasks 5, 8 and 10 extend it): `override fun runInDispatchThread() = false`; `protected lateinit var tmpHome: Path` (a fresh temp folder per test, set in `setUp`); `protected val testPluginIds: MutableSet<String>`; `tearDown` (always, in `finally`, platform calls only): uninstall every id in `testPluginIds` that is still loaded (`PluginInstaller.uninstallDynamicPlugin` on the EDT), delete plugins-dir entries matching `monet-*.jar` and the test jars, re-enable via `DisabledPluginsState.setEnabledState(ids, true)`, set `InstalledPluginsState.getInstance().isRestartRequired = false`. Helpers: `protected fun run(body: suspend CoroutineScope.() -> Unit) = timeoutRunBlocking(60.seconds) { body() }` (Unit only, see Global Constraints); `protected fun ourPluginPath(): Path` (`PluginManagerCore.getPlugin(PluginId.getId("com.gafner.monet"))!!.pluginPath`); `protected fun ourPluginClassLoader(): ClassLoader` (that descriptor's `pluginClassLoader!!`).
  - Commands: tier a `./gradlew check --no-scan`; tier b `./gradlew uiTest --no-scan`.

- [ ] **Step 1: Write the failing tests**

```ts
// connector/tests/version.spec.ts
import { test } from 'node:test'; import assert from 'node:assert/strict'
import { versionFits } from '../../claude-plugin/hooks/lib/version.ts'
test('equal protocol fits', () => assert.equal(versionFits({ protocol: 1 }, { protocol: 1 }), true))
test('different protocol does not fit', () => assert.equal(versionFits({ protocol: 1 }, { protocol: 2 }), false))
```

```kotlin
// SandboxGuardTest (root light test): our plugin is in the test sandbox
class SandboxGuardTest : MonetLightTestCase() {
  fun testOurPluginIsLoaded() { assertNotNull(PluginManagerCore.getPlugin(PluginId.getId("com.gafner.monet"))) }
}
```

- [ ] **Step 2:** `./gradlew connectorTest --no-scan` → FAIL with "Cannot find module …/version.ts" (the lockfile exists, so `npm ci` passed). `./gradlew :test --no-scan --tests '*SandboxGuardTest*'` → FAIL (base class missing).
- [ ] **Step 3:** Implement `versionFits`, the base class and the files above.
- [ ] **Step 4:** Verify:
  - `./gradlew check --no-scan` → BUILD SUCCESSFUL; `build/test-results/connector/junit.xml` has `tests="2"`; `./gradlew check --dry-run --no-scan | grep -c uiTest` prints `0`.
  - `./gradlew uiTest --no-scan --tests '*StarterSmokeTest*'` → `build/test-results/uiTest/*.xml` has `tests="1" failures="0" skipped="0"`.
- [ ] **Step 5: Commit** `build: test tiers, light-test base, connector tooling and claude-plugin skeleton`

---

## Task 3: Bundle the compiler and the Claude plugin (step 0)

**Files:**
- Modify: `gradle/libs.versions.toml`: `bundled-kotlin = "2.4.21"`, `bundled-coroutines = "1.10.2"`; libraries `bundled-kotlin-compiler` (`org.jetbrains.kotlin:kotlin-compiler-embeddable`), `bundled-kotlin-compose` (`org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable`), `bundled-kotlin-stdlib`, `bundled-kotlin-script-runtime`, `bundled-kotlin-reflect`, `bundled-kotlin-daemon` (`kotlin-daemon-embeddable`), `bundled-coroutines-core` (`org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm`), `bundled-trove4j` (`org.jetbrains.intellij.deps:trove4j:1.0.20200330`), `bundled-annotations` (`org.jetbrains:annotations:26.0.2`) — the spike's working set (`docs/research/spikes/2026-11-26-mini-plugin-loader/build.sh.txt`).
- Modify: root `build.gradle.kts`:
  - configuration `bundledKotlinCompiler` (`isTransitive = false`, `isCanBeConsumed = false`, extended by nothing) with those dependencies;
  - `val claudePluginShipped = tasks.register<Sync>("claudePluginShipped") { from("claude-plugin") { include(".claude-plugin/plugin.json", "hooks/hooks.json", "hooks/register.tsx", "hooks/lib/**", "skills/**", "tools.json", "README.md") }; into(layout.buildDirectory.dir("claude-plugin")) }`;
  - `tasks.withType<PrepareSandboxTask>().configureEach { from(bundledKotlinCompiler) { into(pluginName.map { "$it/compiler" }) }; from(claudePluginShipped) { into(pluginName.map { "$it/claude-plugin" }) } }`;
  - `checkZipLayout` (in `check`): `val zip = tasks.buildPlugin.flatMap { it.archiveFile }; inputs.file(zip); val expected = providers.gradleProperty("version"); inputs.property("v", expected); doLast { ZipFile(zip.get().asFile).use { … } }`.

**Interfaces:**
- Produces: `<pluginPath>/compiler/*.jar` and `<pluginPath>/claude-plugin/**` in the zip **and** in every sandbox, including the root test sandbox. Consumed by Task 10 (`CompilerLocator`) and part 2.

- [ ] **Step 1:** Write `checkZipLayout`'s assertions first: an entry `Monet/compiler/kotlin-compiler-embeddable-2.4.21.jar`; an entry `Monet/compiler/kotlin-compose-compiler-plugin-embeddable-2.4.21.jar`; **no** entry under `Monet/lib/` whose name starts with `kotlin-compiler`, `kotlin-compose-compiler`, `kotlin-daemon`, `trove4j`, `kotlin-stdlib`, `kotlin-reflect`, `kotlin-script-runtime`, `kotlinx-coroutines` or `annotations`; `Monet/claude-plugin/.claude-plugin/plugin.json` exists with `version` = `expected`; no entry contains `node_modules`, `.test.`, `.spec.`, `/types/` or `connector/`. Add to `SandboxGuardTest`: `testCompilerFolderInTestSandbox` asserting `<pluginPath>/compiler/kotlin-compiler-embeddable-2.4.21.jar` exists.
- [ ] **Step 2:** `./gradlew checkZipLayout --no-scan` → FAIL (no compiler entries). `./gradlew :test --no-scan --tests '*SandboxGuardTest*'` → FAIL on the new test.
- [ ] **Step 3:** Add the configuration, the sync task and the sandbox copies. Run `./gradlew dependencies --configuration bundledKotlinCompiler --no-scan` and record each resolved jar, and the Compose jar's SHA-1 against the spike's, in the ledger.
- [ ] **Step 4:** Both commands → PASS (`SandboxGuardTest`: 2 tests). Record the zip size.
- [ ] **Step 5: Commit** `build: bundle the Kotlin compiler and the Claude plugin outside lib/, in every sandbox`

---

## Task 4: Throwaway proofs (step 0b)

Work in the session scratch folder only. **Ask Jonathan before each proof**: both touch his machine outside the repo.

- [ ] **Step 1: Closed RustRover file install.** With RustRover closed, take its plugins folder from the discovery file it wrote when it last ran, confirmed by Jonathan. Unpack the Task 3 zip into a staging folder beside the plugins folder, rename it in, start RustRover; Settings → Plugins lists Monet enabled with no error. Close RustRover and remove it the same way. Expected: loads; nothing else changed.
- [ ] **Step 2: Mods run on this machine.** Run `claude` once interactively with network access. In a scratch mod with one passing kit test, run `claude plugin test <dir>`. Expected: the test passes and no line starts `claude plugin test: hooks modules are turned off`. If that line appears, stop and tell Jonathan: the connector cannot be tested here.
- [ ] **Step 3: Real mods API types.** Copy the spike mod (`docs/research/spikes/2026-11-27-mod-connector/*.txt`, suffix removed) to the scratch folder, rename it there from `aintellij-spike` to `monet-spike` (manifest `name`, atom `plugin`, the `mcp__aintellij-spike__*` tool filter), start an interactive `claude --plugin-dir <it>`, and take the generated `.claude-plugin/types/`. From them, record exactly: the shape of `$.tool.register` (incl. `isDeferred`); the event-filter syntax (regex accepted for `tool`?); `tool.call`'s deny result; `$.http.fetch`'s result (`headers` type and key casing); `$.fs.read/list/stat/exists` results (any realpath? `list` entries' `isLink`); `$.process.run` options (`timeoutMs`); `$.clock.now`/`sleep`; `$.env.get`; `$.session.version` and `$.session.cwd`; whether the API exposes a session id (for `X-Monet-Session`; if not, the connector makes one at `session.start`: hex of `io.random(16)`, kept for the session); `$.command.register` fields; the path field of Read, Write, Edit, NotebookEdit, Grep and Glob in `claude-code-tools`; the kit's stub mechanism for `fs.*`, `http.fetch`, `process.run` (event names and stub result shape); and what `$.session.authorize` does.
- [ ] **Step 4: Two runtime questions,** each with a five-line test in the throwaway mod: (a) can `register.tsx` `import { x } from './lib/x.ts'`; (b) can the mod add `~/.monet` to the session (`$.session.authorize` or a command). Also print one real `$.http.fetch` answer's `headers` from a local server, and confirm `crypto.subtle` HMAC-SHA256 works.
- [ ] **Step 5:** Write the results as findings §18 in `docs/research/2026-11-25-live-ide-ui-findings.md`. Commit the generated types to `claude-plugin/.claude-plugin/types/` (record the Claude Code version in a `VERSION` file there). Record in the ledger which fallback later tasks take: no sibling imports → Task 21 adds a `bundleConnector` Sync step that concatenates `hooks/lib/*.ts` into the shipped `register.tsx`; no add-dir → Task 21 prints "type `/add-dir ~/.monet`".
- [ ] **Step 6: Commit** `docs(research): step 0b proofs; mods API types for 2.1.332`

---

## Task 5: Ids and folders

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/store/CustomizationId.kt`, `.../store/MonetPaths.kt`, `.../store/MonetPathsService.kt`
- Test: `backend/src/test/kotlin/com/gafner/monet/store/CustomizationIdTest.kt` (the three id tests), `.../MonetPathsTest.kt` (the other seven)
- Modify: `src/test/kotlin/com/gafner/monet/testing/MonetLightTestCase.kt` (`setUp`, after `super.setUp()`: `service<MonetPathsService>().useForTests(MonetPaths(tmpHome, tmpHome.resolve("private"), tmpHome.resolve("config")), testRootDisposable)`), `src/test/kotlin/com/gafner/monet/testing/SandboxGuardTest.kt` (add `testPathsServiceUsesTempRoots`)

**Interfaces:**
- Produces:
  - `@JvmInline value class CustomizationId private constructor(val value: String) { companion object { fun parse(raw: String): CustomizationId? }; val hash12: String; val pluginId: String; val jarName: String }`; `internal fun sha256Hex(s: String): String` (lowercase hex of SHA-256 of the UTF-8 bytes; `hash12` = its first 12 chars) in `CustomizationId.kt`
  - `class MonetPaths(home: Path, privateRoot: Path, ideConfig: Path) { val work; val customizations; val trash; val screenshots; val state; val privateDir; val run; val seenIdes; val monetConfig /* <ideConfig>/monet */; val applied /* <monetConfig>/applied */: Path; fun ensureSecureDir(dir: Path): Path; fun createSecureFile(file: Path, bytes: ByteArray); fun replaceSecureFile(file: Path, bytes: ByteArray); fun sourceDirOf(id: CustomizationId): Path?; companion object { fun privateRootFor(os: String, env: Map<String, String>, home: Path): Path } }`
  - `@Service(Service.Level.APP) class MonetPathsService { val paths: MonetPaths; @TestOnly fun useForTests(paths: MonetPaths, parent: Disposable) }` — `paths` is the real roots (`user.home`, `privateRootFor(os.name, System.getenv(), home)`, `PathManager.getConfigDir()`) unless `useForTests` set others, until `parent` is disposed. Consumers read `paths` per use and never cache it (app services outlive a light test).
  - `class InsecureFolderException(val path: Path, val reason: String) : IOException(...)`
  - *(Revision 4, interface as built:* `monetConfig` was added; the managed roots that `ensureSecureDir` secures from the root down are `work`, `privateDir` and `monetConfig`.*)*

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun acceptsSimpleIds() { assertNotNull(CustomizationId.parse("health-panel")); assertNotNull(CustomizationId.parse("a")) }
@Test fun refusesBadIds() = listOf("", "-a", "a-", "A", "a_b", "a/b", "..", "a".repeat(41)).forEach { assertNull(CustomizationId.parse(it), it) }
@Test fun pluginIdHasNoUserWords() { val id = CustomizationId.parse("jira-quick-search")!!
  assertEquals("com.gafner.monet.c." + sha256Hex("jira-quick-search").take(12), id.pluginId)
  assertFalse(id.pluginId.contains("jira")); assertEquals("monet-${id.hash12}.jar", id.jarName) }
@Test fun secureDirIsCreated0700() { assertEquals("rwx------", PosixFilePermissions.toString(paths.ensureSecureDir(tmp.resolve("x")).getPosixFilePermissions())) }
@Test fun secureDirRefusesSymlink() { Files.createSymbolicLink(tmp.resolve("l"), tmp); assertFailsWith<InsecureFolderException> { paths.ensureSecureDir(tmp.resolve("l")) } }
@Test fun secureDirRefusesWrongMode() { val d = tmp.resolve("open").createDirectories(); d.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x")); assertFailsWith<InsecureFolderException> { paths.ensureSecureDir(d) } }
@Test fun secureFileIsCreateNew0600() { val f = tmp.resolve("f"); paths.createSecureFile(f, byteArrayOf(1)); assertEquals("rw-------", PosixFilePermissions.toString(f.getPosixFilePermissions())); assertFailsWith<FileAlreadyExistsException> { paths.createSecureFile(f, byteArrayOf(2)) } }
@Test fun replaceSecureFileGoesThroughTempAndMove() { /* after replace: content new, mode 0600, no *.tmp left */ }
@Test fun sourceDirMustBeARealFolderDirectlyUnderCustomizations() { /* link → null; missing → null; file → null; real folder → path */ }
@Test fun privateRootPerOs() { assertEquals(home.resolve("Library/Application Support/Monet"), privateRootFor("Mac OS X", emptyMap(), home))
  assertEquals(Path("/x/monet"), privateRootFor("Linux", mapOf("XDG_DATA_HOME" to "/x"), home)); assertEquals(home.resolve(".local/share/monet"), privateRootFor("Linux", emptyMap(), home))
  assertEquals(Path("C:/u/AppData/Roaming/Monet"), privateRootFor("Windows 11", mapOf("APPDATA" to "C:/u/AppData/Roaming"), home)) }
// SandboxGuardTest (root light test)
fun testPathsServiceUsesTempRoots() { val p = service<MonetPathsService>().paths; assertTrue(p.work.startsWith(tmpHome)); assertTrue(p.privateDir.startsWith(tmpHome)); assertTrue(p.applied.startsWith(tmpHome)) }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests 'com.gafner.monet.store.*'` → FAIL (unresolved).
- [ ] **Step 3:** Implement. `createSecureFile`: `Files.newByteChannel(file, setOf(CREATE_NEW, WRITE), PosixFilePermissions.asFileAttribute(rw-------))`. `ensureSecureDir`: create with the 0700 attribute; then check with `NOFOLLOW_LINKS`: a directory, not a link, owner = `System.getProperty("user.name")`, mode exactly 0700.
- [ ] **Step 4:** Same command → PASS, 10 tests. `./gradlew :test --no-scan --tests '*SandboxGuardTest*'` → PASS, 3 tests.
- [ ] **Step 5: Commit** `feat(store): customization ids and secure folders`

---

## Task 6: Snapshot copy and hash

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/snapshot/SnapshotCopier.kt`, `.../snapshot/TreeHash.kt`
- Test: `backend/src/test/kotlin/com/gafner/monet/snapshot/SnapshotCopierTest.kt`

**Interfaces:**
- Consumes: `CustomizationId` (Task 5). The copier takes plain paths; Task 14 passes `paths.sourceDirOf(id)` and `applied.newStagingDir(id)`.
- Produces:
  - `data class Snapshot(val id: CustomizationId, val dir: Path, val hash: String, val files: List<String>)`
  - `sealed interface SnapshotResult { data class Ok(val snapshot: Snapshot) : SnapshotResult; data class Refused(val path: String, val reason: String) : SnapshotResult }`
  - `class SnapshotCopier(maxFiles: Int = 2000, maxBytes: Long = 20L shl 20, timeout: Duration = 30.seconds, afterEachFile: (String) -> Unit = {}) { suspend fun copy(source: Path, target: Path, id: CustomizationId): SnapshotResult }` — `afterEachFile` is a test hook.
  - `object TreeHash { fun of(root: Path): String }` — SHA-256 over sorted `(relativePath, length, content)` records, each field length-prefixed.

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun copiesRegularTree() { /* plugin.xml + src/A.kt + resources/icons/a.svg */ val ok = copy() as Ok; assertEquals(TreeHash.of(ok.snapshot.dir), ok.snapshot.hash); assertEquals(3, ok.snapshot.files.size) }
@Test fun refusesSymlink() { Files.createSymbolicLink(src.resolve("src/L.kt"), outside); assertEquals("src/L.kt", (copy() as Refused).path) }
@Test fun refusesHardLink() { Files.createLink(src.resolve("src/H.kt"), outsideFile); assertContains((copy() as Refused).reason, "hard link") }
@Test fun refusesFifoWithoutHanging() = runTest(timeout = 5.seconds) { ProcessBuilder("mkfifo", src.resolve("src/p").toString()).start().waitFor(); assertIs<Refused>(copy()) }
@Test fun refusesTooManyFiles() { /* 2001 files */ assertContains((copy() as Refused).reason, "2000") }
@Test fun refusesTooLarge() { /* one 21 MB file */ assertContains((copy() as Refused).reason, "20 MB") }
@Test fun timesOut() = runBlocking<Unit> { /* afterEachFile = { Thread.sleep(50) }, timeout 100 ms, 10 files → Refused, reason contains "time" (wall clock: runTest's virtual time never moves during Thread.sleep) */ }
@Test fun refusesForbiddenResources() = listOf("resources/META-INF/plugin.xml", "resources/x/Evil.class", "resources/lib/x.jar", "resources/META-INF/main.kotlin_module", "resources/other.xml").forEach { /* fresh tree with that file → Refused naming it */ }
@Test fun allowsThemeAndBundleResources() { /* resources/META-INF/my.theme.json, resources/messages/B.properties → Ok */ }
@Test fun hashDiffersWhenPathDiffers() { /* a/b containing "x" vs ab containing "x" */ assertNotEquals(TreeHash.of(t1), TreeHash.of(t2)) }
@Test fun hashMatchesCopiedTreeNotLiveTree() {
  // the hook rewrites one file not yet copied and one already copied, while the copy runs
  val ok = copierWithHook { rel -> if (rel == "src/A.kt") { src.resolve("src/B.kt").writeText("changed-before"); src.resolve("src/A.kt").writeText("changed-after") } }.copy(src, dst, id) as Ok
  assertEquals(TreeHash.of(ok.snapshot.dir), ok.snapshot.hash); assertNotEquals(TreeHash.of(src), ok.snapshot.hash)
  assertEquals("original-A", ok.snapshot.dir.resolve("src/A.kt").readText()) }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests '*SnapshotCopierTest*'` → FAIL.
- [ ] **Step 3:** Implement with a recursive walk that lists each directory with `Files.newDirectoryStream(dir)` and visits its entries **sorted by name** (so the hook test sees `src/A.kt` before `src/B.kt` on every file system), never following links; the time limit is checked against `TimeSource.Monotonic` (wall clock) before each file, not with `withTimeout`; per entry `readAttributes<PosixFileAttributes>(NOFOLLOW_LINKS)`; refuse non-regular/non-directory; refuse `Files.getAttribute(p, "unix:nlink", NOFOLLOW_LINKS) as Int > 1`; never open a non-regular file; open with `NOFOLLOW_LINKS`; hash the **copied** tree after the copy.
- [ ] **Step 4:** Same command → PASS, 11 tests.
- [ ] **Step 5: Commit** `feat(snapshot): link-safe copy with limits and a path-aware tree hash`

---

## Task 7: Descriptor rules

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/descriptor/DescriptorRules.kt`
- Test: `backend/src/test/kotlin/com/gafner/monet/descriptor/DescriptorRulesTest.kt`

**Interfaces:**
- Consumes: `CustomizationId`.
- Produces:
  - `data class DescriptorContext(val id: CustomizationId, val version: Int, val ideBranch: String, val availablePlugins: Set<String>, val availableModules: Set<String>, val composeEnabled: Boolean)`
  - `sealed interface DescriptorResult { data class Ok(val xml: String, val name: String, val declaredPlugins: List<String>, val declaredModules: List<String>, val extensions: List<ExtensionUse>, val listeners: List<String>, val toolWindowIds: List<String>, val actionIds: List<String>) : DescriptorResult; data class Invalid(val problems: List<String>) : DescriptorResult }`
  - `data class ExtensionUse(val qualifiedName: String, val implementation: String?, val attributes: Map<String, String>, val runsOnItsOwn: Boolean)`
  - `object DescriptorRules { fun apply(rawXml: String, ctx: DescriptorContext): DescriptorResult }`; every refusal message starts with `"refused: "`.
  - `val REFUSED_EXTENSION_POINTS = setOf("com.intellij.httpRequestHandler", "com.intellij.jbProtocolCommand", "com.intellij.appStarter")`
  - `val COMPOSE_MODULES = listOf("intellij.libraries.compose.runtime.desktop", "intellij.libraries.compose.foundation.desktop", "intellij.libraries.skiko", "intellij.platform.compose", "intellij.platform.jewel.foundation", "intellij.platform.jewel.ui", "intellij.platform.jewel.ideLafBridge")`

- [ ] **Step 1: Write the failing tests** (each case is a complete, well-formed descriptor; the base descriptor without the case is `Ok`)

```kotlin
@Test fun baseIsOk() { assertIs<Ok>(apply(base)) }
@Test fun setsEngineFields() { val ok = apply(base) as Ok
  assertContains(ok.xml, "<id>com.gafner.monet.c.${id.hash12}</id>"); assertContains(ok.xml, "<version>7</version>")
  assertContains(ok.xml, """since-build="263""""); assertContains(ok.xml, """until-build="263.*""""); assertContains(ok.xml, """strict-until-build="263.*"""")
  assertContains(ok.xml, "<name>Customization: Health Panel</name>"); assertContains(ok.xml, "<vendor>Monet</vendor>") }
@Test fun addsPlatformDependencyWhenMissing() { assertContains((apply(noDeps) as Ok).xml, """<plugin id="com.intellij.modules.platform"/>""") }
@Test fun overridesClaudesIdAndVersion() { val ok = apply(base.replace("<name>", "<id>com.gafner.monet</id><version>99</version><name>")) as Ok; assertFalse(ok.xml.contains("com.gafner.monet<")); assertFalse(ok.xml.contains("<version>99")) }
@Test fun refusesEachForbiddenConstruct() = mapOf(
  withChild("""<xi:include xmlns:xi="http://www.w3.org/2001/XInclude" href="x.xml"/>""") to "xi:include",
  withChild("""<depends optional="true" config-file="x.xml">com.intellij.modules.lang</depends>""") to "config-file",
  withChild("""<content><module name="x"/></content>""") to "content",
  withChild("""<module value="com.example.alias"/>""") to "module value",
  withRootAttr("""package="a.b"""") to "package",
  withChild("""<incompatible-with>com.example</incompatible-with>""") to "incompatible-with",
  withChild("""<product-descriptor code="X" release-date="20260101" release-version="1"/>""") to "product-descriptor",
  withRootAttr("""require-restart="true"""") to "require-restart",
  withRootAttr("""implementation-detail="true"""") to "implementation-detail",
  withRootAttr("""use-idea-classloader="true"""") to "use-idea-classloader",
  withRootAttr("""foo="x"""") to "foo",   // §6.1: any attribute on <idea-plugin>
  withChild("""<application-components><component><implementation-class>a.B</implementation-class></component></application-components>""") to "application-components",
  withChild("""<project-components><component><implementation-class>a.B</implementation-class></component></project-components>""") to "project-components",
  withChild("""<actions><group text="x"/></actions>""") to "group without id",
  withExtension("""<applicationService serviceImplementation="a.B" overrides="true"/>""") to "overrides",
  withExtension("""<httpRequestHandler implementation="a.B"/>""") to "httpRequestHandler",
  withExtension("""<jbProtocolCommand implementation="a.B"/>""") to "jbProtocolCommand",
  withExtension("""<appStarter implementation="a.B"/>""") to "appStarter",
).forEach { (xml, named) -> val p = (apply(xml) as Invalid).problems; assertTrue(p.any { it.startsWith("refused: ") && it.contains(named) }, "$named → $p") }
@Test fun refusesDoctypeAndEntities() { val p = (apply("""<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><idea-plugin><name>&e;</name></idea-plugin>""") as Invalid).problems; assertTrue(p.single().startsWith("refused: DOCTYPE")) }
@Test fun refusesDependencyOnAnotherCustomization() { /* <plugin id="com.gafner.monet.c.abcdef123456"/> → "refused: dependency on another customization" */ }
@Test fun missingDependencyRefusedByName() { val r = apply(depOn("org.jetbrains.kotlin"), ctx.copy(availablePlugins = setOf("com.intellij.modules.platform"))) as Invalid; assertTrue(r.problems.single().contains("org.jetbrains.kotlin")) }
@Test fun composeDisabledRefused() { assertContains((apply(composeBase, ctx.copy(composeEnabled = false)) as Invalid).problems.single(), "Compose UI plugin is disabled") }
@Test fun marksRunsOnItsOwn() { val ok = apply(withListenerAndPostStartup) as Ok
  assertEquals(listOf("a.L"), ok.listeners); assertTrue(ok.extensions.single { it.qualifiedName == "com.intellij.postStartupActivity" }.runsOnItsOwn) }
@Test fun collectsToolWindowAndActionIds() { /* toolWindow id="Health" + action id="x.say" → toolWindowIds == ["Health"], actionIds == ["x.say"] */ }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests '*DescriptorRulesTest*'` → FAIL.
- [ ] **Step 3:** Implement with `DocumentBuilderFactory` (`setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)`, `isXIncludeAware = false`, `isExpandEntityReferences = false`, namespace aware). A DOCTYPE gives `"refused: DOCTYPE …"`; any other parse error `"refused: not well-formed XML: …"`. Walk the DOM against the §6.1 allowlist; write the result with a `Transformer`. "Runs on its own": every listener, and extensions named `postStartupActivity`, `backgroundPostStartupActivity`, `applicationService`/`projectService` with `preload`.
- [ ] **Step 4:** Same command → PASS, 11 tests.
- [ ] **Step 5: Commit** `feat(descriptor): allowlist rewrite of customization descriptors`

---

## Task 8: Gateway, part A — install, uninstall, and the swap proof

The first tests here are the proof §11 requires. **If `testReplacesInstalledVersionLive` or `testReplacesWhileOldClassloaderIsHeld` cannot pass, stop and tell Jonathan** (§11: then §6.1 changes to loading from our own folder).

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/gateway/PlatformGateway.kt` (interface + DTOs), `.../gateway/Platform263Gateway.kt` (`class Platform263Gateway : PlatformGateway`, no-arg constructor, a plain class: the engine holds one, each light test one; the only file in `gateway/` importing `com.intellij.ide.plugins.*` internals — `engine/PlatformUiQuiescer.kt` (Task 16) may import them too, Global Constraints)
- Modify: `src/test/kotlin/com/gafner/monet/testing/MonetLightTestCase.kt`: `protected val gw: Platform263Gateway` (a fresh instance per test, so its in-memory staged list dies with the test); `tearDown` also deletes the IDE's startup action script that `installAfterRestart` writes (`StartupActionScriptManager`'s file under `PathManager.getStartupScriptDir()`; confirm the name in 263)
- Create: `src/test/kotlin/com/gafner/monet/testing/TestPluginJars.kt` (builds `monet-<hash12>.jar` with a given `META-INF/plugin.xml` and optional Java classes compiled with `javax.tools.ToolProvider.getSystemJavaCompiler()` from the test JDK)
- Test: `src/test/kotlin/com/gafner/monet/gateway/GatewayInstallTest.kt` (`MonetLightTestCase`)

**Interfaces:**
- Produces:

```kotlin
interface PlatformGateway {
  fun readDescriptor(jar: Path): PluginInfo?                     // loadDescriptor(jar, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)
  fun loaded(pluginId: String): PluginInfo?                      // enabled and loaded only
  fun classLoaderOf(pluginId: String): ClassLoader?
  fun isDisabled(pluginId: String): Boolean                      // PluginEnabler.HEADLESS / DisabledPluginsState
  fun reasonCannotLoad(jar: Path): String?                       // DynamicPlugins.validateCanLoadWithoutRestart
  fun reasonCannotUnload(pluginId: String): String?              // DynamicPlugins.validateCanUnloadWithoutRestart
  suspend fun uninstall(pluginId: String): UninstallResult       // PluginInstaller.uninstallDynamicPlugin, on EDT
  suspend fun installAndLoad(jar: Path): InstallResult           // see Step 3
  fun stageForRestart(jar: Path, replacing: String?)             // PluginInstaller.installAfterRestart + our own staged list
  fun stagedByUs(): List<String>
  fun installedJar(pluginId: String): Path?                      // pluginsDir()/monet-<hash12>.jar if present, loaded or not
  fun installedCustomizations(): List<PluginInfo>                // every com.gafner.monet.c.* descriptor in pluginsDir(), loaded or not
  fun pluginsDir(): Path
  // Task 9 adds: preflight, compileClasspath, extensionPoint, errorsOf, assignUpdateSource, updateSourceOf,
  //              availablePluginIds, availableModuleNames, composeEnabled, ideBranch
}
data class PluginInfo(val id: String, val version: String, val name: String, val path: Path, val extensionNames: List<String>)
enum class UninstallResult { UNINSTALLED, NEEDS_RESTART, NOT_INSTALLED }
sealed interface InstallResult { data object Loaded : InstallResult; data object Disabled : InstallResult; data class NeedsRestart(val reason: String) : InstallResult }
```

- [ ] **Step 1: Write the failing tests.** Jars: `plugin.xml` with `<dependencies><plugin id="com.intellij.modules.platform"/></dependencies>`, a `notificationGroup` extension, and Java class `t.V` with `public static String v() { return "<n>"; }`. **v1, v2 and v3 have the same file name** `monet-<hash12>.jar`. Every test id is added to `testPluginIds`. `callV()` loads `t.V` through `gw.classLoaderOf(ID)` and calls `v()`.

```kotlin
fun testReadDescriptorOfBuiltJar() { assertEquals(ID, gw.readDescriptor(v1)!!.id) }
fun testInstallsAndLoadsFreshJar() { run { assertEquals(InstallResult.Loaded, gw.installAndLoad(v1)); assertEquals("1", callV()) } }
fun testReplacesInstalledVersionLive() { run {
  gw.installAndLoad(v1); val p = gw.installedJar(ID)!!; val cl1 = gw.classLoaderOf(ID)
  assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID)); assertFalse(p.exists()); assertNull(gw.loaded(ID))
  assertEquals(InstallResult.Loaded, gw.installAndLoad(v2)); assertEquals("2", callV()); assertNotSame(cl1, gw.classLoaderOf(ID))
  gw.uninstall(ID); assertEquals(InstallResult.Loaded, gw.installAndLoad(v3)); assertEquals("3", callV()) } }
fun testReplacesWhileOldClassloaderIsHeld() { run { gw.installAndLoad(v1); val held = gw.classLoaderOf(ID)!!.loadClass("t.V")
  gw.uninstall(ID); assertEquals(InstallResult.Loaded, gw.installAndLoad(v2)); assertEquals("2", callV()); assertEquals("1", held.getMethod("v").invoke(null)) } }
fun testInstallWhileOldLoadedRefusesWithoutTouchingTheJar() { run { gw.installAndLoad(v1); val before = gw.installedJar(ID)!!.readBytes()
  assertIs<InstallResult.NeedsRestart>(gw.installAndLoad(v2)); assertContentEquals(before, gw.installedJar(ID)!!.readBytes()); assertEquals("1", callV()) } }
fun testDisabledIdIsCopiedNotLoaded() { run { gw.installAndLoad(v1); gw.uninstall(ID); DisabledPluginsState.setEnabledState(setOf(PluginId.getId(ID)), false)
  assertEquals(InstallResult.Disabled, gw.installAndLoad(v2)); assertNull(gw.loaded(ID)); assertTrue(gw.installedJar(ID)!!.exists()); assertTrue(gw.isDisabled(ID)) } }
fun testFreshDisabledIdBehaviourIsPinned() { run { /* id never installed, disabled first: call the platform directly and assert what 263 does (loads and re-enables); a platform change shows up here */ } }
fun testReasonForComponents() { assertContains(gw.reasonCannotLoad(jarWith("<application-components><component><implementation-class>t.V</implementation-class></component></application-components>"))!!, "component", ignoreCase = true) }
fun testReasonForNonDynamicExtensionPoint() { /* a jar using an extension point the 2026.3.1 install declares without dynamic="true" (find one in the lib/*.jar descriptors; record which) → non-null reason naming it */ }
fun testInstalledCustomizationsListsUnloadedJars() { run { gw.installAndLoad(v1); gw.uninstall(ID); copyIntoPluginsDir(v2); assertEquals(listOf(ID), gw.installedCustomizations().map { it.id }) } }
```

`testFreshDisabledIdBehaviourIsPinned` and `testReasonForNonDynamicExtensionPoint` have no expected value yet: run the call once, write the observed 263 result (and, for the second, the name of the first non-dynamic extension point found in the 2026.3.1 `lib/*.jar` descriptors) into the test as a literal, and into findings §18.

- [ ] **Step 2:** `./gradlew :test --no-scan --tests '*GatewayInstallTest*'` → FAIL (unresolved).
- [ ] **Step 3:** Implement `Platform263Gateway`:
  - `installAndLoad(jar)`: if `loaded(id) != null` → `NeedsRestart("an older version is still loaded")` **without calling the platform** (the platform would overwrite the open jar before refusing). If `isDisabled(id)` → copy the jar into `pluginsDir()` and return `Disabled`. Else `withContext(Dispatchers.EDT) { PluginInstaller.installAndLoadDynamicPlugin(jar, descriptor) }`; on true return `Loaded` only if `loaded(id) != null`, else `Disabled`; on false → `NeedsRestart("the IDE asked for a restart")`.
  - `uninstall(id)`: `PluginInstaller.uninstallDynamicPlugin(descriptor)` on EDT; true → `UNINSTALLED`, false → `NEEDS_RESTART`; not installed → `NOT_INSTALLED`.
  - `stageForRestart`: `PluginInstaller.installAfterRestart(descriptor, jar, existing, false)` and add the id to our own staged list (in memory here; Task 14 persists it through `AppliedStore.markPending`).
  - Callers wrap EDT-bound calls in a timeout (Task 14). Rethrow `CancellationException`/`ProcessCanceledException`.
- [ ] **Step 4:** Same command → PASS, 10 tests. Write the outcome of the two proof tests and of `testFreshDisabledIdBehaviourIsPinned` into findings §18.
- [ ] **Step 5: Commit** `feat(gateway): install/uninstall through the platform, with the live-replace proof`

---

## Task 9: Gateway, part B — pre-flight, classpath, extension points, errors, update source

**Files:**
- Modify: `PlatformGateway.kt`, `Platform263Gateway.kt`
- Test: `src/test/kotlin/com/gafner/monet/gateway/GatewayQueryTest.kt` (`MonetLightTestCase`)

**Interfaces:**
- Consumes: `TestPluginJars`, `MonetLightTestCase.gw` (Task 8).
- Produces (added to `PlatformGateway`):

```kotlin
suspend fun preflight(newJar: Path, replacing: String?): Preflight
fun compileClasspath(declaredPlugins: List<String>, declaredModules: List<String>): ClasspathResult
fun extensionPoint(qualifiedName: String): ExtensionPointInfo?
fun errorsOf(pluginId: String, since: Instant): List<AttributedError>
fun assignUpdateSource(pluginId: String): Boolean                      // false when the feature is off
fun updateSourceOf(pluginId: String): String?
fun availablePluginIds(): Set<String>                                  // loaded, minus every id in DisabledPluginsState (loaded but disabled on disk counts as missing)
fun availableModuleNames(): Set<String>                                // enabled modules only
fun composeEnabled(): Boolean
fun ideBranch(): String                                                // "263"
sealed interface Preflight { data object Clear : Preflight; data class RestartNeeded(val otherPlugins: List<String>, val reason: String) : Preflight }
data class ClasspathResult(val jars: List<Path>, val unresolved: List<String>)
data class ExtensionPointInfo(val name: String, val dynamic: Boolean, val beanOrInterface: String, val declaredBy: String)
@Serializable data class AttributedError(val timeMillis: Long, val message: String, val stack: String)   // epoch millis: Task 19 serializes it
```

- [ ] **Step 1: Write the failing tests**

```kotlin
fun testPreflightClearForPlainPlugin() { run { assertEquals(Preflight.Clear, gw.preflight(v1, null)) } }
fun testPreflightRestartWhenAnotherPluginWouldChange() { run { gw.installAndLoad(other); DisabledPluginsState.setEnabledState(setOf(PluginId.getId(OTHER)), false)   // loaded but disabled on disk
  val p = gw.preflight(v1, null) as Preflight.RestartNeeded; assertTrue(OTHER in p.otherPlugins) } }
fun testPreflightRestartWhenWeStagedSomething() { run { gw.stageForRestart(v9, null); assertIs<Preflight.RestartNeeded>(gw.preflight(v1, null)) } }
fun testPreflightRestartWhenAnyoneStagedAnInstall() { run { PluginInstaller.installAfterRestart(otherDescriptor, otherJar, null, false)   // not through our gateway
  assertIs<Preflight.RestartNeeded>(gw.preflight(v1, null)) } }
fun testPreflightRestartWhenIdeFlagSet() { run { InstalledPluginsState.getInstance().isRestartRequired = true; assertIs<Preflight.RestartNeeded>(gw.preflight(v1, null)) } }
fun testClasspathHasCoreAndDeclaredModuleOnly() { val cp = gw.compileClasspath(listOf("com.intellij.modules.platform"), listOf("intellij.platform.jewel.ui"))
  assertTrue(cp.unresolved.isEmpty()); assertTrue(cp.jars.any { it.toString().contains("jewel") })
  assertFalse(cp.jars.any { it.fileName.toString().contains("searchEverywhere") }) }
fun testUnknownModuleIsUnresolved() { assertEquals(listOf("no.such.module"), gw.compileClasspath(emptyList(), listOf("no.such.module")).unresolved) }
fun testExtensionPointDynamicFlag() { assertTrue(gw.extensionPoint("com.intellij.toolWindow")!!.dynamic); assertNull(gw.extensionPoint("com.intellij.noSuchThing")) }
fun testErrorsAttributedToPlugin() { run { gw.installAndLoad(v1); val t = throwFrom(gw.classLoaderOf(ID)!!)   // a throwable whose top frame is in t.V
  MessagePool.getInstance().addErrorMessage(LogMessage(t, null, emptyList())); MessagePool.getInstance().awaitPendingJobs()   // check the exact constructor in 263
  assertEquals(1, gw.errorsOf(ID, Instant.EPOCH).size); assertTrue(gw.errorsOf(OTHER, Instant.EPOCH).isEmpty()) } }
fun testUpdateSourceIsSkippedWhenFeatureOff() { assertFalse(gw.assignUpdateSource(ID)) }
fun testUpdateSourceIsStoredWhenFeatureOn() { run { Registry.get("platform.enable.plugin.update.source.feature").setValue(true, testRootDisposable)
  gw.installAndLoad(v1); assertTrue(gw.assignUpdateSource(ID)); assertNotNull(gw.updateSourceOf(ID)) } }   // if the service refuses in light-test mode, record it and move this case to Task 23
fun testAvailablePluginsExcludeDisabled() { run { gw.installAndLoad(other); assertTrue(OTHER in gw.availablePluginIds())   // control: loaded and enabled
  DisabledPluginsState.setEnabledState(setOf(PluginId.getId(OTHER)), false); assertNotNull(gw.loaded(OTHER)); assertFalse(OTHER in gw.availablePluginIds()) } }   // still loaded, disabled; tearDown uninstalls
```

- [ ] **Step 2:** `./gradlew :test --no-scan --tests '*GatewayQueryTest*'` → FAIL.
- [ ] **Step 3:** Implement:
  - `preflight`: `RestartNeeded` if (a) `stagedByUs()` is not empty, (b) the IDE's startup action script has pending commands (`StartupActionScriptManager`; confirm the 263 API for reading it, else check the script file under `PathManager.getStartupScriptDir()`), or (c) `InstalledPluginsState.getInstance().isRestartRequired`. Otherwise `DynamicPlugins.checkCanReconfigureWithoutRestart(addNewCustomPlugins = listOf(newDescriptor), forceRemovePlugins = listOfNotNull(oldDescriptor), extraStateValidator = { state -> /* collect ids whose loaded state would change, other than ours; fail if any */ }, pretendEnabled = emptyList(), pretendDisabled = emptyList())`; false → `RestartNeeded(collected, reason)`.
  - `compileClasspath`: core jars = `product-info.json` `launch[0].bootClassPathJarNames` resolved against `PathManager.getHomePath()/lib`; a declared module → `pluginSet.findEnabledModule(PluginModuleId(name, PluginModuleId.JETBRAINS_NAMESPACE))?.ownClassPath` (unresolved if null), plus its own `<dependencies>` transitively; a declared plugin → its `ownClassPath` plus its embedded content modules' `ownClassPath`, falling back to `pluginPath/lib/*.jar`. `com.intellij.modules.platform` adds nothing beyond the core jars.
  - `extensionPoint`: `ApplicationManager.getApplication().extensionArea.getExtensionPointIfRegistered<Any>(name)`, cast to the platform's extension point implementation for the `dynamic` flag and the bean class (internal; here only).
  - `errorsOf`: `MessagePool.getInstance().getFatalErrors(true, true)` where `PluginUtil.getInstance().findPluginId(message.throwable)` equals the id and the time is ≥ `since`.
  - `assignUpdateSource`: only if `PluginUpdateSourceService.isFunctionalitySupported()`; `setPluginUpdateSourceId(PluginId.getId(id), createCustomRepositoryPluginUpdateSourceId("updates.monet.invalid"))`.
- [ ] **Step 4:** Same command → PASS, 12 tests (or 11, with the update-source move recorded).
- [ ] **Step 5: Commit** `feat(gateway): pre-flight, declared-only classpath, extension points, errors, update source`

---

## Task 10: Compiler runner

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/compiler/Compiler.kt` (interface + DTOs), `.../compiler/CompilerLocator.kt`, `.../compiler/KotlinCompilerRunner.kt`, `.../compiler/CompilerMessages.kt`
- Test: `backend/src/test/kotlin/com/gafner/monet/compiler/CompilerMessagesTest.kt` (unit), `src/test/kotlin/com/gafner/monet/compiler/KotlinCompilerRunnerTest.kt` (light)
- Modify: `src/test/kotlin/com/gafner/monet/testing/MonetLightTestCase.kt`: `protected suspend fun waitUntil(max: Duration, cond: () -> Boolean)` (polls every 50 ms, fails the test after `max`); `protected fun childJavaWithK2JVMCompilerAlive(): Boolean` (`ProcessHandle.current().descendants()` has a live process whose command line contains `K2JVMCompiler`)

**Interfaces:**
- Consumes: `ClasspathResult` (Task 9).
- Produces:
  - `fun interface Compiler { suspend fun compile(req: CompileRequest): CompileResult }`
  - `class CompilerLocator(pluginPath: Path) { fun compilerJars(): List<Path> /* compiler/*.jar except kotlin-compose-compiler-plugin-embeddable-*.jar; IllegalStateException naming the compiler folder if empty */; fun composePluginJar(): Path; fun javaHome(): Path /* System.getProperty("java.home") */ }`
  - `data class CompileRequest(val sources: Path, val classpath: List<Path>, val out: Path, val compose: Boolean, val timeout: Duration = 120.seconds)`
  - `sealed interface CompileResult { data class Ok(val classesDir: Path, val millis: Long) : CompileResult; data class Failed(val errors: List<CompileError>) : CompileResult; data class TimedOut(val after: Duration) : CompileResult }`
  - `@Serializable data class CompileError(val file: String, val line: Int, val column: Int, val message: String)` (Task 19 serializes it)
  - `class KotlinCompilerRunner(locator: CompilerLocator) : Compiler`
  - `object CompilerMessages { fun parse(output: String): List<CompileError> }` — the compiler's default plain format `path:line:column: error: message`.

- [ ] **Step 1: Write the failing tests**

```kotlin
// unit
@Test fun parsesPlainErrors() { val e = CompilerMessages.parse("/s/A.kt:2:18: error: Type mismatch\n").single(); assertEquals(CompileError("/s/A.kt", 2, 18, "Type mismatch"), e) }
@Test fun ignoresWarnings() { assertTrue(CompilerMessages.parse("/s/A.kt:1:1: warning: x\n").isEmpty()) }
// light
fun testLocatorFindsBundledCompiler() { val jars = locator.compilerJars(); assertTrue(jars.isNotEmpty()); assertTrue(jars.any { it.name == "kotlin-compiler-embeddable-2.4.21.jar" }); assertTrue(jars.all { it.startsWith(ourPluginPath()) }); assertTrue(jars.none { it.name.startsWith("kotlin-compose-compiler") }) }
fun testLocatorThrowsWhenCompilerFolderEmpty() { val empty = Files.createTempDirectory("p").also { it.resolve("compiler").createDirectories() }; assertContains(assertFailsWith<IllegalStateException> { CompilerLocator(empty).compilerJars() }.message!!, "compiler") }
fun testCompilerNotLoadableFromOurClassloader() { assertTrue(ourPluginPath().resolve("compiler/kotlin-compiler-embeddable-2.4.21.jar").exists())
  assertFailsWith<ClassNotFoundException> { ourPluginClassLoader().loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler") } }
fun testCompilesPlainKotlin() { run { assertIs<CompileResult.Ok>(runner.compile(req("class A { fun f() = 1 }"))) } }
fun testErrorCarriesFileAndLine() { run { val e = (runner.compile(req("class A {\n  fun f(): Int = \"x\"\n}")) as CompileResult.Failed).errors.single(); assertEquals("A.kt", Path(e.file).name); assertEquals(2, e.line) } }
fun testComposeTransformRuns() { run { val ok = runner.compile(composeReq()) as CompileResult.Ok; assertTrue(ok.classesDir.walk().any { it.name.startsWith("ComposableSingletons") }) } }
fun testNonComposeCompileDoesNotRunComposePlugin() { run { /* compose=false with Compose sources on the classpath → no ComposableSingletons generated */ } }
fun testUndeclaredOptionalModuleDoesNotCompile() { run { val src = "import <a class only in intellij.platform.searchEverywhere, confirmed in 263>\nclass A(val p: <it>? = null)"
  val failed = runner.compile(req(src, gw.compileClasspath(listOf("com.intellij.modules.platform"), emptyList()).jars)) as CompileResult.Failed; assertTrue(failed.errors.any { it.message.contains("<simple name>") })
  assertIs<CompileResult.Ok>(runner.compile(req(src, gw.compileClasspath(listOf("com.intellij.modules.platform"), listOf("intellij.platform.searchEverywhere")).jars))) } }
fun testCancelKillsProcess() { run { val job = launch { runner.compile(slowReq()) }; waitUntil(5.seconds) { childJavaWithK2JVMCompilerAlive() }; job.cancelAndJoin(); waitUntil(5.seconds) { !childJavaWithK2JVMCompilerAlive() } } }
fun testTimeoutKillsAndReportsTimedOut() { run { assertIs<CompileResult.TimedOut>(runner.compile(slowReq().copy(timeout = 2.seconds))); assertFalse(childJavaWithK2JVMCompilerAlive()) } }
```

`testUndeclaredOptionalModuleDoesNotCompile`'s placeholders: pick a public class from the `intellij.platform.searchEverywhere` module's jar in the 2026.3.1 install that is not in any core jar, write its fully qualified name, its simple name and a field of its type into the test as literals, and record the class in the ledger.

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests '*CompilerMessagesTest*'` and `./gradlew :test --no-scan --tests '*KotlinCompilerRunnerTest*'` → both FAIL.
- [ ] **Step 3:** Implement: `GeneralCommandLine(javaHome/bin/java, "-Xmx2g", "-cp", compilerJars.joinToString(File.pathSeparator), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-jdk-home", javaHome, "-jvm-target", "21", (if compose) "-Xplugin=" + composePluginJar, "-classpath", cp, "-d", out, sources)`; run with `CapturingProcessHandler` under `withTimeoutOrNull`; `destroyProcess()` on cancel and timeout. `slowReq` = a large generated source. The spike's exact command line is `build.sh.txt`.
- [ ] **Step 4:** Same two commands → PASS, 2 tests (`:backend:test`) and 10 tests (`:test`). Record compile times.
- [ ] **Step 5: Commit** `feat(compiler): out-of-process Kotlin/Compose compile with errors, timeout and cancel`

---

## Task 11: Packager and the Compose load proof

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/engine/PluginPackager.kt`
- Test: `src/test/kotlin/com/gafner/monet/engine/PluginPackagerTest.kt`, `src/test/kotlin/com/gafner/monet/engine/ComposeLoadProofTest.kt` (both light)

**Interfaces:**
- Consumes: `DescriptorResult.Ok` (Task 7), `CompileResult.Ok` (Task 10), `Snapshot` (Task 6), `PlatformGateway.readDescriptor`, `TestPluginJars`, `MonetLightTestCase.gw` (Task 8).
- Produces: `class PluginPackager(gw: PlatformGateway) { fun pack(id: CustomizationId, descriptor: DescriptorResult.Ok, classes: Path, snapshot: Snapshot, outDir: Path): PackResult }` writing `outDir/monet-<hash12>.tmp.jar` first (the IDE's loader reads only `*.jar` names), then moving it to `outDir/monet-<hash12>.jar` (revision 4: the temporary name as built); `pack` is blocking (file I/O): callers run it on `Dispatchers.IO`; `sealed interface PackResult { data class Ok(val jar: Path) : PackResult; data class Mismatch(val reason: String) : PackResult }`.

- [ ] **Step 1: Write the failing tests**

```kotlin
fun testJarHasDescriptorClassesAndAllowedResourcesOnly() { /* entries == {META-INF/plugin.xml} ∪ class files ∪ snapshot resources/** (relative to resources/) */ }
fun testReadBackIdMustMatch() { /* a descriptor Ok whose xml was tampered to another <id> after the rules → Mismatch containing "id" */ }
fun testNoDuplicateEntries() { /* a resource path equal to a class path → Mismatch "duplicate"; the copier refuses .class under resources/, so build the Snapshot and DescriptorResult.Ok by hand */ }
fun testJarNameIsStable() { assertEquals(id.jarName, (pack() as PackResult.Ok).jar.name) }
fun testComposeCustomizationLoadsRendersAndIsCollected() { run {
  // a Compose class with @Composable fun Hello() and a plain fun renderOnce(): Int that composes it once off screen
  // (ImageComposeScene if the bundled Compose has it, otherwise a composition with a no-op applier — record which)
  val jar = buildCompose(); assertEquals(InstallResult.Loaded, gw.installAndLoad(jar)); assertTrue(callRenderOnce() > 0)
  val loader = GCWatcher.tracking(gw.classLoaderOf(ID)); gw.uninstall(ID); loader.ensureCollectedWithinTimeout(10_000) } }   // com.intellij.util.ref.GCWatcher
```

- [ ] **Step 2:** `./gradlew :test --no-scan --tests '*PluginPackagerTest*' --tests '*ComposeLoadProofTest*'` → FAIL.
- [ ] **Step 3:** Implement with `JarOutputStream` to `outDir/<jarName>.tmp`, read back with `gw.readDescriptor`, compare the id and the entry set, `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`.
- [ ] **Step 4:** Same command → PASS, 5 tests. If the Compose proof fails, stop and tell Jonathan (the light tier cannot then cover Compose recipes; spec §11).
- [ ] **Step 5: Commit** `feat(engine): packager with read-back check; Compose load proof`

---

## Task 12: Records and the applied store

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/store/RecordStore.kt`, `.../store/AppliedStore.kt`, `.../store/IdeStateFile.kt`
- Test: `backend/src/test/kotlin/com/gafner/monet/store/AppliedStoreTest.kt`, `.../IdeStateFileTest.kt`, `.../RecordStoreUnitTest.kt` (unit); `src/test/kotlin/com/gafner/monet/store/RecordStoreTest.kt` (light)

**Interfaces:**
- Produces:
  - `data class CustomizationRecord(val id: String = "", val name: String? = null, val wanted: Boolean = false, val appliedHash: String? = null, val builtForBranch: String? = null, val lastSeenInstalled: Boolean = false, val version: Int = 0, val contributions: List<ContributionState> = emptyList(), val note: String? = null, val lastLoadedAt: Long = 0, val reconcileState: String? = null)`; `data class ContributionState(val kind: String = "", val name: String = "", val runsOnItsOwn: Boolean = false)`
  - `@Service(Service.Level.APP) @State(name = "MonetRecords", storages = [Storage(StoragePathMacros.NON_ROAMABLE_FILE)]) class RecordStore : SerializablePersistentStateComponent<RecordStore.State>(State())` with `data class State(val records: Map<String, CustomizationRecord> = emptyMap(), val linkAllowed: Boolean? = null)`; `fun get(id: CustomizationId): CustomizationRecord?`, `fun put(r: CustomizationRecord)`, `fun remove(id)`, `fun all()`, `fun nextVersion(id): Int`, `var linkAllowed: Boolean?` (`null` = never asked, or "Not now": serve `/v1/state` only; `false` = switched off: server stopped, run file removed; `true` = allowed) — all through `updateState { it.copy(…) }`. Not declared in XML.
  - `class AppliedStore(root: Path) { fun newStagingDir(id: CustomizationId): Path; fun commit(snapshot: Snapshot, jar: Path): Path /* stores <root>/<hash12>/builds/<treeHash>/{snapshot/, monet-<hash12>.jar}; returns the stored jar */; fun setCurrent(id, hash: String); fun currentJar(id): Path?; fun lastGoodJar(id): Path?; fun currentHash(id): String?; fun snapshotDir(id, hash: String): Path?; fun markInFlight(id, jar: Path); fun inFlight(): List<Pair<CustomizationId, Path>>; fun clearInFlight(id); fun markPending(id, jar: Path); fun pending(): List<Pair<CustomizationId, Path>>; fun clearPending(id); fun drop(id); fun prune(id, keep: Int = 3) }` — markers (`current`, `lastgood`, `inflight`, `pending`) are small files written by `replaceSecureFile`. `setCurrent(id, h)` moves the old `current` hash to `lastgood`; `lastGoodJar` is therefore the build before the current one.
  - `class IdeStateFile(stateDir: Path, ideKey: String) { fun writeOnIds(ids: Set<String>); fun othersHaving(id: String): List<String> }` — `ideKey` = `PathManager.getConfigDir().fileName` (e.g. `IntelliJIdea2026.3`); file `<state>/<ideKey>.json`.

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun commitKeepsPreviousAsLastGood() { store.commit(s1, jar1); store.setCurrent(id, s1.hash); store.commit(s2, jar2); store.setCurrent(id, s2.hash)
  assertEquals(s2.hash, store.currentHash(id)); assertEquals(sha(jar1), sha(store.lastGoodJar(id)!!)) }
@Test fun storedJarKeepsTheStableName() { assertEquals(id.jarName, store.commit(s1, jar1).name) }
@Test fun snapshotIsKeptUnderTheStoreRoot() { store.commit(s1, jar1); assertTrue(store.snapshotDir(id, s1.hash)!!.startsWith(root)) }
@Test fun inFlightIsListedUntilCleared() { store.markInFlight(id, jar); assertEquals(listOf(id to jar), store.inFlight()); store.clearInFlight(id); assertTrue(store.inFlight().isEmpty()) }
@Test fun pendingIsListedUntilCleared() { store.markPending(id, jar); assertEquals(1, store.pending().size); store.clearPending(id); assertTrue(store.pending().isEmpty()) }
@Test fun pruneKeepsThree() { repeat(5) { store.commit(snap(it), jar(it)); store.setCurrent(id, snap(it).hash) }; store.prune(id); assertEquals(3, buildCount(id)); assertNotNull(store.currentJar(id)); assertNotNull(store.lastGoodJar(id)) }
@Test fun otherIdesAreSeen() { IdeStateFile(dir, "RustRover2026.3").writeOnIds(setOf("a")); assertEquals(listOf("RustRover2026.3"), IdeStateFile(dir, "IntelliJIdea2026.3").othersHaving("a")) }
// RecordStoreUnitTest: proves Tasks 14, 15 and 22 may build a RecordStore in plain unit tests (no Application)
@Test fun recordStoreWorksWithoutAnApplication() { val s = RecordStore(); s.put(rec); assertEquals(rec, s.get(id)); assertEquals(1, s.nextVersion(id)) }
// light
fun testRecordRoundTripsThroughState() { records.put(rec); val copy = RecordStore().also { it.loadState(records.state) }; assertEquals(rec, copy.get(id)) }
fun testVersionCounterIncreases() { assertEquals(1, records.nextVersion(id)); assertEquals(2, records.nextVersion(id)) }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests '*AppliedStoreTest*' --tests '*IdeStateFileTest*' --tests '*RecordStoreUnitTest*'` and `./gradlew :test --no-scan --tests '*RecordStoreTest*'` → both FAIL.
- [ ] **Step 3:** Implement. All folders through `MonetPaths.ensureSecureDir`. If `recordStoreWorksWithoutAnApplication` cannot pass (the base class needs the platform at run time), split out `class RecordsModel` (plain: the `State` and every method above) that `RecordStore` delegates to, use `RecordsModel` wherever Tasks 14, 15 and 22 say `RecordStore`, and record it in the ledger.
- [ ] **Step 4:** Same two commands → PASS, 8 tests (`:backend:test`) and 2 tests (`:test`).
- [ ] **Step 5: Commit** `feat(store): per-IDE records, durable applied store with in-flight and pending marks`

---

## Task 13: The report and the engine queue

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/engine/Report.kt`, `.../engine/EngineQueue.kt`
- Test: `backend/src/test/kotlin/com/gafner/monet/engine/EngineQueueTest.kt` (`kotlinx-coroutines-test`)

**Interfaces:**
- Consumes: `CompileError` (Task 10), `AttributedError` (Task 9), both `@Serializable`.
- Produces:

```kotlin
// @Serializable: Task 19 sends these as JSON; field names are the wire names used by connector/contract/
@Serializable enum class Outcome { LOADED, RESTART_NEEDED, BLOCKED, INVALID, COMPILE_FAILED, LOAD_FAILED, REPLACED, DISABLED, ENABLED, REMOVED, NOT_FOUND }
@Serializable data class Contribution(val kind: String, val name: String, val runsOnItsOwn: Boolean)
@Serializable data class Report(val outcome: Outcome, val id: String, val message: String, val name: String? = null,
                  val contributions: List<Contribution> = emptyList(), val errors: List<CompileError> = emptyList(),
                  val problems: List<String> = emptyList(), val waitingPlugins: List<String> = emptyList(),
                  val stack: String? = null, val oldVersionBack: Boolean? = null, val note: String? = null,
                  val loadErrors: List<AttributedError> = emptyList())   // errors the IDE attributed to the new build, read right after its load (Task 14)
@Serializable @JvmInline value class JobId(val value: String)   // JSON: the plain string
enum class JobKind { APPLY, DISABLE, ENABLE, REMOVE, RECONCILE }
data class JobKey(val id: CustomizationId?, val kind: JobKind, val hash: String?, val everywhere: Boolean = false)
sealed interface JobState { data object Queued : JobState; data object Running : JobState; data class Done(val report: Report) : JobState }
class EngineQueue(scope: CoroutineScope, runner: suspend (JobKey) -> Report) {
  fun submit(key: JobKey): JobId
  suspend fun await(job: JobId, max: Duration): JobState
  fun state(job: JobId): JobState?
  fun lastResult(id: CustomizationId): Pair<JobId, Report>?
}
```

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun oneJobAtATime() = runTest { /* runner increments/decrements a counter around delay(); max observed == 1 over 5 jobs on 3 ids */ }
@Test fun sameIdSameHashAttachesWhileRunning() = runTest { val a = q.submit(k("a", "h1")); runCurrent(); assertEquals(a, q.submit(k("a", "h1"))) }
@Test fun attachesToJustFinishedJob() = runTest { val a = q.submit(k("a", "h1")); advanceUntilIdle(); assertEquals(a, q.submit(k("a", "h1"))); assertEquals(1, runnerCalls) }
@Test fun sameIdNewHashWaitsAndReplacesOlderWaiter() = runTest { q.submit(k("a","h1")); runCurrent(); val w1 = q.submit(k("a","h2")); val w2 = q.submit(k("a","h3"))
  assertEquals(Outcome.REPLACED, (q.await(w1, 60.seconds) as JobState.Done).report.outcome); assertEquals(Outcome.LOADED, (q.await(w2, 60.seconds) as JobState.Done).report.outcome); assertEquals(listOf("h1", "h3"), runnerHashes) }
@Test fun disableWaitsForRunningApply() = runTest { q.submit(k("a","h1")); q.submit(JobKey(a, JobKind.DISABLE, null)); advanceUntilIdle(); assertEquals(listOf(JobKind.APPLY, JobKind.DISABLE), runnerKinds) }
@Test fun awaitReturnsCurrentStateAfterMax() = runTest { val j = q.submit(slow); runCurrent(); assertEquals(JobState.Running, q.await(j, 25.seconds)) }
@Test fun jobSurvivesCancelledWaiter() = runTest { val j = q.submit(slow); val w = launch(start = CoroutineStart.UNDISPATCHED) { q.await(j, 25.seconds) }; runCurrent(); w.cancelAndJoin(); assertIs<JobState.Done>(q.await(j, 600.seconds)) }
@Test fun lastResultIsKeptPerId() = runTest { val j = q.submit(k("a","h1")); advanceUntilIdle(); assertEquals(j, q.lastResult(a)!!.first) }
@Test fun secondSessionQueuesBehindBlockedApply() = runTest { /* runner for a: delay(10.seconds) then BLOCKED; b submitted meanwhile; both Done; b's start time ≥ a's end time */ }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests '*EngineQueueTest*'` → FAIL.
- [ ] **Step 3:** Implement with one consumer coroutine in `scope` reading a `Channel<JobId>`, a `Mutex`-guarded job map, and a `CompletableDeferred<Report>` per job; a waiter's cancellation never cancels the job; "just finished" = the last `Done` job for that id with the same hash.
- [ ] **Step 4:** Same command → PASS, 9 tests.
- [ ] **Step 5: Commit** `feat(engine): report type and single job queue with attach and replace rules`

---

## Task 14: The apply pipeline

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/engine/ApplyPipeline.kt`, `.../engine/UiQuiescer.kt`
- Modify: `backend/src/main/kotlin/com/gafner/monet/gateway/PlatformGateway.kt`, `.../gateway/Platform263Gateway.kt`: add `inPluginSetNotLoaded` (below)
- Create: `backend/src/test/kotlin/com/gafner/monet/engine/FakePlatformGateway.kt`, `.../FakeUiQuiescer.kt`, `.../FakeCompiler.kt`
- Test: `backend/src/test/kotlin/com/gafner/monet/engine/ApplyPipelineTest.kt`

**Interfaces:**
- Consumes: Tasks 5–13, as built: `PlatformGateway` with `collidingIds(actionIds, toolWindowIds, replacing)` (Task 9); `CompileResult.Ok/Failed/TimedOut` and `CompileError(file, line, column, message)` whose `file` is the absolute path the compiler printed (the snapshot's), `""` when unlocated (Task 10); `KotlinCompilerRunner.compile` may throw `com.intellij.execution.ExecutionException` or `IOException` when the compiler process cannot start (Task 10); `PluginPackager.pack(...)`: `PackResult.Ok(jar)` / `PackResult.Mismatch(reason)`, blocking, writes `monet-<hash12>.tmp.jar` then moves it (Task 11); `ClasspathResult.unresolved` also holds our own and customization ids and transitive core modules, not only what the descriptor declared (Task 9).
- Gateway calls that do platform work (`uninstall`, `installAndLoad`) are not cancellable once on the EDT (Task 8): after a timeout or cancellation around one, callers re-read `gw.loaded(id)` and `gw.installedJar(id)` and act on what they find, never assume nothing changed.
- Produces:

```kotlin
sealed interface QuietResult { data object Quiet : QuietResult; data class Blocked(val title: String) : QuietResult }
class RestoreToken(val visibleToolWindows: Map<String, List<String>> /* project path → ids */, val openFiles: Map<String, List<String>>)
interface UiQuiescer {
  suspend fun closeOwnedWindows(pluginId: String)                                   // windows whose classes it loaded, including ones our checking tools opened
  suspend fun waitForQuiet(max: Duration): QuietResult                               // Blocked(title) after max; Blocked at once if the Plugins page is open
  suspend fun hideAndClose(pluginId: String, toolWindowIds: List<String>): RestoreToken   // hide its tool windows, close its editor tabs
  suspend fun restore(token: RestoreToken)
  suspend fun afterUninstall(pluginId: String)                                       // after every uninstall of a customization (Task 16: Compose housekeeping)
}
// added to PlatformGateway (and Platform263Gateway: the descriptor is in PluginManagerCore's plugin set and not loaded):
fun inPluginSetNotLoaded(pluginId: String): Boolean   // true for a customization the IDE found disabled at startup (findings §18.20)
class ApplyPipeline(gw: PlatformGateway, compiler: Compiler, packager: PluginPackager, copier: SnapshotCopier,
                    records: RecordStore, applied: AppliedStore, ui: UiQuiescer, paths: MonetPaths, ideState: IdeStateFile,
                    scope: CoroutineScope, quietWait: Duration = 10.seconds) {
  suspend fun apply(id: CustomizationId): Report                       // from the source folder
  suspend fun rebuild(id: CustomizationId, hash: String): Report       // from the applied store's snapshot; never reads the source folder
  suspend fun installApplied(id: CustomizationId, jar: Path = applied.currentJar(id)!!): Report
      // §6.3 steps 3–9 (pre-flight, quiet wait, hide, in-flight mark, swap, verify, rollback, report) for a jar already in the
      // applied store, without snapshot or compile; its build folder name is its hash; a confirmed load sets current to it.
      // Used by Lifecycle.enable (Task 15) and StartupReconciler (Task 22).
  fun currentSourceHash(id: CustomizationId): String?
}
```

Test fakes (in `backend/src/test/.../engine/`; Task 22 extends them):
- `class FakePlatformGateway(pluginsDir: Path) : PlatformGateway` — `val swapCalls: List<String>` (only `"install"` / `"uninstall"`); `val calls: List<String>` (every call as `"<method>:<plugin id>"`, a jar argument recorded by its descriptor's id, e.g. `"assignUpdateSource:com.gafner.monet.c.<hash12>"`); `val extensionPoints: MutableMap<String, ExtensionPointInfo>` (pre-filled, dynamic, with the extension points the test descriptors use, including `com.intellij.toolWindow`); `var reasonCannotLoad: String?`; `var preflight: Preflight`; `var preflightDelay: Duration`; `var uninstallResult: UninstallResult?`; `var nextInstall: InstallResult?` (used once); `var installDelay: Duration`; `var onUninstall: () -> Unit`; `var oldLoaderStaysReachable: Boolean`; `var readBackIdOverride: String?`; `val lastInstalledJar: Path?`; `var collidingIds: List<String>` (returned by `collidingIds`, recorded as `"collidingIds:<replacing>"`); `val lastPreflightReplacing: String?`; `val inPluginSetNotLoaded: MutableSet<String>` (backs the method of that name); `var nextInstallErrors: List<AttributedError>` (attached by the next `installAndLoad`, whatever it returns, and returned by `errorsOf` for that id only until the next `install`/`uninstall` call: 263 attributes errors at query time, Task 9). `readDescriptor(jar)` parses the jar's real `META-INF/plugin.xml` (so the real `PluginPackager` read-back works); installed jars are real files in `pluginsDir`; `classLoaderOf` returns a new `URLClassLoader` per install.
- `class FakeUiQuiescer : UiQuiescer` — `val calls: List<String>` (method names, `afterUninstall` included); `var quiet: QuietResult`; `val lastMax: Duration?`.
- `class FakeCompiler : Compiler` — `var calls: Int`; `var next: CompileResult?` (used once; default `Ok` with an empty classes folder); `var respond: ((CompileRequest) -> CompileResult)?` (used once, before `next`); `var throwNext: Exception?` (thrown once); `val lastRequest: CompileRequest?`.

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun firstApplyInstallsOnly() { assertEquals(Outcome.LOADED, apply().outcome); assertEquals(listOf("install"), gw.swapCalls) }
@Test fun secondApplyUninstallsThenInstalls() { apply(); apply("h2"); assertEquals(listOf("install", "uninstall", "install"), gw.swapCalls) }
@Test fun recordsAfterLoad() { apply(); val r = records.get(id)!!; assertTrue(r.wanted); assertEquals("Health Panel", r.name); assertEquals("263", r.builtForBranch); assertTrue(r.lastSeenInstalled) }
@Test fun invalidStopsBeforeCompile() { /* descriptor with <content> → INVALID, compiler.calls == 0, gw.swapCalls empty */ }
@Test fun unknownExtensionPointIsInvalid() { gw.extensionPoints -= "com.intellij.toolWindow"; assertContains(apply().problems.single(), "com.intellij.toolWindow") }
@Test fun nonDynamicExtensionPointIsInvalidBeforeCompile() { gw.extensionPoints["com.intellij.x"] = ExtensionPointInfo("com.intellij.x", false, "a.B", "core"); val r = apply(usesX); assertEquals(Outcome.INVALID, r.outcome); assertEquals(0, compiler.calls) }
@Test fun reasonCannotLoadAfterPackagingIsInvalid() { gw.reasonCannotLoad = "uses components"; assertEquals(Outcome.INVALID, apply().outcome); assertTrue(gw.swapCalls.isEmpty()) }
@Test fun compileErrorLeavesRunningVersion() { apply(); compiler.next = Failed(listOf(err)); assertEquals(Outcome.COMPILE_FAILED, apply("h2").outcome); assertEquals(listOf("install"), gw.swapCalls) }
@Test fun preflightRestartStagesAndMarksPending() { gw.preflight = RestartNeeded(listOf("x"), "…"); val r = apply(); assertEquals(Outcome.RESTART_NEEDED, r.outcome); assertEquals(listOf("x"), r.waitingPlugins); assertEquals(1, applied.pending().size); assertTrue(gw.swapCalls.none { it == "uninstall" }) }
@Test fun ownWindowsClosedBeforeQuietWait() { apply(); assertEquals(listOf("closeOwnedWindows", "waitForQuiet"), ui.calls.take(2)) }
@Test fun quietWaitUsesTenSeconds() { apply(); assertEquals(10.seconds, ui.lastMax) }
@Test fun blockedByDialogStagesNothingAndHidesNothing() { ui.quiet = QuietResult.Blocked("Settings"); val r = apply(); assertEquals(Outcome.BLOCKED, r.outcome); assertContains(r.message, "Settings"); assertTrue(applied.pending().isEmpty()); assertFalse("hideAndClose" in ui.calls) }
@Test fun hidesAndRestoresAroundSwap() { apply(); apply("h2"); assertEquals(listOf("hideAndClose", "uninstall", "afterUninstall", "install", "restore"), interleaved().takeLast(5)) }
@Test fun inFlightMarkedBeforeUninstall() { apply(); gw.onUninstall = { assertEquals(1, applied.inFlight().size) }; apply("h2"); assertTrue(applied.inFlight().isEmpty()) }
@Test fun unloadRefusedStagesForRestart() { apply(); gw.uninstallResult = UninstallResult.NEEDS_RESTART; assertEquals(Outcome.RESTART_NEEDED, apply("h2").outcome); assertEquals(1, applied.pending().size) }
@Test fun loadFailurePutsLastGoodBack() { apply(); gw.nextInstall = InstallResult.NeedsRestart("boom"); val r = apply("h2"); assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(true, r.oldVersionBack)
  assertEquals("h1", applied.currentHash(id)); assertEquals(sha(applied.currentJar(id)!!), sha(gw.lastInstalledJar!!)) }   // "last good" = the build loaded before this apply
@Test fun loadFailureWithoutLastGoodSaysSo() { gw.nextInstall = InstallResult.NeedsRestart("boom"); val r = apply(); assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(false, r.oldVersionBack); assertEquals(listOf("install"), gw.swapCalls) }
@Test fun trueButNotLoadedIsReportedDisabled() { gw.nextInstall = InstallResult.Disabled; val r = apply(); assertEquals(Outcome.LOAD_FAILED, r.outcome); assertContains(r.message, "switched off in Plugins settings") }
@Test fun reportListsEverythingAndMarksRunsOnItsOwn() { val r = apply(toolWindowAndListener); assertTrue(r.contributions.any { it.kind == "tool window" && !it.runsOnItsOwn }); assertTrue(r.contributions.any { it.kind == "listener" && it.runsOnItsOwn }) }
@Test fun versionCounterGoesUpEachApply() { apply(); apply("h2"); assertEquals(2, records.get(id)!!.version) }
@Test fun updateSourceAssignedAfterLoad() { apply(); assertTrue("assignUpdateSource:${id.pluginId}" in gw.calls) }
@Test fun oldVersionNotFreedSetsNote() = runTest { /* the pipeline is built with this TestScope as `scope`, so the 20 s delay runs on virtual time */ apply(); gw.oldLoaderStaysReachable = true; apply("h2"); advanceTimeBy(21.seconds); assertEquals("old version still in memory; a restart frees it", records.get(id)!!.note) }
@Test fun rebuildUsesSnapshotNotSource() { apply(); sourceDir.resolve("src/A.kt").writeText("broken"); val hash = records.get(id)!!.appliedHash!!; assertEquals(Outcome.LOADED, pipeline.rebuild(id, hash).outcome); assertTrue(compiler.lastRequest!!.sources.startsWith(applied.snapshotDir(id, hash)!!)) }
@Test fun gatewayCallThatHangsReturnsBlocked() { gw.preflightDelay = 1.hours; val r = applyWithQuietWait(100.milliseconds); assertEquals(Outcome.BLOCKED, r.outcome); assertContains(r.message, "the IDE is busy"); assertTrue(gw.swapCalls.isEmpty()) }
@Test fun installAfterUninstallIsNotTimedOut() { apply(); gw.installDelay = 300.milliseconds; assertEquals(Outcome.LOADED, applyWithQuietWait(100.milliseconds, "h2").outcome); assertEquals(listOf("install", "uninstall", "install"), gw.swapCalls) }
@Test fun packMismatchIsInvalid() { gw.readBackIdOverride = "com.gafner.monet.c.000000000000"; val r = apply(); assertEquals(Outcome.INVALID, r.outcome); assertContains(r.problems.single(), "id"); assertTrue(gw.swapCalls.isEmpty()) }
@Test fun installAppliedSwapsWithoutCompiling() { apply(); compiler.calls = 0; assertEquals(Outcome.LOADED, pipeline.installApplied(id).outcome); assertEquals(0, compiler.calls); assertEquals(listOf("install", "uninstall", "install"), gw.swapCalls); assertTrue(applied.inFlight().isEmpty()) }
@Test fun collidingIdIsInvalidBeforeCompile() { gw.collidingIds = listOf("x.say"); val r = apply(); assertEquals(Outcome.INVALID, r.outcome); assertTrue(r.problems.single().startsWith("refused: ")); assertContains(r.problems.single(), "x.say"); assertEquals(0, compiler.calls); assertTrue(gw.swapCalls.isEmpty()) }
@Test fun passesOwnIdAsReplacing() { apply(); assertEquals(id.pluginId, gw.lastPreflightReplacing); assertTrue("collidingIds:${id.pluginId}" in gw.calls) }   // also on a first apply (Task 9 contract)
@Test fun compileErrorNamesTheSourceFileClaudeEdited() { compiler.respond = { req -> Failed(listOf(CompileError(req.sources.resolve("A.kt").toString(), 2, 18, "Type mismatch"))) }
  val e = apply().errors.single(); assertEquals(paths.customizations.resolve("health-panel/src/A.kt").toString(), e.file); assertEquals(2, e.line) }
@Test fun compilerThatCannotStartIsCompileFailed() { compiler.throwNext = IOException("cannot run java"); val r = apply(); assertEquals(Outcome.COMPILE_FAILED, r.outcome); assertContains(r.errors.single().message, "cannot run java"); assertEquals("", r.errors.single().file); assertTrue(gw.swapCalls.isEmpty()) }
@Test fun loadErrorsReadBeforeRollback() { apply(); gw.nextInstall = InstallResult.NeedsRestart("boom"); gw.nextInstallErrors = listOf(loadErr); val r = apply("h2")
  assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(true, r.oldVersionBack); assertEquals(listOf(loadErr), r.loadErrors) }   // the rollback's install hides them from a later query
@Test fun idDisabledAtIdeStartupIsNotInstalledLive() { gw.inPluginSetNotLoaded += id.pluginId; val r = apply(); assertEquals(Outcome.RESTART_NEEDED, r.outcome); assertEquals(1, applied.pending().size); assertTrue(gw.swapCalls.isEmpty()) }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests '*ApplyPipelineTest*'` → FAIL.
- [ ] **Step 3:** Implement the nine steps of §6.3 in order. Extension points: every `DescriptorResult.Ok.extensions` entry needs `gw.extensionPoint(name)` non-null and `dynamic`; after packaging `gw.reasonCannotLoad(jar)` must be null. IDE id collisions (Task 7 ruling: the IDE unregisters actions by id on unload with no owner check): after the rules and before compiling, `gw.collidingIds(ok.actionIds, ok.toolWindowIds, replacing = id.pluginId)` non-empty → `INVALID`, one `"refused: id <x> is already registered in this IDE"` problem per id. `replacing` is always the customization's own plugin id, for `preflight` too (Task 9 contract). Unresolved classpath entries → `INVALID`, one `"not available in this IDE: <x>"` per entry (never "your declared X": the list also holds ids the descriptor did not declare). Compile: `CompileRequest.sources = <snapshot>/src`; every `CompileError.file` under the snapshot is mapped to the same relative path under `paths.customizations/<id>/` (the file Claude edited) before it goes into the report; `""` stays `""`; a `com.intellij.execution.ExecutionException` or `IOException` from `compile` → `COMPILE_FAILED` with one unlocated error carrying its message. `packager.pack` runs in `withContext(Dispatchers.IO)` (blocking, Task 11). Right after `installAndLoad` returns, and before any rollback or uninstall, read `gw.errorsOf(id.pluginId, <load start>)` into `Report.loadErrors` (263 attributes an error to a plugin at query time, so after an unload it no longer can; Task 9); a `LOAD_FAILED` report's `stack` is the first one's. A customization the IDE found disabled at startup (`gw.inPluginSetNotLoaded(id.pluginId)`) keeps a stale descriptor for the session (findings §18.20): never call `installAndLoad` or `uninstall` for it: while `gw.isDisabled` → `LOAD_FAILED`, "switched off in Plugins settings"; once it is not disabled any more, stage the build for restart → `RESTART_NEEDED`, "a restart finishes switching it on". After every `gw.uninstall` (also the rollback's): `ui.afterUninstall(id.pluginId)`. Before uninstall: `applied.markInFlight`; after a confirmed load: `clearInFlight`, `setCurrent`, record update, `ideState.writeOnIds`. `CompileRequest.compose = declaredModules.contains("intellij.platform.compose")` (the fixed block of §6.2). `PackResult.Mismatch(reason)` → `INVALID` with `reason` as the single problem. An `InstallResult.NeedsRestart` from `installAndLoad` (the pre-flight already said `Clear`, and any old jar is already gone) is a load failure (`LOAD_FAILED`, rollback), not "restart needed". Rollback ("the last good build", §6.3 step 8) installs `applied.currentJar(id)`, the build loaded before this apply (`current` moves only after a confirmed load); none → `oldVersionBack = false`. Timeouts: the pre-flight and the other gateway calls **before the uninstall** are wrapped in `withTimeout(quietWait)`, and a timeout there → `BLOCKED` with "the IDE is busy" and nothing changed; once the uninstall has started, uninstall and install run without a timeout (an exit there is recovered by the in-flight mark, §6.3 crash table). The pipeline catches only the `Exception` types it handles, always rethrows `CancellationException` / `ProcessCanceledException`, and never catches `Error` (Task 22's `SimulatedExit`). Freed check: keep a `WeakReference` to the old classloader (`gw.classLoaderOf` before uninstall); a child coroutine in `scope` waits 20 s (after the IDE's own check), then sets the record note if still reachable; the queue does not wait. Messages use the spec's wording.
- [ ] **Step 4:** Same command → PASS, 33 tests.
- [ ] **Step 5: Commit** `feat(engine): apply pipeline with pre-flight, bounded quiet wait, in-flight mark, rollback and full report`

---

## Task 15: Disable, enable, remove

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/engine/Lifecycle.kt`
- Test: `backend/src/test/kotlin/com/gafner/monet/engine/LifecycleTest.kt`

**Interfaces:**
- Consumes: Tasks 12–14.
- Produces: `class Lifecycle(gw, records, applied, ui, paths, ideState: IdeStateFile, pipeline: ApplyPipeline, clock: () -> Instant) { suspend fun disable(id): Report; suspend fun enable(id): Report; suspend fun remove(id, everywhere: Boolean): Report }`

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun disableUninstallsAndKeepsSnapshot() { apply(); val r = lc.disable(id); assertEquals(Outcome.DISABLED, r.outcome); assertEquals("uninstall", gw.swapCalls.last()); assertEquals("afterUninstall", ui.calls.last()); assertFalse(records.get(id)!!.wanted); assertNotNull(applied.snapshotDir(id, hash)) }
@Test fun disableOfNotInstalledIsStillOff() { /* NOT_INSTALLED from the gateway → DISABLED, wanted false */ }
@Test fun enableReinstallsAppliedBuildWithoutCompiling() { apply(); lc.disable(id); compiler.calls = 0; assertEquals(Outcome.ENABLED, lc.enable(id).outcome); assertEquals(0, compiler.calls); assertEquals(sha(applied.currentJar(id)!!), sha(gw.lastInstalledJar!!)) }
@Test fun enableAfterSourceChangeSaysSo() { apply(); lc.disable(id); sourceDir.resolve("src/A.kt").appendText("//x"); assertEquals("Changed since the last apply", lc.enable(id).note) }
@Test fun removeMovesSourceToTimestampedTrash() { apply(); lc.remove(id, false); assertTrue(paths.trash.listDirectoryEntries().single().name.matches(Regex("health-panel-\\d{8}T\\d{6}"))); assertNull(records.get(id)); assertNull(applied.currentJar(id)) }
@Test fun removeKeepsSourceWhenAnotherIdeHasItOn() { apply(); otherIde.writeOnIds(setOf("health-panel")); val r = lc.remove(id, everywhere = false); assertTrue(sourceDir.exists()); assertContains(r.message, "RustRover2026.3") }
@Test fun removeEverywhereTrashesAnyway() { apply(); otherIde.writeOnIds(setOf("health-panel")); lc.remove(id, true); assertFalse(sourceDir.exists()) }
@Test fun removeTwiceDoesNotCollide() { /* create, apply, remove, create, apply, remove (clock +1 s) → two trash entries */ }
@Test fun ideStateFileTracksOnIds() { apply(); assertEquals(setOf("health-panel"), ownStateFileIds()); lc.disable(id); assertEquals(emptySet(), ownStateFileIds()) }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests '*LifecycleTest*'` → FAIL.
- [ ] **Step 3:** Implement per the §6.4 table. Disable and remove call `ui.afterUninstall(id.pluginId)` after their uninstall (Task 14); after a timeout or cancellation around an uninstall they re-read `gw.loaded(id)` / `gw.installedJar(id)` and report from what they find (Task 8). Enable calls `pipeline.installApplied(id)` (Task 14: the same swap steps, quiet wait and in-flight mark, no compile) and maps its `LOADED` to `ENABLED`; any other outcome is returned as is.
- [ ] **Step 4:** Same command → PASS, 9 tests.
- [ ] **Step 5: Commit** `feat(engine): disable, enable from the applied store, cross-IDE-safe remove`

---

## Task 16: The engine service, the real quiescer, and an end-to-end light test

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/engine/PlatformUiQuiescer.kt` (also holds the Compose housekeeping below: it may touch internals, Global Constraints), `.../engine/CustomizationEngine.kt` (`@Service(Service.Level.APP) class CustomizationEngine(private val cs: CoroutineScope) : Disposable`), `.../engine/LoadNotifier.kt`, `.../engine/CustomizationLogTap.kt`
- Modify: `Monet.backend.xml` (`notificationGroup id="Monet" displayType="BALLOON"`; no service entries)
- Test: `src/test/kotlin/com/gafner/monet/engine/EngineEndToEndTest.kt`, `src/test/kotlin/com/gafner/monet/engine/PlatformUiQuiescerTest.kt` (light)

**Interfaces:**
- Produces:
  - `CustomizationEngine.getInstance()`; `fun submitApply(id: CustomizationId): JobId`; `fun submitDisable(id)`, `fun submitEnable(id)`, `fun submitRemove(id, everywhere: Boolean)`, `fun submitReconcile(): JobId`; `suspend fun await(job: JobId, max: Duration): JobState`; `fun list(): List<CustomizationView>`; `fun create(id: CustomizationId, name: String, compose: Boolean): Path`; `fun errors(id: CustomizationId): List<AttributedError>`; `fun setSkipHideForTests(skip: Boolean)` (throws `IllegalStateException` unless `System.getProperty("monet.testBridge") == "true"`; sets `PlatformUiQuiescer.skipHideForTests`, Task 23's negative control).
  - The queue's runner for `JobKind.RECONCILE` returns `Report(Outcome.LOADED, "*", "nothing to reconcile yet")` until Task 22 replaces that branch.
  - `PlatformUiQuiescer.skipHideForTests: Boolean` (default false; when true, `hideAndClose` hides and closes nothing and returns `RestoreToken(emptyMap(), emptyMap())`).
  - `@Serializable data class CustomizationView(val id: String, val name: String?, val state: String, val sourcePath: String, val contributions: List<Contribution>, val onInOtherIdes: List<String>, val lastJob: String?, val lastReport: Report?, val changedSinceApply: Boolean, val note: String?)` — `state` ∈ "loaded", "restart to apply", "compile failed", "load failed", "disabled", "switched off in Plugins settings", "needs Apply", "unknown customization", "not applied".
  - `class CustomizationLogTap : java.util.logging.Handler` — installed on the root JUL logger by the engine, removed on dispose; keeps the last 200 records per customization whose logger name (minus a leading `#`) names a class whose classloader is that customization's. `errors(id)` = the `loadErrors` of the id's last report (`queue.lastResult(id)`, read by the pipeline right after the load: 263 attributes errors at query time, so once a build is unloaded `errorsOf` no longer finds its errors, Task 9) + `gw.errorsOf(id.pluginId, Instant.ofEpochMilli(record.lastLoadedAt))` + tapped records (as `AttributedError`) with `timeMillis ≥ record.lastLoadedAt`, without duplicates (same `timeMillis` and `message`).
  - Compose housekeeping (owned by the engine; findings §18.21, Task 11 ruling): `PlatformUiQuiescer.warmUpCompose()`, called once when the engine starts (when `gw.composeEnabled()`), initializes `androidx.compose.ui.Actuals_skikoKt` through the platform's Compose class loader from a thread whose stack holds no customization frame **and none of Monet's classes** (its `<clinit>` keeps a static exception whose stack pins every class on it); `val composeWarmedUp: Boolean`. `PlatformUiQuiescer.afterUninstall(pluginId)` runs `Snapshot.sendApplyNotifications()` on the EDT when `gw.composeEnabled()` (a no-op when nothing is pending; the quiescer does it after every customization's uninstall, a superset of "those that declared Compose", since the old build's modules are not known at that point).
  - `LoadNotifier`: "Claude loaded '<name>' (<kinds>)" with **Show code** (opens the snapshot folder) and **Disable**; "runs on its own" named; all its notifications expired on dispose.

- [ ] **Step 1: Write the failing tests**

```kotlin
// EngineEndToEndTest — real gateway and compiler, temp paths from the base class
fun testCreateApplyChangeDisableRemove() { run {
  val src = engine.create(id("e2e-action"), "E2E", compose = false); writeAction(src, text = "Say One")
  assertEquals(Outcome.LOADED, awaitDone(engine.submitApply(id)).outcome); assertEquals("Say One", action("monet.e2e.say")!!.templatePresentation.text)
  writeAction(src, text = "Say Two"); assertEquals(Outcome.LOADED, awaitDone(engine.submitApply(id)).outcome); assertEquals("Say Two", action("monet.e2e.say")!!.templatePresentation.text)
  val loader = GCWatcher.tracking(gw.classLoaderOf(id.pluginId))
  assertEquals(Outcome.DISABLED, awaitDone(engine.submitDisable(id)).outcome); assertNull(action("monet.e2e.say"))
  assertEquals(Outcome.REMOVED, awaitDone(engine.submitRemove(id, everywhere = true)).outcome); loader.ensureCollectedWithinTimeout(10_000) } }
fun testEditAfterApplyShowsChanged() { run { /* apply; edit src; list().single().changedSinceApply == true */ } }
fun testThrowingLoadPutsLastGoodBack() { run { /* v1 ok; v2 whose extension class throws when the platform instantiates it at load → LOAD_FAILED, oldVersionBack true, "Say One" action present; report.loadErrors and engine.errors(id) name v2's exception although v2 is unloaded */ } }
fun testReplacedComposeCustomizationIsCollected() { run { /* create(id, "C", compose = true) with a Compose class drawn once off screen (as Task 11's proof, but no test-side housekeeping); apply; draw; apply a changed version;
  composeWarmedUp is true; GCWatcher on the first build's loader → ensureCollectedWithinTimeout(10_000). Record in findings §18.21 how the "none of Monet's classes" part of the warm-up was proved (same GC test) */ } }
fun testLoadNotificationOffersShowCodeAndDisable() { run { val seen = captureNotifications()   // subscribe Notifications.TOPIC with testRootDisposable
  awaitDone(engine.submitApply(id)); val n = seen.single { it.groupId == "Monet" }; assertContains(n.content, "E2E"); assertEquals(listOf("Show code", "Disable"), n.actions.map { it.templateText }) } }
fun testNotificationsExpireOnDispose() { /* dispose a fresh engine instance; every notification it created isExpired */ }
fun testCreateWithComposeAddsTheFixedModules() { val xml = engine.create(id("c"), "C", compose = true).resolve("plugin.xml").readText(); COMPOSE_MODULES.forEach { assertContains(xml, it) } }
fun testStarterDescriptorIsValid() { /* create() output passes DescriptorRules with the real context */ }
fun testErrorsIncludeTappedLogRecords() { run { /* a customization class logs Logger.getInstance(X::class.java).warn("marker"); errors(id) contains "marker"; another plugin's warn is absent */ } }
// PlatformUiQuiescerTest
// light tests are headless: no AWT dialog can be shown, so modality is entered directly; the dialog title and the Plugins page are Task 23's openDialogsBlockApply
fun testModalDialogBlocksWithinBound() { run { val modal = Any(); withContext(Dispatchers.EDT) { LaterInvocator.enterModal(modal) }   // confirm the 263 call; record in findings §18
  try { val t0 = now(); val r = ui.waitForQuiet(300.milliseconds); assertEquals(QuietResult.Blocked("a dialog"), r); assertTrue(now() - t0 in 300.milliseconds..2.seconds) }
  finally { withContext(Dispatchers.EDT) { LaterInvocator.leaveModal(modal) } } } }
fun testQuietWhenNothingOpen() { run { assertEquals(QuietResult.Quiet, ui.waitForQuiet(300.milliseconds)) } }
fun testSkipHideOnlyWithTestBridge() { run { assertFailsWith<IllegalStateException> { engine.setSkipHideForTests(true) }
  /* with monet.testBridge=true (set and restored in finally): setSkipHideForTests(true); a shown test tool window stays visible after the engine's own quiescer runs hideAndClose, the token is empty; setSkipHideForTests(false) */ } }
fun testHideAndRestoreToolWindow() { run { /* a tool window from a test plugin in the light project: shown → hideAndClose → hidden; restore → visible */ } }
```

- [ ] **Step 2:** `./gradlew :test --no-scan --tests '*EngineEndToEndTest*' --tests '*PlatformUiQuiescerTest*'` → FAIL.
- [ ] **Step 3:** Implement `PlatformUiQuiescer`:
  - modal probe: `withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { ModalityState.current() != ModalityState.nonModal() }`, polled every 100 ms up to `max`; title from `Window.getWindows().filter { it.isShowing && it is Dialog && it.isModal }`, or `"a dialog"` when no such window is showing (headless, or a modality without a window);
  - Plugins page: a showing `SettingsDialog` with `(editor as? SettingsEditor)?.selectedConfigurableId == PluginManagerConfigurable.ID`, or a showing window for which `SettingsNonModalDialog.isSettingsWindow(w)` is true and that contains a showing component from `com.intellij.ide.plugins.newui` (approach to confirm; record);
  - tool windows by id through `ToolWindowManager.getInstance(project)` for each open project; editor tabs whose provider class's classloader is the plugin's (`FileEditorManager`); windows whose content class's classloader is the plugin's.
  - `CustomizationEngine` wires everything with `MonetPathsService`, `RecordStore`, `Platform263Gateway`, `KotlinCompilerRunner(CompilerLocator(ourPluginPath))`. It builds the pipeline, lifecycle and stores from `MonetPathsService.paths` per job (cheap objects), so a light test's temp roots apply to every job.
- [ ] **Step 4:** Same command → PASS, 13 tests.
- [ ] **Step 5: Commit** `feat(engine): engine service, UI quiescer, log tap and load notification; end-to-end light test`

---

## Task 17: Request signing and request rules

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/link/Signing.kt`, `.../link/RequestRules.kt`, `.../link/NonceCache.kt`
- Create: `connector/contract/signing.json` (a fixed 32-byte token in hex, nonce, time, method, path, request body, expected request MAC; response status, response body, expected response MAC — generated once with `printf '<the exact MAC input string>' | openssl dgst -sha256 -mac HMAC -macopt hexkey:<token hex>` (the key is the 32 decoded bytes, never the hex text; `-hmac <key>` would use the text) and checked by both sides; the test decodes `token` from hex to `ByteArray`)
- Test: `backend/src/test/kotlin/com/gafner/monet/link/SigningTest.kt`, `.../RequestRulesTest.kt`; the backend test task gets the contract folder through a `CommandLineArgumentProvider` with `@InputDirectory @PathSensitive(RELATIVE)` on `connector/contract` (system property `monet.contractDir`)

**Interfaces:**
- Produces:
  - `object Signing { fun requestMac(token: ByteArray, method: String, path: String, nonce: String, time: Long, body: ByteArray): String; fun responseMac(token: ByteArray, nonce: String, status: Int, body: ByteArray): String; fun equalsConstantTime(a: String, b: String): Boolean }`
  - `class RequestRules(port: Int, token: ByteArray, nonces: NonceCache, clock: () -> Long) { fun check(method: String, path: String, headers: Map<String, List<String>>, body: ByteArray): RuleResult }` — header names compared case-insensitively.
  - `sealed interface RuleResult { data class Ok(val session: String, val nonce: String) : RuleResult; data class Refused(val status: Int, val reason: String) : RuleResult }`

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun matchesContractVectors() { val c = contract("signing.json"); assertEquals(c.requestMac, Signing.requestMac(c.token, c.method, c.path, c.nonce, c.time, c.body)); assertEquals(c.responseMac, Signing.responseMac(c.token, c.nonce, c.status, c.responseBody)) }
@Test fun acceptsGoodRequest() { assertIs<RuleResult.Ok>(rules.check("POST", "/v1/state", signed(), body)) }
@Test fun acceptsHttpServerNormalizedHeaderNames() { assertIs<RuleResult.Ok>(rules.check("POST", "/v1/state", signed().mapKeys { (k, _) -> k.lowercase().replaceFirstChar { it.uppercase() } }, body)) }   // "X-monet-nonce"
@Test fun refusesMissingOrWrongSignature() { assertEquals(401, (rules.check("POST", "/v1/state", signed() - "X-Monet-Signature", body) as Refused).status); assertEquals(401, (rules.check("POST", "/v1/state", signed(otherToken), body) as Refused).status) }
@Test fun refusesReusedNonce() { val h = signed(); rules.check("POST", "/v1/state", h, body); assertEquals(401, (rules.check("POST", "/v1/state", h, body) as Refused).status) }
@Test fun refusesStaleTime() { assertEquals(401, (rulesAt(clock = now + 61_000).check("POST", "/v1/state", signed(), body) as Refused).status) }
@Test fun refusesOriginAndSecFetch() = listOf("Origin" to "https://evil", "sec-fetch-site" to "cross-site", "Sec-fetch-mode" to "cors").forEach { (h, v) -> assertEquals(403, (rules.check("POST", "/v1/state", signed() + (h to listOf(v)), body) as Refused).status) }
@Test fun refusesWrongHost() = listOf("localhost:$port", "127.0.0.1", "127.0.0.1:${port + 1}", "").forEach { assertEquals(403, (rules.check("POST", "/v1/state", signed(host = it), body) as Refused).status, it) }
@Test fun constantTimeCompare() { assertFalse(Signing.equalsConstantTime("ab", "abc")); assertTrue(Signing.equalsConstantTime("ab", "ab")) }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests 'com.gafner.monet.link.*'` → FAIL.
- [ ] **Step 3:** Implement with `javax.crypto.Mac("HmacSHA256")` and `MessageDigest.isEqual`; `NonceCache` keeps nonces 120 s.
- [ ] **Step 4:** Same command → PASS, 9 tests.
- [ ] **Step 5: Commit** `feat(link): signed requests and answers, origin/host/nonce/time rules`

---

## Task 18: Link server, run file, link approval, start-once

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/link/LinkServer.kt` (`@Service(Service.Level.APP) class LinkServer(private val cs: CoroutineScope) : Disposable`), `.../link/RunFile.kt`, `.../link/LinkApproval.kt`, `.../link/ProjectsListener.kt` (`ProjectManagerListener.projectClosed` → `RunFile.rewrite`), `.../startup/StartOnce.kt` (app service with an `AtomicBoolean`; starts the link and submits a `RECONCILE` job), `.../startup/StartOnceActivity.kt` (`ProjectActivity`: triggers `StartOnce` and rewrites the run file for the opened project), `.../startup/StartOnceAppListener.kt` (`AppLifecycleListener.welcomeScreenDisplayed/appFrameCreated`)
- Modify: `Monet.backend.xml` (`postStartupActivity`, `applicationListeners` for the two listeners)
- Test: `src/test/kotlin/com/gafner/monet/link/LinkServerTest.kt` (light), `backend/src/test/kotlin/com/gafner/monet/link/RunFileTest.kt` (unit)

**Interfaces:**
- Consumes: `RequestRules`, `Signing` (Task 17), `MonetPaths` (Task 5), `RecordStore.linkAllowed` (Task 12), `CustomizationEngine.submitReconcile` (Task 16).
- Produces:
  - `LinkServer.start()` (idempotent; does nothing while `linkAllowed == false`), `stop()` (also clears every route), `fun applyApproval()` (stops and removes the run file when the link is switched off), `val port: Int?`, `fun boundAddress(): InetSocketAddress` (throws when not started), `fun route(path: String, handler: suspend (Call) -> Answer)` — a path ending in `/` matches by prefix (`/v1/jobs/`), any other path exactly; a later `route` for the same path replaces the earlier one; an unmatched path → 404. The server itself answers 403 to every path except `/v1/state` while `linkAllowed != true`, before any route runs; `data class Call(val session: String, val body: JsonObject)`; `data class Answer(val status: Int, val body: JsonElement, val headers: Map<String, String> = emptyMap())` — the server adds `X-Monet-Nonce` (the request's) and `X-Monet-Signature` to every answer.
  - `class RunFile(paths: MonetPaths) { fun write(info: RunInfo); fun rewrite(info: RunInfo); fun remove(); fun sweepStale(isAlive: (pid: Long, startedAt: Long) -> Boolean) }`; `@Serializable data class RunInfo(val protocol: Int, val host: String, val port: Int, val token: String, val ide: IdeInfo, val pluginVersion: String, val projects: List<String>)`; `@Serializable data class IdeInfo(val name: String, val version: String, val build: String, val pid: Long, val startedAt: Long, val configDir: String, val pluginsDir: String)`; file name `ide-<pid>.json` in `paths.run`.
  - `@Service(Service.Level.APP) class LinkApproval : Disposable { fun askOnce(); fun allow(); fun deny(); val allowed: Boolean; fun noteSession(session: String) }` over `RecordStore.linkAllowed` (Task 12): `allow()` sets `true`; `deny()` ("Not now") sets `null`, so the next start asks again; `allowed` = `linkAllowed == true`; `askOnce()` asks only while `null`; `false` (switched off) is set only by part 2's tool window, and in tests by `recordsLinkOff()` = `RecordStore.getInstance().linkAllowed = false`. The question is a notification with **Allow** / **Not now**, never a dialog; `noteSession` shows "Claude Code session linked" once per new session id and keeps last-seen times; its notifications expire on dispose.
  - `@Service(Service.Level.APP) class StartOnce(private val cs: CoroutineScope) { fun trigger(osName: String = System.getProperty("os.name")); val starts: Int; @TestOnly fun optInForTests(parent: Disposable); companion object { fun getInstance(): StartOnce } }` — `trigger()` starts the link and submits `RECONCILE` once (`AtomicBoolean`), counting in `starts`; in unit-test mode it does nothing unless opted in. On Windows (`osName` starts with `Windows`, case-insensitive; spec §13, Task 5 ruling: the secure folders are POSIX-only) it starts nothing, does not count, and once logs and notifies (group `Monet`) "Monet does not run on Windows in this version", instead of failing with an `UnsupportedOperationException`. `optInForTests` resets the guard and `starts` to 0 and allows triggers until `parent` is disposed, which stops the link it started and resets both again.

- [ ] **Step 1: Write the failing tests**

```kotlin
// LinkServerTest (light, temp paths). setUp: server.route("/v1/state") { a stub answering { link: "allowed" | "waiting for approval in the IDE" } from approval.allowed }; approval.allow(); server.start()
// (from Task 19 on, start() registers the real /v1/state over the stub; it answers the same `link` values). call() signs with the run file's token and sends { "protocol": 1, "pluginVersion": <ours> } to /v1/state.
// tearDown: server.stop() (which also clears every route, so nothing leaks into other test classes); linkAllowed = null.
fun testBindsLoopbackOnly() { assertEquals(InetAddress.getLoopbackAddress(), server.boundAddress().address) }
fun testServesOnlyStateBeforeAllowed() { run { approval.deny(); server.start(); val s = call("/v1/state"); assertEquals(200, s.status); assertEquals("waiting for approval in the IDE", s.json["link"]!!.jsonPrimitive.content); assertEquals(403, call("/v1/tools/customization_list").status) } }
fun testAnswersAreSigned() { run { val r = call("/v1/state"); assertTrue(Signing.equalsConstantTime(r.header("x-monet-signature")!!, Signing.responseMac(token, r.sentNonce, 200, r.bodyBytes))); assertEquals(r.sentNonce, r.header("x-monet-nonce")) } }
fun testLongHandlerDoesNotBlockOthers() { run { server.route("/v1/test/slow") { delay(5.seconds); Answer(200, JsonNull) }; val slow = async(Dispatchers.IO) { call("/v1/test/slow") }; val t0 = now(); call("/v1/state"); assertTrue(now() - t0 < 1.seconds); slow.await() } }
fun testStopClosesPortAndRemovesRunFile() { server.stop(); assertFailsWith<ConnectException> { Socket("127.0.0.1", port).close() }; assertFalse(runFilePath.exists()) }
fun testSwitchingLinkOffStopsAndRemovesRunFile() { approval.allow(); server.start(); recordsLinkOff(); server.applyApproval(); assertFalse(runFilePath.exists()); assertFailsWith<ConnectException> { Socket("127.0.0.1", port).close() } }
fun testProjectOpenRewritesRunFile() { run { val p = openTempProject(); assertTrue(p.basePath in readRunFile().projects) } }
fun testNoTokenInLogs() { run { val captured = captureLog { LOG.info("marker-123"); call("/v1/state") }; assertContains(captured, "marker-123"); assertFalse(captured.contains(tokenHex)) } }
fun testStartOnceRunsOnceForManyTriggers() { run { StartOnce.getInstance().optInForTests(testRootDisposable); repeat(3) { StartOnce.getInstance().trigger() }; assertEquals(1, StartOnce.getInstance().starts) } }
fun testStartOnceIsNoOpInUnitTestModeWithoutOptIn() { StartOnce.getInstance().trigger(); assertEquals(0, StartOnce.getInstance().starts)
  val realRun = MonetPaths.privateRootFor(System.getProperty("os.name"), System.getenv(), Path(System.getProperty("user.home"))).resolve("run"); assertFalse(realRun.resolve("ide-${ProcessHandle.current().pid()}.json").exists()) }
fun testApprovalNotificationsExpireOnDispose() { /* dispose LinkApproval; its notifications are expired */ }
fun testStartOnceOnWindowsStartsNothing() { run { StartOnce.getInstance().optInForTests(testRootDisposable); val seen = captureNotifications()   // Notifications.TOPIC, testRootDisposable
  StartOnce.getInstance().trigger(osName = "Windows 11"); assertEquals(0, StartOnce.getInstance().starts); assertNull(LinkServer.getInstance().port)
  assertEquals(1, seen.count { it.groupId == "Monet" && it.content.contains("Monet does not run on Windows in this version") }) } }
// RunFileTest (unit)
@Test fun writeIsCreateNew0600() { rf.write(info); assertEquals("rw-------", perms(file)); assertFailsWith<FileAlreadyExistsException> { rf.write(info) } }
@Test fun rewriteReplacesAtomically() { rf.write(info); rf.rewrite(info.copy(projects = listOf("/p"))); assertEquals(listOf("/p"), read(file).projects); assertTrue(dir.listDirectoryEntries("*.tmp").isEmpty()) }
@Test fun sweepRemovesDeadAndReusedPidsOnly() { /* files for alive, dead, alive-pid-different-startedAt, and a non-matching name: only dead and reused go */ }
@Test fun sweepDoesNotFollowLinks() { /* a link named ide-1.json → the link is removed, its target untouched */ }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests '*RunFileTest*'` and `./gradlew :test --no-scan --tests '*LinkServerTest*'` → both FAIL.
- [ ] **Step 3:** Implement with `HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)` and `setExecutor(Executors.newFixedThreadPool(4) /* threads named "Monet-link" */)`; per exchange: body limit 1 MiB, `RequestRules.check`, run the route as `cs.async { … }.asCompletableFuture().get(30, SECONDS)` on the pool thread (never `runBlocking`, never the EDT); sign the answer. `dispose()` → `stop(0)`, `shutdownNow()`, `RunFile.remove()`. Token: 32 bytes `SecureRandom`, hex. Start time: `ProcessHandle.current().info().startInstant()`, falling back to `System.currentTimeMillis()` taken when the service starts if the `Optional` is empty (the sweep then treats an `IdeInfo` whose pid is alive as alive).
- [ ] **Step 4:** Same two commands → PASS, 4 tests (`:backend:test`) and 12 tests (`:test`).
- [ ] **Step 5: Commit** `feat(link): loopback server with its own pool, run file, link approval, start-once`

---

## Task 19: Tools definition, contract files and the core tool handlers

**Files:**
- Modify: `claude-plugin/tools.json` (protocol 1; tools `customization_list` `{}`, `customization_create` `{ id, name, compose? }`, `customization_apply` `{ id }`, `customization_set_enabled` `{ id, enabled }`, `customization_remove` `{ id, everywhere? }`, `customization_errors` `{ id }`; each with `description` and JSON-schema `inputSchema`)
- Create: `connector/contract/tools/<tool>.json` (one request/answer pair per tool), `connector/contract/apply-cutoff-then-list.json`, `connector/contract/version-mismatch.json` (request `{ protocol: 2, pluginVersion: "9.9.9" }` to `/v1/state`; answer `{ link: "version mismatch", olderHalf: "IDE plugin", … }`), `connector/contract/not-allowed.json`
- Modify: `backend/build.gradle.kts`: `tasks.processResources { from(rootProject.layout.projectDirectory.file("claude-plugin/tools.json")) { into("monet") } }`
- Create: `backend/src/main/kotlin/com/gafner/monet/tools/ToolHandlers.kt`, `.../tools/ToolsDefinition.kt`, `.../tools/StateRoute.kt`
- Modify: `backend/src/main/kotlin/com/gafner/monet/link/LinkServer.kt`: `start()` calls `ToolHandlers(CustomizationEngine.getInstance()).register(this)` after the bind.
- Modify: root `build.gradle.kts`: the root `tasks.test` gets the same `monet.contractDir` `CommandLineArgumentProvider` as the backend test task (Task 17: `@InputDirectory @PathSensitive(RELATIVE)` on `connector/contract`), since `ContractReplayTest` is a root light test.
- Test: `src/test/kotlin/com/gafner/monet/tools/ToolHandlersTest.kt`, `src/test/kotlin/com/gafner/monet/tools/ContractReplayTest.kt` (light)

**Interfaces:**
- Consumes: `CustomizationEngine` (Task 16), `LinkServer.route` (Task 18); the `@Serializable` `Report`, `Outcome`, `Contribution`, `JobId` (Task 13), `CompileError` (Task 10), `AttributedError` (Task 9), `CustomizationView` (Task 16). JSON field names are their Kotlin property names; the contract files use the same names.
- Produces:
  - `class ToolsDefinition(val protocol: Int, val names: List<String>) { companion object { fun load(): ToolsDefinition } }` — reads `monet/tools.json` from our classloader.
  - `class ToolHandlers(engine: CustomizationEngine, waitCap: Duration = 25.seconds) { val names: List<String>; fun register(server: LinkServer) }` — registers `/v1/state`, `/v1/tools/<name>` for each name, and the prefix `/v1/jobs/`.
  - `contractFiles()` (test helper) = `connector/contract/tools/*.json` plus `apply-cutoff-then-list.json`, `version-mismatch.json`, `not-allowed.json`; never `signing.json` (Task 17's vectors).
- Routes: `POST /v1/state` with `{ protocol, pluginVersion }` → `{ link: "allowed" | "waiting for approval in the IDE" | "version mismatch", protocol, pluginVersion, olderHalf?, ide }`; `POST /v1/tools/<name>` → the tool's answer, or `{ job, state }` for apply / set_enabled / remove; `POST /v1/jobs/<job>/wait` with `{ maxMs }` (capped at 25000) → `{ job, state, report? }`.

- [ ] **Step 1: Write the failing tests**

```kotlin
fun testServedToolsEqualToolsJson() { assertEquals(ToolsDefinition.load().names.toSet(), handlers.names.toSet()) }
fun testApplyReturnsJobThenWaitReturnsReport() { run { val a = tool("customization_apply", """{"id":"x"}"""); assertEquals("running", a.str("state")); val w = wait(a.str("job"), 25_000); assertEquals("done", w.str("state")); assertEquals("LOADED", w.obj("report").str("outcome")) } }
fun testWaitIsCappedAtTheLimit() { run { /* handlers built with waitCap = 200.milliseconds; a real apply (its compile takes seconds); wait with maxMs 60000 → answered within 2 s with state "running" */ } }
fun testListShowsLastJobResult() { run { /* cut-off wait, then customization_list → lastReport present */ } }
fun testSetEnabledFalseDisables() { run { /* set_enabled {id, enabled:false} → job → report DISABLED */ } }
fun testCreateTakesName() { run { /* create {id:"x", name:"X"} → plugin.xml has <name>X</name> */ } }
fun testInvalidIdIsRefusedPlainly() { run { val r = toolRaw("customization_apply", """{"id":"A/b"}"""); assertEquals(400, r.status); assertContains(r.text, "lowercase letters, digits and hyphens") } }
fun testAnswerPathsStayInWorkFolder() { run { list().forEach { assertTrue(Path(it.sourcePath).toRealPath().startsWith(paths.work.toRealPath())) } } }
fun testErrorsToolReturnsOnlyTheCustomizationsRecords() { run { /* engine.errors(id) only */ } }
fun testStateReportsVersionMismatch() { run { val s = state(protocol = 2); assertEquals("version mismatch", s.str("link")); assertEquals("IDE plugin", s.str("olderHalf")) } }
fun testReplaysEveryContractFile() { run { val files = contractFiles(); assertEquals(ToolsDefinition.load().names.size + 3, files.size)
  files.forEach { assertEquals(it.answer.normalized(), replay(it.request).normalized()) } } }   // job ids and times replaced by placeholders
```

- [ ] **Step 2:** `./gradlew :test --no-scan --tests 'com.gafner.monet.tools.*'` → FAIL.
- [ ] **Step 3:** Implement the handlers on `CustomizationEngine` with kotlinx.serialization. The wait answers after `min(maxMs, waitCap)`.
- [ ] **Step 4:** Same command → PASS, 11 tests. Then `./gradlew check --no-scan` → PASS.
- [ ] **Step 5: Commit** `feat(tools): core tools over the link, tools.json as the single definition, contract files`

---

## Task 20: Connector logic (TypeScript, no Claude Code imports)

**Files:**
- Create in `claude-plugin/hooks/lib/`: `io.ts` (the `Io` type only), `paths.ts`, `runfiles.ts`, `sign.ts`, `link.ts`, `wait.ts`, `guard.ts`, `claudeVersion.ts`, `texts.ts`
- Create in `connector/tests/`: `fake-io.ts` and one `*.spec.ts` per module

**Interfaces:**
- Consumes: `tools.json`, `connector/contract/*.json`; the run-file format of Task 18; the mods API facts recorded in Task 4 (findings §18): `crypto.subtle` has only `digest` (§18.17); `$.fs.stat(p, { resolve: true })` gives `realPath` (§18.7); answer header names come lower-cased (§18.6).
- Produces (all pure; Claude Code is reached only through `Io`):
  - `type Io = { readText(p: string): Promise<string>; list(dir: string): Promise<{ name: string; kind: string; isLink: boolean }[]>; exists(p: string): Promise<boolean>; fetch(url: string, init: { method: string; headers: Record<string, string>; body: string }): Promise<{ status: number; headers: Record<string, string>; text: string }>; now(): Promise<number>; sleep(ms: number): Promise<void>; random(n: number): Uint8Array; sha256(data: Uint8Array): Promise<Uint8Array>; stat(p: string, opts: { resolve: true }): Promise<{ kind: string; isLink: boolean; realPath?: string }> }` — no HMAC in `Io` (`crypto.subtle` has only `digest` in mods, findings §18.17); `register.tsx` builds it from literal `$.fs.*`, `$.http.fetch`, `$.clock.now/sleep`, `crypto.subtle.digest('SHA-256', …)` and `crypto.getRandomValues` calls; `link.ts` lowercases answer header names.
  - `type OsFamily = 'mac' | 'linux' | 'windows'`; `osFamily(name: string): OsFamily` in `paths.ts` — one vocabulary for `uname -s` (`Darwin`, `Linux`), node (`darwin`, `linux`, `win32`) and Java (`Mac OS X`, `Linux`, `Windows 11`): `darwin`/`mac*` → mac, `win*` → windows, else linux, case-insensitive. Every function below that takes an OS takes an `OsFamily`.
  - `privateRoot(os: OsFamily, env: Record<string, string | undefined>, home: string): string` (same rules as Task 5)
  - `readRunFiles(io, privateRoot): Promise<RunInfo[]>`; `pickIde(runs: RunInfo[], sessionDir: string): { chosen?: RunInfo; reason: string }`
  - `hmacSha256Hex(io, key: Uint8Array, data: string): Promise<string>` and `sha256Hex(io, data: string): Promise<string>` in `sign.ts` — HMAC-SHA256 per RFC 2104 on `io.sha256` (64-byte block, `0x36`/`0x5c` pads); `requestMac(io, token: Uint8Array, method, path, nonce, time, body)`, `responseMac(io, token: Uint8Array, nonce, status, body)` — the same strings as `Signing.kt`; `token` is the 32 bytes, decoded by `hexToBytes(hex: string): Uint8Array` from `RunInfo.token` (and from `signing.json`)
  - `class Link` (fields declared explicitly; no parameter properties): `constructor(io: Io, run: RunInfo, session: string)`; `call(path: string, body: unknown): Promise<{ status: number; json: unknown }>` — refuses non-loopback hosts; an answer with a missing or wrong signature, or a nonce other than the one sent, throws `LinkError('IDE not reachable')`; never retries.
  - `checkVersions(link: Link, ours: { protocol: number; pluginVersion: string }): Promise<{ fits: boolean; olderHalf?: 'IDE plugin' | 'Claude plugin'; text: string }>` in `link.ts` — the session's first request: `POST /v1/state` with `ours`, then `versionFits(ours, answer)` (Task 2); `olderHalf` is the answer's when present, else the side with the lower protocol.
  - `callTool(link, name, input, deadlineMs): Promise<string>` — follows `{ job }` with `/v1/jobs/<id>/wait` in ≤ 25 s steps until done or the deadline, then returns "still running; call customization_list for the result".
  - `realPath(io, p): Promise<string | null>` — `(await io.stat(p, { resolve: true })).realPath` (links followed, `.`/`..` folded; null when absent); the old component walk with `io.list` only if `stat` turns out unavailable (record it); `isInPrivateFolder(io, privateRoot, p, os: OsFamily)`, `answerPathAllowed(io, workRoot, p, os: OsFamily)` — case-insensitive for `mac` and `windows` (a case alias keeps its own spelling in `realPath`, §18.7); a target that does not exist yet (`stat` rejects ENOENT) is judged by its parent's `realPath`.
  - `guardedPaths(input: Record<string, unknown>): string[]` in `guard.ts` — every string among `file_path`, `path` and `notebook_path` (Read/Write/Edit `file_path`, NotebookEdit `notebook_path`, Grep/Glob `path`, findings §18.12).
  - `claudeVersionOk(v: string): boolean` (≥ 2.1.328)
  - `linkOffText(state: 'no-ide' | 'not-installed' | 'link-off' | 'waiting', ide?: string): string` — the spec's wording.

- [ ] **Step 1: Write the failing tests** (`node --test`; `FakeIo` counts `fetch` calls)

```ts
test('signatures match the contract vectors', async () => { /* signing.json, both directions */ })
test('hmac-sha256 on sha256 matches openssl', async () => { /* findings §18.17: key 000102…1f, message "monet-req-v1\nPOST\n/tool/echo\nn0nce\n1700000000\nabc" → 4a75039a41dda5e3a38b617c7d5f5d29966a9f6a26f175256eed013c1fd35cc9 */ })
test('picks the IDE that has the session folder open, else the newest', …)
test('ignores run files with a non-loopback host', …)
test('unsignedAnswerIsRefused', async () => {
  for (const bad of [noSignature, macUnderOtherToken, macForOtherNonce]) { const io = fakeIo(bad)
    await assert.rejects(callTool(new Link(io, run, 's1'), 'customization_apply', { id: 'x' }, deadline), /IDE not reachable/); assert.equal(io.fetchCalls, 1) } })
test('tool call follows the job until done', …)                     // contract/apply-cutoff-then-list.json
test('stops at the deadline with the list hint', …)
test('version mismatch names the older half', …)                    // checkVersions over contract/version-mismatch.json
test('os names map to one family', () => { for (const [n, f] of [['Darwin','mac'],['darwin','mac'],['Mac OS X','mac'],['Linux','linux'],['linux','linux'],['win32','windows'],['Windows 11','windows']]) assert.equal(osFamily(n), f) })
test('replays every per-tool contract pair', …)                     // loop over contract/tools/*.json; count == tools.json size
test('private-folder guard: direct, .., symlink, case alias, new file, each path field', …)   // a real temp dir with a real symlink, through a FakeIo over node:fs (stat → fs.realpath); file_path, path and notebook_path
test('answer paths outside the work folder are refused', …)
test('claude version floor 2.1.328', () => { assert.equal(claudeVersionOk('2.1.327'), false); assert.equal(claudeVersionOk('2.1.332'), true) })
test('link-off texts are distinct', () => { assert.notEqual(linkOffText('not-installed'), linkOffText('link-off')) })
```

- [ ] **Step 2:** `./gradlew connectorTest --no-scan` → FAIL.
- [ ] **Step 3:** Implement (erasable TypeScript only).
- [ ] **Step 4:** `./gradlew connectorTest connectorTypecheck --no-scan` → PASS; `build/test-results/connector/junit.xml` lists 16 tests (2 from Task 2 + 14), `skipped="0"`.
- [ ] **Step 5: Commit** `feat(connector): link logic, signing, job waiting and path guards`

---

## Task 21: The mod (`register.tsx`)

**Files:**
- Modify: `claude-plugin/hooks/register.tsx`, `claude-plugin/hooks/hooks.json`
- Create: `claude-plugin/hooks/register.test.tsx` (`claude-code/testing`)
- Create: `claude-plugin/README.md` (what the connector touches, §8.5; the mods API calls and hosts it uses; a note that `network.hosts` declares and does not enforce; the §6.7 recovery steps)
- Create: `connector/validate-snapshot.txt` (checked-in output of `claude plugin validate claude-plugin`, absolute paths normalized to `<repo>` so the snapshot is machine-independent) and `connector/tests/readme.spec.ts` (fails if the README's call and host list differs from the snapshot)
- Modify: `connector/tsconfig.json` (add `../claude-plugin/hooks/register.tsx` and the generated types; `"jsx"` as the types require)
- Not needed (Task 4: sibling imports work, findings §18.15; kept for reference) — Modify (only if Task 4 recorded "no sibling imports"): root `build.gradle.kts` — `bundleConnector` writes the concatenated `build/claude-plugin-src/hooks/register.tsx` (`hooks/lib/*.ts`, then `register.tsx` without its `./lib/` imports); `claudePluginShipped` then takes `hooks/register.tsx` from there and no longer includes `hooks/lib/**`

**Interfaces:**
- Consumes: `hooks/lib/*` (Task 20), `tools.json`, the generated types (Task 4; `types/VERSION` is the version on line 1, then `#` comment lines: read line 1 only; `claude-code-tools/index.d.ts` varies by account and build).
- Produces: tools `mcp__monet__<name>` for every entry of `tools.json`; command `/monet` (link state, IDE choice).

- [ ] **Step 1: Write the failing tests** (the kit answers nothing by itself: the test registers `on('fs.read' | 'fs.list' | 'fs.exists' | 'http.fetch' | 'process.run', …)` stubs in the shape Task 4 recorded; the `http.fetch` stub is a fake IDE that signs answers with the `contract/signing.json` token)

```tsx
test('registers every tool upfront', …)                 // $.tool.register for each tools.json name, isDeferred:false
test('tool.run matcher reaches customization_list', …)   // fires tool.run for mcp__monet__customization_list → the stubbed IDE was called once
test('tool.call for our tools passes through', …)        // next() called; no answer given there
test('denies each file tool in the private folder', …)   // one case per tool: Read/Write/Edit file_path, NotebookEdit notebook_path, Grep/Glob path (findings §18.12; Grep/Glob may be absent from a build's tool table: the cases send the event directly and assume nothing about the table)
test('denies a Write to a not-yet-existing file in the private folder', …)
test('a guard that throws denies', …)                    // stub fs.stat to throw → deny (through the next.called .catch)
test('link off → plain explanation', …)                  // no run file → linkOffText('no-ide')
test('older Claude Code → says the minimum', …)          // $.session.version '2.1.327'
test('work folder offer once per session', …)            // $.command.run({ command: 'add-dir', args }) from turn.complete, only once; the /add-dir text when it rejects
test('the connect command registers by name', …)         // $.command.register({ name: 'monet', … })
```

- [ ] **Step 2:** `claude plugin test claude-plugin` → FAIL.
- [ ] **Step 3:** Implement: `session.start` → version check from `$.session.version`, `$.tool.register` per tool (`isDeferred: false`), then `$.command.register({ name: 'monet', description, argumentHint })` last, inside `try/catch`; `on('tool.run', { tool: /^mcp__monet__/ }, …)` with `.catch(() => ({ deny: 'Monet connector error' }))` → `callTool`; `on('tool.call', { tool: ['Read','Write','Edit','NotebookEdit','Grep','Glob'] }, …)` → `{ deny }` when any of `guardedPaths(input)` (`file_path`, `path`, `notebook_path`) `isInPrivateFolder`, or when `realPath` returns null inside the private root, with `.catch(($, e, next) => next.called ? next(e) : { deny: … })` (the generated types' pattern); Grep and Glob stay in the list (absent from this machine's tool table, present in other builds: harmless); every `$.ui.ask` in `try/catch`. `Io` built from literal `$.…` calls only. OS = `osFamily(<output of $.process.run(['uname','-s'])>)` (`osFamily('win32')` when that fails and `$.env.get('APPDATA')` is set); HOME from `$.env.get('HOME')`. Session id for `new Link(io, run, session)` (`X-Monet-Session`): `await $.session.id()` (findings §18.10; no random fallback). The first call of a session is `checkVersions` (Task 20). Work folder: `$.command.run({ command: 'add-dir', args: <work folder> })` started from `turn.complete` (after `next(e)`, not awaited; it rejects from `tool.run`), once per session; success is read from `classic.DirectoryAdded` (the result is `{}` either way); where it rejects, cannot be drawn, or the person declined, the answer says "type `/add-dir ~/.monet`" (findings §18.16).
- [ ] **Step 4:** `claude plugin test claude-plugin` → all 10 pass. `claude plugin validate claude-plugin` passes; write its output, absolute paths normalized, to `connector/validate-snapshot.txt`; `./gradlew connectorTest --no-scan` passes including `readme.spec.ts` (1 test, normalizing the same way): `build/test-results/connector/junit.xml` lists 17 tests. Record both outputs in the ledger.
- [ ] **Step 5: Commit** `feat(connector): the mod serving the tools after the permission check`

---

## Task 22: Startup check and upgrade handling

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/startup/StartupReconciler.kt` (the runner of the `RECONCILE` job; `StartOnce` submits it, Task 18)
- Modify: `backend/src/main/kotlin/com/gafner/monet/engine/CustomizationEngine.kt`: the `RECONCILE` branch (Task 16's stub) becomes `reconcileReport(StartupReconciler(…).reconcile())`
- Modify: `backend/src/test/kotlin/com/gafner/monet/engine/FakePlatformGateway.kt` (Task 14): `var onInstall: () -> Unit` (runs when `installAndLoad` starts, before the copy; may throw); `val disabledIds: MutableSet<String>` (backs `isDisabled`); `val extraInstalled: MutableList<PluginInfo>` (added to `installedCustomizations()`); `fun restartedGateway(): FakePlatformGateway` (same `pluginsDir` files and `disabledIds`, nothing loaded, empty call lists; every installed id in `disabledIds` is also in `inPluginSetNotLoaded`, as 263 keeps the descriptor of a plugin it found disabled at startup, findings §18.20)
- Test: `backend/src/test/kotlin/com/gafner/monet/startup/StartupReconcilerTest.kt` (declares `class SimulatedExit : Error()`: an `Error`, so the pipeline's handlers never swallow it, Task 14)

**Interfaces:**
- Consumes: Tasks 12–15; `ApplyPipeline.installApplied` (Task 14) for pending and in-flight builds.
- Produces: `class StartupReconciler(gw, records, applied, pipeline: ApplyPipeline, lifecycle: Lifecycle, ui) { suspend fun reconcile(): List<Report> }`; `fun reconcileReport(reports: List<Report>): Report` (top level, same file) — the one `Report` the `RECONCILE` job returns: `outcome = LOADED`, `id = "*"`, `message = "<n> checked, <m> need attention"`, `problems` = one `"<id>: <OUTCOME> <message>"` line per report whose outcome is not `LOADED`. Per-id results also go to `CustomizationRecord.reconcileState`.

- [ ] **Step 1: Write the failing tests** (fake gateway; stores on temp dirs)

```kotlin
@Test fun installsPendingBuildFirst() { /* a: pending build (from a "restart needed"); b: in flight → the first installAndLoad in gw.calls is a's, b's comes after; applied.pending() is empty; a is LOADED and wanted */ }
@Test fun crashBetweenUninstallAndInstallRecoversAtStartup() {
  pipeline.apply(id); gw.onInstall = { throw SimulatedExit() }; assertFailsWith<SimulatedExit> { pipeline.apply(id /* source now h2 */) }   // the real pipeline leaves the real marks
  val fresh = restartedGateway(); reconciler(fresh).reconcile(); assertTrue(records.get(id)!!.wanted); assertEquals("h2", applied.currentHash(id)); assertTrue(applied.inFlight().isEmpty()) }
@Test fun truncatedJarIsReplaced() { /* installed jar cut in half, not loaded, record wanted → reinstalled from applied current */ }
@Test fun rebuildsWhenBranchDiffers() { /* record builtForBranch "253", ide 263, jar present but refused → pipeline.rebuild called with the applied hash; the compiler never sees the source dir */ }
@Test fun userUninstallSetsWantedOff() { /* wanted=on, lastSeenInstalled=true, same branch, jar missing, no in-flight → wanted=false, nothing installed */ }
@Test fun pluginsPageDisabledSetsWantedOff() { /* jar present, gw.isDisabled(id), restartedGateway() → wanted=false, state "switched off in Plugins settings"; no "installAndLoad:" or "uninstall:" call for it (stale descriptor, Task 14) */ }
@Test fun missingSnapshotSaysNeedsApply() { /* applied store dropped → reconcileState "needs Apply", nothing compiled */ }
@Test fun changedSourceIsFlaggedNotCompiled() { /* source hash != appliedHash → changedSinceApply; compiler not called */ }
@Test fun unknownPrefixedPluginIsReportedNotLoaded() { /* gw.installedCustomizations() has an id with no record → reported "unknown customization"; no install */ }
@Test fun preflightRestartLeavesRestartToApply() { /* missing jar + preflight RestartNeeded → reconcileState "restart to apply" */ }
@Test fun assignsUpdateSourceToOurOwnPlugin() { reconcile(); assertTrue("assignUpdateSource:com.gafner.monet" in gw.calls) }
@Test fun reconcileReportNamesEachIdNotLoaded() { val r = reconcileReport(listOf(Report(Outcome.LOADED, "a", "ok"), Report(Outcome.RESTART_NEEDED, "b", "x")))
  assertEquals(Outcome.LOADED, r.outcome); assertEquals("*", r.id); assertEquals(listOf("b: RESTART_NEEDED x"), r.problems) }
```

- [ ] **Step 2:** `./gradlew :backend:test --no-scan --tests '*StartupReconcilerTest*'` → FAIL.
- [ ] **Step 3:** Implement per §6.6, in this order (§6.3's crash table: a pending build is installed "before anything else"): pending → in-flight → per record (installed jar hash vs applied current; branch; Plugins-page state; snapshot present) → unknown prefixed plugins → our own update source. No dialogs at startup (§6.6): startup code never calls `Messages` or `DialogWrapper` (a review check, not a test: the fake quiescer cannot see a dialog).
- [ ] **Step 4:** Same command → PASS, 12 tests.
- [ ] **Step 5: Commit** `feat(startup): reconcile records, applied store and installed jars at startup`

---

## Task 23: IDE Starter tests (tier b)

**Files:**
- Create: `backend/src/main/kotlin/com/gafner/monet/testbridge/MonetTestBridge.kt` (`@Service(Service.Level.APP)`; every method refuses unless `System.getProperty("monet.testBridge") == "true"`; `fun applyAndWait(id: String, maxMs: Long): String` (report JSON), `fun createFromFixture(id: String, fixtureDir: String): String`, `fun disable(id: String): String`, `fun remove(id: String): String`, `fun noteOf(id: String): String`, `fun linkPort(): Int`, `fun runFilePath(): String`, `fun setSkipHideBeforeUnload(skip: Boolean)` (calls `CustomizationEngine.setSkipHideForTests(skip)`, Task 16), `fun openSettingsLater(configurableId: String)` (opens Settings with that configurable selected, `""` = its default page, through `invokeLater`, without waiting), `fun closeModalDialogs(): Int` (closes every showing modal `DialogWrapper` with the cancel code; returns how many))
- Create: `src/uiTest/kotlin/com/gafner/monet/ui/MonetStarterSupport.kt` (context with the built zip, `-Didea.is.internal=true`, `-Dmonet.testBridge=true`, a temp `user.home`; Driver stub `@Remote("com.gafner.monet.testbridge.MonetTestBridge", plugin = "com.gafner.monet/Monet.backend")`; `readIdeaLog()`; `waitForUnloadChecks()` = 20 s after the last unload; notifications through the Driver notifications stub; product from `System.getProperty("monet.uiTest.product", "IU")`)
- Create: `src/uiTest/kotlin/com/gafner/monet/ui/ToolWindowLeakTest.kt`, `RestartTest.kt`, `UpdateSourceTest.kt`, `OwnUnloadTest.kt`, `RustRoverCompileTest.kt`
- Create: `src/uiTest/resources/customizations/{tool-window,compose-tool-window,status-widget}/**`
- Modify: root `build.gradle.kts`: `uiTest` excludes `*RustRoverCompileTest*` (`filter { excludeTestsMatching(…) }`); `uiTestRustRover`, a second `Test` task with the same uiTest configuration plus `systemProperty("monet.uiTest.product", "RR")` and a filter including only `*RustRoverCompileTest*`. Record the RustRover build (2026.3.1.1 = 263.7307.349) against the Starter/Driver version in the ledger.

**Interfaces:**
- Consumes: the built zip; the test bridge through Driver.

- [ ] **Step 1: Write the tests** (`@Tag("ui")`)

```kotlin
@ParameterizedTest @ValueSource(strings = ["tool-window", "compose-tool-window"])
fun visibleToolWindowIsFreedAfterChangedApply(fixture: String) { /* apply, show its tool window, restart (layout restore), apply a changed version, remove; waitForUnloadChecks();
  idea.log has no "expected to unload but are still referenced"; no "Restart advised" notification; noteOf(id) == "" */ }
@Test fun negativeControlWithoutHideFails() { /* setSkipHideBeforeUnload(true); same steps; waitForUnloadChecks(); the log line IS present and noteOf(id) is set */ }
@Test fun customizationsSurviveRestart() { /* two applied; restart same context; both loaded; reconcile reports nothing rebuilt; no dialog */ }
@Test fun editedSourceAfterRestartStillRunsSnapshot() { … "changed since the last apply" }
@Test fun oldBranchBuildIsRebuiltAtStartup() { /* IDE stopped: rewrite the jar's until-build to 253.* AND the record's builtForBranch to "253"; start; rebuilt and loaded */ }
@Test fun switchedOffInPluginsStaysOff() { /* … stays off after the restart; then switch it on in the Plugins page without restarting and applyAndWait → RESTART_NEEDED, never an exception or a second descriptor (the IDE still holds the one it found disabled at startup, findings §18.20, Task 14) */ }
@Test fun updateSourceLeavesNoNotice() { /* assert the registry flag platform.enable.plugin.update.source.feature is on (the 263.8311.100 default, Task 9); apply; run the update check; no "Unable to identify where" notification. Control: a plugin dropped in without assignment shows it */ }
@Test fun openDialogsBlockApply() { /* (moved from Task 16: headless light tests cannot show a dialog) openSettingsLater(""); applyAndWait → BLOCKED after about 10 s, message names the dialog's title ("Settings"); closeModalDialogs() == 1;
  openSettingsLater(PluginManagerConfigurable.ID); applyAndWait → BLOCKED within 2 s; closeModalDialogs(); applyAndWait → LOADED */ }
@Test fun ownPluginUnloadsCleanlyWithLinkRunning() { /* link on, one apply; unload com.gafner.monet through Driver; port closed, run file gone, no K2JVMCompiler process; waitForUnloadChecks(); no "still referenced" line naming com.gafner.monet */ }
@Test fun rustRoverCompilesAndLoadsCompose() { /* uiTestRustRover: compose fixture → LOADED */ }
```

- [ ] **Step 2:** `./gradlew uiTest --no-scan` and `./gradlew uiTestRustRover --no-scan`. If `negativeControlWithoutHideFails` does not see the leak, the leak test is vacuous: stop and report.
- [ ] **Step 3:** Fix what fails in the owning task's code, not in the tests.
- [ ] **Step 4:** Both commands → pass: `uiTest` 11 tests (10 here: the parameterized test counts 2, plus 8 others; and Task 2's `StarterSmokeTest`), `uiTestRustRover` 1 test; counts recorded.
- [ ] **Step 5: Commit** `test(ui): leak per fixture with negative control, restart cases, update source, own unload, RustRover`

---

## Task 24: The gate, the by-hand checklist and the first real run

**Files:**
- Modify: root `build.gradle.kts`: task `verifyTestCounts` (`-Ptier=a|b`; reads only the result folders listed for that tier, so stale `uiTest` XML from an earlier tier-b run is never counted in tier a; fails when a listed folder is missing, on any `skipped`, `errors` or `failures` > 0, and when a suite's `tests` is below `docs/testing/test-counts.properties`; `mustRunAfter` every test task and `connectorTest`)
- Create: `docs/testing/test-counts.properties` (keys `<tier>.<result folder>`, e.g. `a.backend/build/test-results/test`, `a.build/test-results/test`, `a.build/test-results/connector`, `b.build/test-results/uiTest`, `b.build/test-results/uiTestRustRover` → minimum, summed from each task's "PASS, N tests")
- Create: `docs/testing/by-hand-checklist.md` (numbered, with expected results: A. `runIde` sandbox + `claude --plugin-dir claude-plugin` → `/monet` shows "linked · allowed" after **Allow**; B. "create a tool window with a button that shows the current branch" → visible within about 10 s of Claude finishing; C. interrupt during an apply → `customization_list` shows the result; D. link switched off → the connector says so; E. restart the sandbox IDE → the tool window is back; F. remove → gone, source in trash; G. README list matches `claude plugin validate`)
- Modify: the spec's and this plan's status lines with what was built and the results.

- [ ] **Step 1:** Tier a: `./gradlew check verifyTestCounts -Ptier=a --no-scan --rerun-tasks --no-build-cache` → PASS.
- [ ] **Step 2:** Tier b: `./gradlew uiTest uiTestRustRover verifyTestCounts -Ptier=b --no-scan` → PASS.
- [ ] **Step 3:** Tier c: `claude plugin validate claude-plugin`, `claude plugin test claude-plugin`, then checklist A–G, writing each result into the checklist file.
- [ ] **Step 4:** Update the status lines and `docs/research/README.md`.
- [ ] **Step 5: Commit** `docs: part 1 results, test-count gate and by-hand checklist`

---

## Not in this plan (part 2, §11)

Checking tools (`ide_trigger`, `ide_screenshot`, `ide_describe_api`), skill/rules/recipes and the recipe tests, setup in both directions (IDE installs the Claude plugin; "Install and connect" from Claude Code, with the Starter test of our own zip's live install), the customizations tool window with its "Reset the link", "Disable all customizations" and session list (§8.3, §8.4), and the connector's record of IDEs seen running (needed only for installing into a closed IDE). The frontend Compose code there needs the `org.jetbrains.kotlin.plugin.compose` Gradle plugin on the frontend module.

---

## Review rulings — round 1 (2026-11-27)

Five reviews ran on revision 1: IntelliJ 263 API names (against `origin/263.8311` and the installed IDE), the Gradle build (against IJPGP 2.20.0 sources, with an offline Gradle probe), test quality, the Claude Code mod plus spec coverage (against the 2.1.332 CLI and mods docs, with a Node 24 probe), and agy. About 75 findings, heavily overlapping. Key ones were re-checked against the 263 sources by hand (`PluginInstaller.kt:58,186-234,474-529`, `DynamicPlugins.kt:44-60`).

**Accepted (all applied above)**
- Light tests deadlock on the EDT → `MonetLightTestCase` with `runInDispatchThread() = false` and `timeoutRunBlocking` (COMP-1, TA-1).
- Module test sandboxes have neither our plugin nor `compiler/` → whole-plugin light tests in the root `src/test`; sandbox copies on every `PrepareSandboxTask`; a sandbox guard test (BUILD-1, COMP-2, TA-2, agy 3).
- Shared light-test state leaks between tests and into the user's folders → a base-class `tearDown` that undoes every platform change, and temp paths through a replaceable service (TA-7, agy 6).
- `installAndLoadDynamicPlugin` overwrites the open jar before refusing, and loads a disabled id → the gateway refuses while loaded and copies without loading when disabled; tests use one jar name and check the code that runs (COMP-5, COMP-6, TA-5, TA-6).
- `installAfterRestart` does not set the restart flag → our own staged list plus the IDE's startup script in the pre-flight (COMP-7, TA-7).
- No `jarFiles`; the classpath comes from `bootClassPathJarNames`, `ownClassPath` and `PluginModuleId` (COMP-3).
- Modality and the Plugins page: the real API, the non-modal Settings window, and a bounded EDT wait (COMP-4, COMP-11, agy 13).
- `SerializablePersistentStateComponent` needs `State()` and defaults; light services are not declared in XML (COMP-10, agy 16).
- Startup work once per IDE, also on the Welcome screen (COMP-13, agy 16).
- `-message-renderer` is not a compiler option; GCWatcher's real package; notifications through `Notifications.TOPIC`; `MessagePool` seeded directly; `assertFailsWith`; test dependencies (COMP-8/9/14/15, agy 1/2/7).
- Driver cannot call value-class or `Duration` methods → a plain-typed test bridge (COMP-12, TA-12).
- The Compose compiler plugin jar stays off `-cp` (agy 5).
- Missing pieces: extension-point checks before compile, the old-version note, the log tap and `errors(id)`, `rebuild` from the applied store, record fields for name/contributions/state, `installedCustomizations`, `create(name)`, notifications expired on dispose, `/v1/state` taking the client's protocol (agy 8–15, 18, 19; CON-11, CON-12).
- The crash case: an in-flight mark before uninstall, a crash state produced by the real pipeline, a truncated-jar case; the platform copies the jar itself, so the spec's "temporary file" row was wrong and is fixed (TA-4, agy 11).
- Vacuous or unfeasible tests rewritten: forbidden constructs as well-formed XML with a control; snapshot edits during the copy; three bad-answer cases with one fetch each; the quiet wait's bound; cancel/timeout with a live-process check; the queue's waiter started undispatched; the Compose proof renders once; log capture with a marker; contract file counts; split first/second apply calls (TA-8–TA-13).
- Missing §10.2 tests added (TA-15, CON-15).
- Header names case-insensitive (agy 17).
- Connector: `node --test` needs a quoted glob and a lockfile; node tests live in `connector/`, away from `claude plugin test`; the kit answers nothing, so tests stub `fs`/`http`/`process`; the `tool.run` matcher is a regex; gating hooks deny on error, including for a new file; `Io` is built from literal `$` calls with async time, `text`, lowercased headers and no timers; links are found by walking; the command registers by `name`; the generated types are committed; `network.hosts` sits in `plugin.json`, declares only, and needs 2.1.328, so the floor moves there (CON-1–CON-14, BUILD-3/4, TA-3).
- Build: JirAI's full `uiTest` shape, a configuration-cache-safe zip check and claude-plugin copy, no searchable options in part 1, a JBR 25 toolchain and CI Java 25, the real `lib/modules` layout, the tools.json resource copy, recording the Compose jar's coordinate (BUILD-5–BUILD-12).
- A test-count gate that fails on skipped or missing tests (TA-14).

**Rejected**
- *Use IJPGP's built-in `testUi` source set (BUILD-5 option).* JirAI's `uiTest` shape is proven on this machine; keep it.
- *Rename node tests to `.spec.ts` inside `claude-plugin/` (CON-3).* Moving them to `connector/` keeps them out of both the kit and the zip with no exclude list.
- *A pure-TS SHA-256 fallback (CON-8).* The mods docs list `crypto.subtle`; Task 4 confirms it.
- *`/bin/realpath` through `$.process.run` (CON-6 option).* Walking components with `$.fs.list` needs no extra program and refuses links outright, which is what the guard wants.
- *Read the IDE's own post-unload signal for the note (spec §6.3 step 7 wording).* The engine uses its own weak reference, checked after the IDE's 15 s window; the user still sees the IDE's own notification. The effect is the same and needs no extra internal call.

---

## Pre-flight rulings (2026-11-28)

The pre-flight scan (`.superpowers/sdd/2026-11-27-live-ide-customizations-part1/preflight.md`, 68 non-OK rows) was checked against this plan, the spec and the repo. Applied in revision 3, one line per finding (scan id → what changed, where):

- P05 → `MonetLightTestCase` starts minimal (Task 2); Task 5 adds the temp paths through `MonetPathsService.useForTests(paths, parent)` (no second constructor, no `replaceService`) and `testPathsServiceUsesTempRoots`.
- P06 → Task 2's `tearDown` does platform-only cleanup; Task 8 adds a per-test `gw` and deletes the IDE's startup action script.
- P07 → Task 20 `checkVersions(link, ours)` calls `versionFits` on the session's first `/v1/state`; Task 21 calls it first.
- P09 → Task 2 no longer sets `-Didea.is.internal` / `-Dmonet.testBridge` on the Gradle JVM; only Task 23's `MonetStarterSupport` sets them.
- P14 → Task 21: `bundleConnector` writes `build/claude-plugin-src/hooks/register.tsx`; `claudePluginShipped` then drops `hooks/lib/**`.
- P16 → Task 4 asks whether the mods API has a session id; Task 21 uses it or hex of `io.random(16)`.
- P18 → Task 6 consumes only `CustomizationId`; the copier takes plain paths.
- P27 → Task 14: `compose = declaredModules.contains("intellij.platform.compose")`.
- P30 → Tasks 9 and 11 consume `TestPluginJars` and `MonetLightTestCase.gw`.
- P32 → Task 14: `NeedsRestart` from `installAndLoad` is `LOAD_FAILED`, stated.
- P33 → Task 8: "the only file in `gateway/`" importing plugin internals; `PlatformUiQuiescer` may too.
- P36 → Task 16: `errors(id)` adapts to `errorsOf(id.pluginId, Instant.ofEpochMilli(lastLoadedAt))`.
- P38 → Task 14: `PackResult.Mismatch` → `INVALID`; test `packMismatchIsInvalid`; the fake parses the real jar's `plugin.xml`.
- P39 → Task 14 rollback reinstalls `applied.currentJar(id)` (spec §6.3 step 8 "last good" = the build loaded before this apply); test fixed; Task 12 states that `setCurrent` moves the old current to `lastgood`.
- P41 → Task 12 defines `linkAllowed` null / false / true; Task 18 defines `allow()`, `deny()` (sets null), `allowed`, `recordsLinkOff()`.
- P42 → Task 20 `osFamily(name)` maps `uname`, node and Java OS names to `mac | linux | windows`; new test; Task 21 uses it.
- P45 → Task 22 `reconcileReport(reports): Report` folds the list into the one `RECONCILE` report; test `reconcileReportNamesEachIdNotLoaded`.
- P46 → Task 16 has a `RECONCILE` stub; Task 22 modifies `CustomizationEngine.kt`.
- P47 → Task 14 `installApplied(id, jar)` (steps 3–9 without compile) and its test; Tasks 15 and 22 call it.
- P49 → Task 16 `CustomizationEngine.setSkipHideForTests` / `PlatformUiQuiescer.skipHideForTests` (bridge property required) with `testSkipHideOnlyWithTestBridge`; Task 23's bridge calls it.
- P50 → fake `calls` are `"<method>:<plugin id>"`; Task 14's test checks `"assignUpdateSource:${id.pluginId}"`.
- P51 → Task 14 lists every fake member (`installedJar` property renamed `lastInstalledJar`); Task 22 modifies the fake (`onInstall`, `disabledIds`, `extraInstalled`, `restartedGateway()`); `SimulatedExit : Error()`; the pipeline never catches `Error`.
- P55 → `@Serializable` on `AttributedError` (Task 9, `time: Instant` → `timeMillis: Long`), `CompileError` (Task 10), `Outcome`, `Contribution`, `Report`, `JobId` (Task 13), `CustomizationView` (Task 16).
- P58 → Task 19 adds the `monet.contractDir` provider to the root `:test` task.
- P59 → HMAC key is the 32 decoded bytes; vectors made with `openssl … -mac HMAC -macopt hexkey:` (Global, Tasks 17 and 20).
- P60 → Task 18: the server enforces 403 before approval itself; `boundAddress()`, idempotent `start()`, route matching, `stop()` clears routes, a test stub for `/v1/state`; Task 19 registers its routes from `LinkServer.start()`.
- P62 → Task 19 `contractFiles()` excludes `signing.json`.
- P67 → counts stated: Task 3 (2), Task 11 (5), Task 23 (`uiTest` 11, `uiTestRustRover` 1).
- P68 → Task 23: `uiTest` excludes the RustRover test; `uiTestRustRover` includes only it.
- T00 → Task 0 Step 2 ticked (commit `5977ebf`, branch created); ledger path corrected.
- T01 → Task 1 adds `kotlin.stdlib.default.dependency=false`, Java 25 in all three workflows, the three library aliases (`opentest4j` kept: the platform test framework needs it at run time), and picks our `plugin.xml` from `getResources` by id.
- T02 / F07 → `@types/node` (24.x, exact) in `connector/package.json`.
- T03 → `checkZipLayout` also forbids stdlib, reflect, script-runtime, coroutines and annotations jars under `lib/`.
- T04 / F16 → the scratch spike copy is renamed to `monet-spike` before use.
- T05 → `sha256Hex` defined in `CustomizationId.kt`; `private` property renamed `privateDir`; test files named; Task 5 also runs `SandboxGuardTest` (3 tests).
- T06 → `timesOut` uses `runBlocking<Unit>`; the copier checks wall-clock time and walks entries sorted by name.
- T07 → `use-idea-classloader` and an arbitrary root attribute added to the forbidden map (spec §6.1 "any attribute").
- T08 / F03 → the two open-ended gateway tests pin the observed 263 result as literals.
- T09 → "PASS, 12 tests (or 11)".
- T10 → new `testLocatorThrowsWhenCompilerFolderEmpty` (count 2 + 10 now true); helper functions added to the base class; searchEverywhere placeholders resolved by the implementer and recorded.
- T11 → "PASS, 5 tests"; the duplicate-entry test builds its inputs by hand.
- T12 → split commands; `RecordStoreUnitTest.recordStoreWorksWithoutAnApplication` with a `RecordsModel` fallback (also F09); count 8 + 2.
- T14 → `rebuildUsesSnapshotNotSource` defines `hash`; count 27.
- T15 → enable goes through `installApplied`.
- T16 / F05 → `testModalDialogBlocksWithinBound` enters modality with `LaterInvocator.enterModal` and expects `Blocked("a dialog")` (headless has no window); the Plugins-page test moved to Task 23 `openDialogsBlockApply`, which also checks the dialog title; count stays 12.
- T17 → see P58, P59.
- T18 → see P41, P60, F08; start-time fallback (F13); count 4 + 11.
- T19 / F20 → `ToolsDefinition`, `ToolHandlers(engine, waitCap)` declared; `testWaitIsCappedAtTheLimit` uses a 200 ms cap and a real apply.
- T20 → count 15 (2 + 13).
- T21 → see P14, P16, P42; connector suite 16 after `readme.spec.ts` (P65).
- T22 → `installsPendingBuildFirst` described; `noDialogs` (vacuous) replaced by the report-fold test plus a review rule; order pending → in-flight (F11).
- T23 → see P09, P49, P67, P68, F05; bridge gains `openSettingsLater`, `closeModalDialogs`.
- T24 → `verifyTestCounts -Ptier=a|b` reads only that tier's result folders (no stale `uiTest` XML).
- F01 → Global Constraint: light tests have block bodies returning `Unit`; all 48 `fun testX() = run { … }` rewritten; `run` returns `Unit`.
- F02 → `testAvailablePluginsExcludeDisabled` asserts while the plugin is loaded but disabled, with a control; `noDialogs` replaced (T22).
- F04 → per-project `--tests` commands (Global; Tasks 10, 12, 18).
- F08 → Global and Task 18: `StartOnce.trigger()` is a no-op in unit-test mode unless `optInForTests(parent)`; test `testStartOnceIsNoOpInUnitTestModeWithoutOptIn` checks the real run folder.
- F10 → Task 14: only calls before the uninstall time out; `gatewayCallThatHangsReturnsBlocked` hangs the pre-flight; new `installAfterUninstallIsNotTimedOut`.
- F13 → Task 18 start-time fallback.
- F15 → Global: prefix matches use `com.gafner.monet.c.`.
- F21 → Task 14 `oldVersionNotFreedSetsNote` passes its `TestScope` as `scope`.
- (extra) Task 5 / Task 16: consumers read `MonetPathsService.paths` per use; the engine builds its parts per job, so app services do not keep a finished test's temp paths.

**Dropped or partly dropped (not real as stated)**
- T01 "drop `opentest4j`": kept; the platform's JUnit 4 test framework fails without it at run time.
- "Comment-only test bodies" in Tasks 5, 7, 11, 16, 20, 21 and 23: each carries its expected behaviour and is a fill-in, not a defect; only the open-ended ones (F03) were changed.
- T23 "`negativeControlWithoutHideFails` reads inverted": the scan itself found the logic right; unchanged.

**Left for Jonathan (needs a product decision; plan unchanged)**
- F12: spec §6.3 step 7 says the "old version freed" note comes from the IDE's own post-unload check; the plan (round-1 rejection) uses its own weak reference after 20 s. Recommendation: amend the spec to the plan's wording (same user-visible effect, no extra internal hook); until then the spec text and the plan differ here.
- F06: the secure-folder code is POSIX-only, so on Windows the engine cannot start, while spec §2 says nothing is designed to exclude Windows. Recommendation: accept for v1 (Windows untested) and record it as a known limit in the spec's §13 open risks; an owner-only ACL path is part 2 work.

---

## Execution rulings folded in (2026-11-28)

Rulings and facts from executing Tasks 1–11 (ledger `.superpowers/sdd/2026-11-27-live-ide-customizations-part1/progress.md`), applied in revision 4. One line per ruling (source task → where it went, what changed):

- Task 4 → Task 20: `Io` has `sha256(bytes)` and `random(n)`, no HMAC (`crypto.subtle` has only `digest`, findings §18.17); `sign.ts` builds HMAC-SHA256 on `io.sha256`; new test `hmac-sha256 on sha256 matches openssl` (§18.17 vector); suite 16.
- Task 4 → Task 21: `X-Monet-Session` is `await $.session.id()`; the `io.random(16)` fallback is dropped.
- Task 4 → Global Constraints, Tasks 20 and 21, spec §7.3: the path guard reads `file_path`, `path` and `notebook_path` (`guardedPaths`, Task 20); the per-tool test names each field.
- Task 4 → spec §7.3: the mod itself writes no settings file; Claude Code's own add-dir prompt may offer to remember the folder, which is the user's choice.
- Task 4 → Task 20: `realPathByWalk` replaced by `realPath(io, p)` over `$.fs.stat(p, { resolve: true }).realPath` (`Io.stat` added); the walk only if `stat` is unavailable; Task 21's throwing-guard test stubs `fs.stat`.
- Task 4 → Global Constraints, Task 21: the `tool.call` guard's `.catch` is `($, e, next) => next.called ? next(e) : { deny }`, as the generated types show.
- Task 4 → Task 21: `connector/validate-snapshot.txt` and `readme.spec.ts` normalize absolute paths.
- Task 4 → Task 21: Grep and Glob stay in the guard list; tests do not assume they are in a build's tool table.
- Task 4 → (no change): `allowImportingTsExtensions` was already in `connector/tsconfig.json` since Task 2.
- Task 4 facts → Task 21: no `bundleConnector` (sibling imports work, §18.15); the work folder is added with `$.command.run({ command: 'add-dir', … })` from `turn.complete`, success read from `classic.DirectoryAdded`, the `/add-dir` text kept as fallback (§18.16); `types/VERSION` is read from line 1 only.
- Task 5 → Task 18: `StartOnce.trigger(osName)` on Windows starts nothing, logs and notifies once "Monet does not run on Windows in this version"; new test `testStartOnceOnWindowsStartsNothing`; `:test` count 12.
- Task 5 → Task 5 Interfaces (done task; a stated interface later tasks consume): `MonetPaths.monetConfig` (`<ideConfig>/monet`) and the three managed roots, as built.
- Tasks 7 and 9 → Task 14: `gw.collidingIds(actionIds, toolWindowIds, replacing = own id)` non-empty → `INVALID` before compiling, one "refused: id … is already registered" per id; new test `collidingIdIsInvalidBeforeCompile`; fake gains `collidingIds`.
- Task 9 → Task 14: `replacing` is always the customization's own plugin id, for `preflight` and `collidingIds`; new test `passesOwnIdAsReplacing`; fake gains `lastPreflightReplacing`.
- Task 9 → spec §6.5, Task 23: the update-source feature flag is on by default in 263.8311.100; `updateSourceLeavesNoNotice` asserts it is on instead of setting it.
- Task 9 → Tasks 13, 14, 16: `errorsOf` attributes at query time, so the pipeline reads it right after `installAndLoad`, before any rollback, into the new `Report.loadErrors` (Task 13); the engine's `errors(id)` includes them (Task 16). Placed in the pipeline (Task 14) rather than the engine alone, because the load happens there; new test `loadErrorsReadBeforeRollback`; fake gains `nextInstallErrors`; `testThrowingLoadPutsLastGoodBack` also checks `errors(id)`.
- Task 9 (minor) → Task 14: unresolved classpath entries are worded "not available in this IDE: …", never "your declared …".
- Task 10 → Task 14: `CompileError.file` (absolute snapshot path) is mapped to the same relative path under `customizations/<id>/` before the report; `sources = <snapshot>/src`; new test `compileErrorNamesTheSourceFileClaudeEdited`; fake compiler gains `respond`.
- Task 10 → Task 14: `ExecutionException` / `IOException` from the compiler → `COMPILE_FAILED` with one unlocated error; new test `compilerThatCannotStartIsCompileFailed`; fake compiler gains `throwNext`.
- Task 11 → Tasks 14, 15, 16: Compose housekeeping is owned by the engine: `PlatformUiQuiescer.warmUpCompose()` once at engine start (no customization frame and none of Monet's classes on the stack) and `afterUninstall(pluginId)` → `Snapshot.sendApplyNotifications()` on the EDT; `UiQuiescer.afterUninstall` added (Task 14), called after every uninstall by the pipeline and by disable/remove (Task 15); my call: after every customization's uninstall, not only Compose ones (the old build's modules are not known there; a no-op when nothing is pending); new test `testReplacedComposeCustomizationIsCollected`; Task 16 count 13; `hidesAndRestoresAroundSwap` and `disableUninstallsAndKeepsSnapshot` check the call.
- Task 11 → Task 14 (and Task 11 Produces, a done task's stated interface): `PluginPackager.pack` is blocking, called on `Dispatchers.IO`; its temporary file is `monet-<hash12>.tmp.jar`.
- Task 8 → Tasks 14 and 15: after a timeout or cancellation around `uninstall` / `installAndLoad`, callers re-read `loaded()` / `installedJar()` (stated in Task 14's Interfaces and Task 15's Step 3; no separate test: only pre-uninstall, read-only calls are timed out).
- Task 8 (findings §18.20, disabled at IDE startup) → Tasks 14, 22, 23: new gateway member `inPluginSetNotLoaded(pluginId)`; the pipeline never installs or uninstalls such an id live (`LOAD_FAILED` while disabled, `RESTART_NEEDED` once enabled); new test `idDisabledAtIdeStartupIsNotInstalledLive`; Task 22's `restartedGateway()` models it and `pluginsPageDisabledSetsWantedOff` asserts no install; Task 23's `switchedOffInPluginsStaysOff` checks the real case after a restart.

Counts after revision 4: Task 14 33, Task 16 13, Task 18 4 + 12, Task 20 suite 16, Task 21 suite 17; Task 24's `test-counts.properties` sums these.
