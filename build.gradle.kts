import java.util.Properties
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.changelog.Changelog
import org.jetbrains.changelog.markdownToHTML
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask

plugins {
    id("org.jetbrains.intellij.platform")
    id("org.jetbrains.kotlin.jvm")
    id("rpc") apply false
    id("org.jetbrains.kotlin.plugin.serialization") apply false
    id("org.jetbrains.qodana")
    id("org.jetbrains.changelog")
}

// Compiled and tested on JBR 25, the runtime of IntelliJ IDEA 2026.3. `jvmToolchain` sets the Java toolchain and Kotlin's
// jvmTarget together. It is set here AND in `subprojects` below: a module left out would follow whatever JVM runs Gradle.
val javaToolchainVersion = 25

subprojects {
    apply(plugin = "org.jetbrains.intellij.platform.module")
    apply(plugin = "rpc")
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jetbrains.kotlin.plugin.serialization")

    kotlin {
        jvmToolchain {
            languageVersion = JavaLanguageVersion.of(javaToolchainVersion)
            vendor = JvmVendorSpec.JETBRAINS
        }
    }
}

kotlin {
    jvmToolchain {
        languageVersion = JavaLanguageVersion.of(javaToolchainVersion)
        vendor = JvmVendorSpec.JETBRAINS
    }
}

// ---- Bundled compiler and Claude plugin (packed outside lib/) -------------------------------------------------------------
// The Kotlin compiler runs as a separate process, so its jars go to <plugin>/compiler/, never lib/ (lib/ is on the plugin's
// classpath). The Compose compiler plugin jar sits there too but is only ever passed as -Xplugin=. Not transitive: the exact
// jar set is the spike's working set, listed below.
val bundledKotlinCompiler: Configuration = configurations.create("bundledKotlinCompiler") {
    isTransitive = false
    isCanBeConsumed = false
    isCanBeResolved = true
}

// The Claude plugin as shipped: only the runtime files, never the connector's tests or tooling.
val claudePluginShipped = tasks.register<Sync>("claudePluginShipped") {
    from("claude-plugin") {
        include(".claude-plugin/plugin.json", "hooks/hooks.json", "hooks/register.tsx", "hooks/lib/**", "skills/**", "tools.json", "README.md")
    }
    into(layout.buildDirectory.dir("claude-plugin"))
}

// Configured on every PrepareSandboxTask, so the test sandboxes (including the root `test` one) get the same folders as the zip.
tasks.withType<PrepareSandboxTask>().configureEach {
    from(bundledKotlinCompiler) { into(pluginName.map { "$it/compiler" }) }
    from(claudePluginShipped) { into(pluginName.map { "$it/claude-plugin" }) }
}

// ---- Tier b: UI tests, IDE Starter + Driver SDK. ROOT project only -------------------------------------------------
// The root owns the COMPOSED plugin (buildPlugin, the zip the test installs), so the root hosts them. Shape follows
// JirAI's build.gradle.kts. NO `main.output` on this classpath: a UI test drives the INSTALLED zip, never plugin classes.
// Declared BEFORE `dependencies {}` because testFramework(configurationName = "uiTestImplementation") looks the
// configuration up eagerly.
val uiTestSourceSet: SourceSet = sourceSets.create("uiTest")

// The `idea` plugin is applied by IJPGP itself; this only marks the sources.
idea {
    module {
        testSources.from(file("src/uiTest/kotlin"))
        testResources.from(uiTestSourceSet.resources.srcDirs)
    }
}

configurations.named("uiTestRuntimeClasspath") {
    // ide-starter-squashed brings junit-vintage-engine, and IJPGP strips the junit:junit it would need. This root has no
    // JUnit 4 on the uiTest classpath and no JUnit 4 UI tests.
    exclude(group = "org.junit.vintage", module = "junit-vintage-engine")
}

// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    intellijPlatform {
        intellijIdea(providers.gradleProperty("platformVersion"))

        pluginModule(implementation(project(":shared")))
        pluginModule(implementation(project(":frontend")))
        pluginModule(implementation(project(":backend")))

        testFramework(TestFrameworkType.Platform)

        // IDE Starter + Driver SDK for the `uiTest` source set (tier b).
        testFramework(TestFrameworkType.Starter, configurationName = "uiTestImplementation")
    }

    bundledKotlinCompiler(libs.bundled.kotlin.compiler)
    bundledKotlinCompiler(libs.bundled.kotlin.compose)
    bundledKotlinCompiler(libs.bundled.kotlin.stdlib)
    bundledKotlinCompiler(libs.bundled.kotlin.script.runtime)
    bundledKotlinCompiler(libs.bundled.kotlin.reflect)
    bundledKotlinCompiler(libs.bundled.kotlin.daemon)
    bundledKotlinCompiler(libs.bundled.coroutines.core)
    bundledKotlinCompiler(libs.bundled.trove4j)
    bundledKotlinCompiler(libs.bundled.annotations)

    testImplementation(libs.junit4)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kotlinx.coroutines.test) {
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    }
    // The platform test framework needs opentest4j at runtime (as in the IntelliJ Platform Plugin Template).
    testRuntimeOnly(libs.opentest4j)

    // IJPGP attaches exclude rules to every Starter dependency for kotlin-stdlib, all kotlinx-coroutines artifacts,
    // junit:junit and org.jetbrains.teamcity:serviceMessages: correct for tests that run INSIDE the platform, wrong for
    // Starter, whose test JVM never loads it. So the Starter-side libraries are added back here.
    "uiTestImplementation"(kotlin("stdlib", kotlin.coreLibrariesVersion))
    "uiTestImplementation"(libs.coroutines.core.uitest)
    "uiTestImplementation"(libs.kodein.di)
    "uiTestImplementation"(libs.junit.jupiter)
    "uiTestRuntimeOnly"(libs.junit.platform.launcher)
    // Starter's TeamCityReporter needs it unconditionally on IDE close; without it the run dies AFTER the assertions
    // passed with NoClassDefFoundError: jetbrains/buildServer/messages/serviceMessages/ServiceMessage.
    "uiTestRuntimeOnly"(libs.teamcity.service.messages)
}

intellijPlatform {
    // Step 1 runs as one process (spec 5.1).
    splitMode = false

    pluginConfiguration {
        version = providers.gradleProperty("version")
        // The Marketplace description is the README section between these two markers (as in GBrowser and the template).
        description = providers.fileContents(layout.projectDirectory.file("README.md")).asText.map {
            val start = "<!-- Plugin description -->"
            val end = "<!-- Plugin description end -->"
            with(it.lines()) {
                if (!containsAll(listOf(start, end))) {
                    throw GradleException("Plugin description section not found in README.md:\n$start ... $end")
                }
                subList(indexOf(start) + 1, indexOf(end)).joinToString("\n").let(::markdownToHTML)
            }
        }

        // The change notes are this version's CHANGELOG.md section, or [Unreleased] when it has none yet.
        val changelog = project.changelog
        changeNotes = providers.gradleProperty("version").map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased()).withHeader(false).withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = providers.gradleProperty("pluginUntilBuild")
        }
    }

    // Part 1 has no settings page, so there is nothing to index.
    buildSearchableOptions = false

    // release.yml runs publishPlugin with the Marketplace token in PUBLISH_TOKEN. The channel is the version's suffix
    // (2026.3.2-beta.1 -> beta), or `default` when there is none, as in GBrowser.
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        channels = providers.gradleProperty("version").map {
            listOf(it.substringAfter('-', "").substringBefore('.').ifEmpty { "default" })
        }
    }

    pluginVerification {
        // Explicit builds only: recommended() and select {} re-resolve on every run and can pick a build that is not published
        // to the IDE download repository (GBrowser's lesson).
        ides {
            // The build Monet compiles and is tested against: 2026.3 GA (263.7307.200), as in JirAI and AZD.
            create(IntelliJPlatformType.IntellijIdeaUltimate, providers.gradleProperty("platformVersion"))
            // 2026.3.1 RC: the next build users get. Explicit build number; it moves to "2026.3.1" once that is released.
            create(IntelliJPlatformType.IntellijIdeaUltimate, "263.8311.100")
            // RustRover 2026.3.1.1. Moves together with MonetStarterSupport.RUST_ROVER_BUILD (the uiTestRustRover build).
            create(IntelliJPlatformType.RustRover, "263.7307.349")
        }
        // Internal API usages are reported but are not a failure level: the gateway uses them on purpose (main spec §9).
        failureLevel = listOf(
            VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            VerifyPluginTask.FailureLevel.OVERRIDE_ONLY_API_USAGES,
        )
    }
}

changelog {
    groups.empty()
    repositoryUrl = providers.gradleProperty("pluginRepositoryUrl")
    headerParserRegex.set("""(\d+\.\d+\.\d+)""".toRegex())
}

// ---- Contract files for the root light tests ------------------------------------------------------------------------------
// ContractReplayTest (a root light test) reads connector/contract through the system property monet.contractDir, as the
// backend's SigningTest does; the provider declares the folder as an input.
abstract class MonetContractDirArgument : CommandLineArgumentProvider {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val dir: DirectoryProperty

    override fun asArguments(): Iterable<String> = listOf("-Dmonet.contractDir=${dir.get().asFile.absolutePath}")
}

tasks.test {
    jvmArgumentProviders += objects.newInstance<MonetContractDirArgument>().apply {
        dir.set(layout.projectDirectory.dir("connector/contract"))
    }
}

// ---- Tier b: the `uiTest` task ------------------------------------------------------------------------------------
// Hands the UI-test JVM its inputs as system properties. Typed providers keep everything lazy and configuration-cache safe:
// the zip is a real task input that infers the buildPlugin dependency (no dependsOn to drift, no glob that could pick a stale
// zip in build/distributions).
abstract class MonetUiTestJvmArguments : CommandLineArgumentProvider {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val archive: RegularFileProperty

    // gradle.properties `platformVersion`: the IDE the test launches must be the build the Starter/Driver jars on this
    // classpath were resolved for, so it is passed in rather than copied into the test.
    @get:Input
    abstract val platformVersion: Property<String>

    override fun asArguments(): Iterable<String> = listOf(
        "-Dpath.to.build.plugin=${archive.get().asFile.absolutePath}",
        "-Dmonet.uiTest.platformVersion=${platformVersion.get()}",
    )
}

// A plain Test task: IJPGP preconfigures only the task named `test`, so NOTHING is inherited here. The IDE runs in its own
// process; this JVM only drives it. Never part of `check`: nothing in `check` depends on it.
// The IDE flags `-Didea.is.internal=true -Dmonet.testBridge=true` are NOT set here: they belong to the IDE JVM, which
// MonetStarterSupport configures (Task 23).
// Never put the path component `ide-tests` on the command line of a `uiTest` run: Starter's KillOutdatedProcesses SIGTERMs every
// process that has it in its arguments, the invoking shell included.
// Both UI-test tasks share this configuration; they differ only in the product and in which classes they run.
fun Test.configureUiTest() {
    group = "verification"

    testClassesDirs = uiTestSourceSet.output.classesDirs
    classpath = uiTestSourceSet.runtimeClasspath

    // One IDE at a time.
    maxParallelForks = 1
    minHeapSize = "1g"
    maxHeapSize = "4g"

    // A UI result is a measurement of a live IDE: never up to date, never replayed from the build cache.
    outputs.upToDateWhen { false }
    outputs.cacheIf("a UI-test result is a live-IDE measurement and must never be replayed") { false }

    jvmArgumentProviders += objects.newInstance<MonetUiTestJvmArguments>().apply {
        archive.set(tasks.buildPlugin.flatMap { it.archiveFile })
        platformVersion.set(providers.gradleProperty("platformVersion"))
    }

    // A stub for PathManager in THIS JVM (Starter reads PathManager.getHomePath() lazily), not an IDE home.
    systemProperty("idea.home.path", layout.projectDirectory.asFile.absolutePath)
    systemProperty("idea.test.cyclic.buffer.size", "0")
    // Without this, Starter writes its Allure results to <working dir>/allure-results, an untracked folder at the repo root.
    systemProperty("allure.results.directory", layout.buildDirectory.dir("allure-results").get().asFile.absolutePath)
    // Lets ide-starter-junit5's ServiceLoader extensions run (CurrentTestMethodProvider, ShutdownListener, KillOutdatedProcesses).
    systemProperty("junit.jupiter.extensions.autodetection.enabled", "true")
    jvmArgs(
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.desktop/javax.swing=ALL-UNNAMED",
        // Starter unpacks a Linux .tar.gz IDE through the platform's multi-routing NIO file system, which needs this.
        "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
    )

    useJUnitPlatform { includeTags("ui") }

    testLogging {
        showStandardStreams = true
        exceptionFormat = TestExceptionFormat.FULL
    }
}

tasks.register<Test>("uiTest") {
    description = "Launches IntelliJ IDEA with the built Monet zip and drives it (IDE Starter). Never part of `check`."
    configureUiTest()
    // RustRover has its own task: a second product download, and a build of its own.
    filter { excludeTestsMatching("*RustRoverCompileTest*") }
}

// RustRover 2026.3.1.1 (263.7307.349), downloaded by Starter into its own folders (never the RustRover installed on this machine),
// driven by the Starter/Driver jars of this classpath (resolved for platformVersion).
tasks.register<Test>("uiTestRustRover") {
    description = "Launches RustRover with the built Monet zip and compiles and loads a Compose customization there (IDE Starter). Never part of `check`."
    configureUiTest()
    systemProperty("monet.uiTest.product", "RR")
    filter { includeTestsMatching("*RustRoverCompileTest*") }
    // One IDE at a time: with `org.gradle.parallel` both tasks in one invocation would launch their IDEs together, fight over the
    // JMX port and trip Starter's KillOutdatedProcesses on each other (exit 143 / port 10500 in use).
    mustRunAfter("uiTest")
}

// ---- Connector tooling (development only, never shipped) ---------------------------------------------------------------
// `connector/` holds the TypeScript type check and the `node --test` specs of `claude-plugin/hooks/lib`. Node comes from the
// PATH (CI: actions/setup-node, Node 24).
val connectorDir = layout.projectDirectory.dir("connector")

// `npm`, `npx` and `node` are looked up on the PATH of the build's own environment. Going through `env` (or `cmd /c` on Windows)
// makes the lookup happen in the child process, which carries the caller's PATH, instead of in a long-lived Gradle daemon
// whose own PATH may be older.
val onWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
fun nodeCommand(vararg args: String): List<String> = (if (onWindows) listOf("cmd", "/c") else listOf("/usr/bin/env")) + args

val connectorNpmCi = tasks.register<Exec>("connectorNpmCi") {
    description = "Installs the connector's pinned dev tooling (npm ci)."
    group = "verification"
    workingDir = connectorDir.asFile
    commandLine(nodeCommand("npm", "ci"))
    inputs.files(connectorDir.file("package.json"), connectorDir.file("package-lock.json"))
    outputs.dir(connectorDir.dir("node_modules"))
    outputs.cacheIf("an installed node_modules folder is not worth caching") { false }
}

val connectorTest = tasks.register<Exec>("connectorTest") {
    description = "Runs the connector specs with node --test, JUnit XML into build/test-results/connector."
    group = "verification"
    dependsOn(connectorNpmCi)
    workingDir = connectorDir.asFile
    inputs.dir(connectorDir.dir("tests"))
    inputs.dir(layout.projectDirectory.dir("claude-plugin/hooks"))
    inputs.dir(layout.projectDirectory.dir(".github/scripts/dorka-pr"))
    inputs.file(connectorDir.file("tsconfig.json"))
    // The specs replay the contract files and check them against tools.json (Task 20).
    inputs.dir(connectorDir.dir("contract"))
    inputs.file(layout.projectDirectory.file("claude-plugin/tools.json"))
    // readme.spec.ts compares the README's call and host lists with the checked-in validate output (Task 21).
    inputs.file(connectorDir.file("validate-snapshot.txt"))
    inputs.file(layout.projectDirectory.file("claude-plugin/README.md"))
    outputs.dir(layout.buildDirectory.dir("test-results/connector"))
    // Locals, not the script-level vals: a doFirst that reaches for a script property cannot be stored by the configuration cache.
    val resultsDir = layout.buildDirectory.dir("test-results/connector")
    val junitXml = resultsDir.map { it.file("junit.xml").asFile.absolutePath }
    doFirst { resultsDir.get().asFile.mkdirs() }
    // The glob is passed through unexpanded, so node expands it the same way on every platform.
    commandLine(
        nodeCommand(
            "node", "--test", "--test-reporter=spec", "--test-reporter=junit",
            "--test-reporter-destination=stdout", "--test-reporter-destination=${junitXml.get()}",
            "tests/*.spec.ts",
        )
    )
}

val connectorTypecheck = tasks.register<Exec>("connectorTypecheck") {
    description = "Type-checks claude-plugin/hooks (the mod and its lib) and the connector specs (tsc, no emit)."
    group = "verification"
    dependsOn(connectorNpmCi)
    workingDir = connectorDir.asFile
    inputs.dir(connectorDir.dir("tests"))
    inputs.dir(layout.projectDirectory.dir("claude-plugin/hooks"))
    inputs.dir(layout.projectDirectory.dir(".github/scripts/dorka-pr"))
    inputs.file(connectorDir.file("tsconfig.json"))
    // The mod (register.tsx and its test) is checked against the committed mods API types.
    inputs.dir(layout.projectDirectory.dir("claude-plugin/.claude-plugin/types"))
    commandLine(nodeCommand("npx", "tsc", "-p", "."))
    // Nothing is emitted: a marker output lets Gradle skip the task when its inputs have not changed.
    val marker = layout.buildDirectory.file("tmp/connectorTypecheck.ok")
    outputs.file(marker)
    doLast { marker.get().asFile.apply { parentFile.mkdirs(); writeText("ok\n") } }
}

// Both halves carry one version number: the `version` in gradle.properties. The Claude plugin's manifest repeats it, and the
// build fails when they differ.
val checkClaudePluginVersion = tasks.register("checkClaudePluginVersion") {
    description = "Fails when claude-plugin's plugin.json version differs from the gradle.properties version."
    group = "verification"
    val pluginJson = layout.projectDirectory.file("claude-plugin/.claude-plugin/plugin.json")
    val expected = providers.gradleProperty("version")
    inputs.file(pluginJson)
    inputs.property("version", expected)
    doLast {
        @Suppress("UNCHECKED_CAST")
        val manifest = groovy.json.JsonSlurper().parse(pluginJson.asFile) as Map<String, Any?>
        val actual = manifest["version"]
        check(actual == expected.get()) {
            "claude-plugin/.claude-plugin/plugin.json has version '$actual' but gradle.properties has '${expected.get()}'. They must be equal."
        }
    }
}

tasks.named("check") {
    dependsOn(connectorTest, connectorTypecheck, checkClaudePluginVersion)
}

// ---- Test-count gate ------------------------------------------------------------------------------------------------------
// `-Ptier=a` (check: backend, root light tests, connector) or `-Ptier=b` (uiTest, uiTestRustRover); the task depends on that
// tier's test tasks, so the XML it reads is always the one just written. Reads ONLY the result folders
// that docs/testing/test-counts.properties lists for that tier, so a stale uiTest XML left from an earlier tier-b run is never
// counted in tier a. Fails when a listed folder is missing or empty, when any test errored, failed or was skipped (except the
// skips named `allowedSkip.<class>.<method>` in the properties file, each with its reason), and when the number of tests in a
// folder is below its minimum. Counting <testcase> elements is the same for JUnit's and node's JUnit reporters (node nests suites).
val verifyTestCounts = tasks.register("verifyTestCounts") {
    description = "Fails when a tier's test results are missing, skipped, failing, or fewer than docs/testing/test-counts.properties demands."
    group = "verification"
    val tier = providers.gradleProperty("tier")
    val countsFile = layout.projectDirectory.file("docs/testing/test-counts.properties")
    val rootDirectory = layout.projectDirectory
    inputs.file(countsFile)
    inputs.property("tier", tier.orElse("none"))
    // A result is a measurement of the run just made: never up to date.
    outputs.upToDateWhen { false }
    doLast {
        val tierName = tier.orNull
        check(tierName == "a" || tierName == "b") { "verifyTestCounts needs -Ptier=a or -Ptier=b" }
        val props = Properties().also { p -> countsFile.asFile.reader(Charsets.UTF_8).use { p.load(it) } }
        val minimums = props.stringPropertyNames().filter { it.startsWith("$tierName.") }.associate { it.removePrefix("$tierName.") to it }
        check(minimums.isNotEmpty()) { "docs/testing/test-counts.properties lists no result folder for tier $tierName" }
        val allowedSkips = props.stringPropertyNames().filter { it.startsWith("allowedSkip.") }
            .associate { it.removePrefix("allowedSkip.") to props.getProperty(it) }
        val problems = mutableListOf<String>()
        val summary = mutableListOf<String>()
        for ((folder, key) in minimums) {
            val minimum = props.getProperty(key).trim().toInt()
            val dir = rootDirectory.dir(folder).asFile
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".xml") }?.sortedBy { it.name }.orEmpty()
            if (files.isEmpty()) { problems += "$folder: no result XML (missing folder or the task did not run)"; continue }
            var tests = 0; var errors = 0; var failures = 0
            val skippedUnexpected = mutableListOf<String>(); val skippedAllowed = mutableListOf<String>()
            val factory = DocumentBuilderFactory.newInstance()
            for (file in files) {
                val doc = factory.newDocumentBuilder().parse(file)
                val cases = doc.getElementsByTagName("testcase")
                for (i in 0 until cases.length) {
                    val case = cases.item(i) as Element
                    tests++
                    fun has(tag: String) = case.getElementsByTagName(tag).length > 0
                    if (has("error")) errors++
                    if (has("failure")) failures++
                    if (has("skipped")) {
                        val name = case.getAttribute("classname") + "." + case.getAttribute("name").removeSuffix("()")
                        (if (name in allowedSkips) skippedAllowed else skippedUnexpected) += name
                    }
                }
            }
            summary += "$folder: $tests tests (minimum $minimum), ${skippedAllowed.size} allowed skip(s), ${skippedUnexpected.size} unexpected skip(s), $errors errors, $failures failures"
            if (tests < minimum) problems += "$folder: $tests tests, below the minimum $minimum"
            if (errors > 0) problems += "$folder: $errors errors"
            if (failures > 0) problems += "$folder: $failures failures"
            if (skippedUnexpected.isNotEmpty()) problems += "$folder: skipped tests not on the allow-list: $skippedUnexpected"
            for (name in skippedAllowed) println("verifyTestCounts: allowed skip $name: ${allowedSkips.getValue(name)}")
        }
        summary.forEach { println("verifyTestCounts[$tierName] $it") }
        check(problems.isEmpty()) { "verifyTestCounts[$tierName] failed:\n  " + problems.joinToString("\n  ") }
    }
    // It runs its own tier's tests (a lone `verifyTestCounts -Ptier=a` must never pass on the XML of an earlier run): tier a is
    // `:check` and `:backend:check` (backend and root tests, connector tests, typecheck, version and zip checks), tier b the two UI tasks. The task names
    // come from the property lazily, so this is configuration-cache safe. Without -Ptier nothing is added and the task fails.
    // `orElse("none")`: without -Ptier the provider still has a value, so configuration succeeds and doLast says what is missing.
    // Tier a names the backend's check too: a task's dependency "check" is this project's alone (only the command line runs
    // every project's), and backend/build/test-results/test is one of tier a's folders.
    dependsOn(tier.orElse("none").map { if (it == "a") listOf(":check", ":backend:check") else if (it == "b") listOf(":uiTest", ":uiTestRustRover") else emptyList() })
    // After every test task, in case another tier's task is also requested.
    mustRunAfter(":test", ":backend:test", ":uiTest", ":uiTestRustRover", connectorTest)
}

// ---- Internal API baseline ------------------------------------------------------------------------------------------------
// Runs the Plugin Verifier, then counts the lines of every IDE's internal-api-usages.txt and fails when any IDE reports more
// than `internalApiBaseline` (gradle.properties). The number only goes down: lower it in the commit that removes usages.
val checkInternalApiBaseline = tasks.register("checkInternalApiBaseline") {
    description = "Fails when the Plugin Verifier reports more internal API usages than internalApiBaseline allows."
    group = "verification"
    val baseline = providers.gradleProperty("internalApiBaseline")
    val pluginVersion = providers.gradleProperty("version")
    val reportsDir = layout.buildDirectory.dir("reports/pluginVerifier")
    inputs.property("internalApiBaseline", baseline)
    inputs.property("pluginVersion", pluginVersion)
    // A result is a measurement of the run just made: never up to date.
    outputs.upToDateWhen { false }
    doLast {
        val limit = baseline.get().trim().toInt()
        val version = pluginVersion.get()
        val counts = reportsDir.get().asFile.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }
            .map { it to it.resolve("plugins/com.gafner.monet/$version/internal-api-usages.txt") }
            .filter { (_, report) -> report.isFile }
            .associate { (ide, report) -> ide.name to report.readLines().count { it.isNotBlank() } }
        check(counts.isNotEmpty()) { "checkInternalApiBaseline: no internal-api-usages.txt found under build/reports/pluginVerifier; run verifyPlugin first" }
        counts.forEach { (ide, count) -> println("checkInternalApiBaseline $ide: $count") }
        val over = counts.filterValues { it > limit }
        check(over.isEmpty()) {
            "checkInternalApiBaseline failed: more internal API usages than the baseline $limit (gradle.properties):\n  " +
                over.entries.joinToString("\n  ") { "${it.key}: ${it.value}" }
        }
    }
    dependsOn("verifyPlugin")
}

// ---- Zip layout check ----------------------------------------------------------------------------------------------------
// The built zip must carry the compiler and the Claude plugin OUTSIDE lib/ (lib/ is on the plugin's classpath and would put a
// second Kotlin compiler into the IDE), and none of the connector's development files.
val checkZipLayout = tasks.register("checkZipLayout") {
    description = "Fails when the built plugin zip does not have the expected layout (compiler/ and claude-plugin/ outside lib/)."
    group = "verification"
    val zip = tasks.buildPlugin.flatMap { it.archiveFile }
    inputs.file(zip)
    val expected = providers.gradleProperty("version")
    inputs.property("v", expected)
    doLast {
        val problems = mutableListOf<String>()
        val manifestText: String?
        val names: List<String>
        ZipFile(zip.get().asFile).use { z ->
            names = z.entries().asSequence().map { it.name }.toList()
            val manifestEntry = z.getEntry("Monet/claude-plugin/.claude-plugin/plugin.json")
            manifestText = manifestEntry?.let { z.getInputStream(it).use { s -> s.readBytes().toString(Charsets.UTF_8) } }
        }
        for (required in listOf(
            "Monet/compiler/kotlin-compiler-embeddable-2.4.21.jar",
            "Monet/compiler/kotlin-compose-compiler-plugin-embeddable-2.4.21.jar",
        )) {
            if (required !in names) problems += "missing entry $required"
        }
        val forbiddenInLib = listOf(
            "kotlin-compiler", "kotlin-compose-compiler", "kotlin-daemon", "trove4j", "kotlin-stdlib", "kotlin-reflect",
            "kotlin-script-runtime", "kotlinx-coroutines", "annotations",
        )
        for (name in names) {
            if (name.startsWith("Monet/lib/") && forbiddenInLib.any { name.removePrefix("Monet/lib/").startsWith(it) }) {
                problems += "compiler dependency under lib/: $name"
            }
            if (listOf("node_modules", ".test.", ".spec.", "/types/", "connector/").any { it in name }) {
                problems += "development file in the zip: $name"
            }
        }
        if (manifestText == null) {
            problems += "missing entry Monet/claude-plugin/.claude-plugin/plugin.json"
        } else {
            @Suppress("UNCHECKED_CAST")
            val version = (groovy.json.JsonSlurper().parseText(manifestText) as Map<String, Any?>)["version"]
            if (version != expected.get()) problems += "claude-plugin plugin.json version '$version' differs from '${expected.get()}'"
        }
        check(problems.isEmpty()) { "Plugin zip layout is wrong:\n" + problems.joinToString("\n") { "  - $it" } }
    }
}

tasks.named("check") {
    dependsOn(checkZipLayout)
}

// ---- Marketplace descriptor check ----------------------------------------------------------------------------------------
// Reads the plugin.xml that patchPluginXml wrote into the built zip and fails when the listing would be wrong: identity,
// version, the Dorkag vendor block, the description from the README, change notes, the build range and both icons.
val checkPluginDescriptor = tasks.register("checkPluginDescriptor") {
    description = "Fails when the built zip's plugin.xml is not ready for the JetBrains Marketplace listing."
    group = "verification"
    val zip = tasks.buildPlugin.flatMap { it.archiveFile }
    inputs.file(zip)
    val expected = providers.gradleProperty("version")
    inputs.property("v", expected)
    doLast {
        val problems = mutableListOf<String>()
        ZipFile(zip.get().asFile).use { z ->
            val jars = z.entries().asSequence().filter { it.name.startsWith("Monet/lib/") && it.name.endsWith(".jar") }.toList()
            // A jar inside the zip is read through a temporary copy: java.util.zip cannot open a nested jar in place.
            val withDescriptor = jars.mapNotNull { entry ->
                val tmp = File.createTempFile("monet-descriptor", ".jar")
                try {
                    z.getInputStream(entry).use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    ZipFile(tmp).use { jar ->
                        jar.getEntry("META-INF/plugin.xml")?.let { xml ->
                            fun text(name: String) = jar.getEntry(name)?.let { e -> jar.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) } }
                            Triple(entry.name, jar.getInputStream(xml).use { it.readBytes() }, listOf("META-INF/pluginIcon.svg", "META-INF/pluginIcon_dark.svg").associateWith { text(it) })
                        }
                    }
                } finally {
                    tmp.delete()
                }
            }
            if (withDescriptor.size != 1) {
                problems += "expected exactly one Monet/lib/*.jar with META-INF/plugin.xml, found ${withDescriptor.map { it.first }}"
                return@use
            }
            val (_, xmlBytes, icons) = withDescriptor.single()
            val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlBytes.inputStream()).documentElement
            fun child(tag: String): Element? = root.getElementsByTagName(tag).let { if (it.length > 0) it.item(0) as Element else null }
            fun childText(tag: String): String = child(tag)?.textContent?.trim().orEmpty()

            if (childText("id") != "com.gafner.monet") problems += "<id> is '${childText("id")}', expected 'com.gafner.monet'"
            if (childText("name") != "Monet") problems += "<name> is '${childText("name")}', expected 'Monet'"
            if (childText("version") != expected.get()) problems += "<version> is '${childText("version")}', expected '${expected.get()}'"
            val vendor = child("vendor")
            if (vendor == null) {
                problems += "<vendor> is missing"
            } else {
                if (vendor.textContent.trim() != "Dorkag") problems += "<vendor> is '${vendor.textContent.trim()}', expected 'Dorkag'"
                if (vendor.getAttribute("email").isBlank()) problems += "<vendor> has no email"
                if (vendor.getAttribute("url") != "https://dorkag.com") problems += "<vendor> url is '${vendor.getAttribute("url")}', expected 'https://dorkag.com'"
            }
            val descriptionText = childText("description")
            if (descriptionText.isEmpty()) problems += "<description> is empty"
            if ("Claude Code" !in descriptionText) problems += "<description> does not mention 'Claude Code'"
            if ("<!--" in descriptionText) problems += "<description> still contains an HTML comment (a README marker leaked)"
            // The listing's install step must be the slash-command form Claude Code accepts in a session (`--marketplace` exists only
            // on the shell command `claude plugin install`).
            for (step in listOf("/plugin marketplace add edgafner/Monet", "/plugin install monet@monet")) {
                if (step !in descriptionText) problems += "<description> does not give the install step '$step'"
            }
            if (childText("change-notes").isEmpty()) problems += "<change-notes> is empty"
            val ideaVersion = child("idea-version")
            if (ideaVersion?.getAttribute("since-build") != "263" || ideaVersion.getAttribute("until-build") != "263.*") {
                problems += "<idea-version> is since '${ideaVersion?.getAttribute("since-build")}' until '${ideaVersion?.getAttribute("until-build")}', expected 263 and 263.*"
            }
            for ((name, svg) in icons) {
                if (svg == null) problems += "missing $name in the descriptor jar"
                else if ("viewBox=\"0 0 40 40\"" !in svg) problems += "$name has no viewBox=\"0 0 40 40\""
            }
        }
        check(problems.isEmpty()) { "Plugin descriptor is not ready for Marketplace:\n" + problems.joinToString("\n") { "  - $it" } }
    }
}

tasks.named("check") {
    dependsOn(checkPluginDescriptor)
}
