package com.gafner.monet.ui

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.client.utility
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ActionCenter
import com.intellij.driver.sdk.PluginDescriptor
import com.intellij.driver.sdk.getInstalledPlugins
import com.intellij.driver.sdk.getPlugin
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.waitForProjectOpen
import com.intellij.ide.starter.driver.engine.BackgroundRun
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.ide.IDETestContext
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.models.TestCase
import com.intellij.ide.starter.plugins.PluginConfigurator
import com.intellij.ide.starter.project.LocalProjectInfo
import com.intellij.ide.starter.runner.Starter
import com.intellij.tools.ide.starter.product.idea.ultimate.IdeaUltimate
import com.intellij.tools.ide.starter.product.rustrover.RustRover
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The inside of the launched IDE that the tests reach: Monet's test bridge (`backend/.../testbridge/MonetTestBridge.kt`). Every
 * method takes and returns only String, Long, Int and Boolean. The class is in Monet's content module `Monet.backend`.
 */
@Remote("com.gafner.monet.testbridge.MonetTestBridge", plugin = "com.gafner.monet/Monet.backend")
interface MonetTestBridge {
  fun applyAndWait(id: String, maxMs: Long): String
  fun createFromFixture(id: String, fixtureDir: String): String
  fun disable(id: String): String
  fun remove(id: String): String
  fun noteOf(id: String): String
  fun rowInfo(id: String): String
  fun pluginIdOf(id: String): String
  fun callStatic(id: String, className: String, method: String): String
  fun linkPort(): Int
  fun runFilePath(): String
  fun processId(): Long
  fun logPath(): String
  fun setSkipHideBeforeUnload(skip: Boolean)
  fun showToolWindow(toolWindowId: String): Boolean
  fun toolWindowVisible(toolWindowId: String): Boolean
  fun openSettingsLater(configurableId: String)
  fun modalDialogTitles(): String
  fun dialogTitles(): String
  fun pluginsPageShowing(): Boolean
  fun holdSwaps()
  fun releaseSwaps()
  fun closeModalDialogs(): Int
}

/** The platform's on-disk enabled state (what the Plugins page writes), without loading or unloading anything. */
@Remote("com.intellij.ide.plugins.DisabledPluginsState")
interface DisabledPluginsStateRef {
  fun enable(descriptors: List<PluginDescriptor>): Boolean
  fun disable(descriptors: List<PluginDescriptor>): Boolean
}

/** The platform's live unload, as the Plugins page does it. */
@Remote("com.intellij.ide.plugins.DynamicPlugins")
interface DynamicPluginsRef {
  fun unloadPlugin(descriptor: PluginDescriptor): Boolean
}

/** The startup check of the missing-update-source notice (the IDE runs it as a project activity at each project open). */
@Remote("com.intellij.openapi.updateSettings.impl.PluginsMissingUpdateSourceNotifier")
interface MissingUpdateSourceNotifierRef {
  fun notify(project: com.intellij.driver.sdk.Project?)
}

/** One IDE as a test sees it: its Starter context (kept across restarts), its project and its temporary `user.home`. */
class MonetIde(val context: IDETestContext, val projectDir: Path, val home: Path) {
  private var runs = 0

  /** Whether the last apply, disable or remove of the test may have unloaded something, and when. */
  private var lastUnload: TimeSource.Monotonic.ValueTimeMark? = null

  /** The fixture folder `src/uiTest/resources/customizations/<name>` on disk. */
  fun fixture(name: String): Path = MonetStarterSupport.fixture(name)

  /** The source folder of [id] in this IDE's temporary home. */
  fun sourceDir(id: String): Path = home.resolve(".monet/customizations").resolve(id)

  /**
   * Starts the IDE (again: the same config, system and plugins folders, so a second run is a restart), waits for its project and
   * for Monet's test bridge, runs [block], and closes the IDE.
   */
  fun run(block: Driver.() -> Unit) {
    runs++
    context.runIdeWithDriver(runTimeout = 20.minutes, launchName = "run$runs").useDriverAndCloseIde(closeIdeTimeout = 2.minutes) {
      waitForProjectOpen(3.minutes)
      waitUntil("Monet's test bridge answers", 2.minutes) { runCatching { bridge().processId() > 0 }.getOrDefault(false) }
      block()
    }
  }

  /** Deletes the test's project folder and its temporary `user.home` (with its `~/.monet` and private folder). */
  fun cleanUp() {
    projectDir.toFile().deleteRecursively()
    home.toFile().deleteRecursively()
  }

  /** Marks now as the moment of the last unload (an apply that replaced a build, a disable or a remove). */
  fun unloaded() {
    lastUnload = TimeSource.Monotonic.markNow()
  }

  /**
   * Waits until both "is the old version freed" checks have had their say after the last unload: the IDE's own (3 s, then up to
   * 15 s of GC attempts, `AwaitClassloaderUnloadAsyncPostReconfiguration`) and Monet's (20 s, `ApplyPipeline.watchFreed`), plus
   * 5 s for the log to reach the file.
   */
  fun waitForUnloadChecks() {
    val since = lastUnload ?: error("nothing was unloaded yet")
    val left = UNLOAD_CHECKS - since.elapsedNow()
    if (left.isPositive()) Thread.sleep(left.inWholeMilliseconds)
  }

  companion object {
    val UNLOAD_CHECKS: Duration = 25.seconds
  }
}

object MonetStarterSupport {
  /** `IU` (IntelliJ IDEA, the default) or `RR` (RustRover, only the `uiTestRustRover` task). */
  val product: String = System.getProperty("monet.uiTest.product", "IU")

  /** The RustRover build the RustRover test launches: 2026.3.1.1, the release this machine's RustRover is. */
  private const val RUST_ROVER_BUILD = "263.7307.349"

  const val LEAK_LINE = "Plugins that were expected to unload but are still referenced"
  const val RESTART_ADVISED = "Restart advised"

  /** "JetBrains OS Integration", which starts the jetbrainsd helper. */
  const val OS_INTEGRATION_PLUGIN = "com.intellij.platform.daemon"

  /**
   * A fresh IDE for [testName]: the built zip installed, `-Didea.is.internal=true -Dmonet.testBridge=true`, and a temporary
   * `user.home` (so `~/.monet` and the private folder are the test's own, never the user's). [systemProperties] are added to the
   * IDE's JVM. "JetBrains OS Integration" is disabled, so the IDE never unpacks and launches its jetbrainsd helper (on macOS that
   * showed a "jetbrainsd.app is damaged" dialog during the runs), and quarantine is stripped from Starter's own build folder
   * (findings §18.23).
   */
  fun newIde(testName: String, systemProperties: Map<String, String> = emptyMap()): MonetIde {
    val pluginZip = Paths.get(System.getProperty("path.to.build.plugin") ?: error("path.to.build.plugin is not set: run through `./gradlew uiTest`"))
    check(Files.isRegularFile(pluginZip)) { "path.to.build.plugin points at $pluginZip, which is not a file" }
    val platformVersion = System.getProperty("monet.uiTest.platformVersion") ?: error("monet.uiTest.platformVersion is not set: run through `./gradlew uiTest`")

    // Outside the repo and outside Starter's folders: the IDE never sees this checkout's .git, and no path names Starter's folder.
    val projectDir = Files.createTempDirectory("monet-uitest-project-")
    Files.createDirectories(projectDir.resolve(".idea"))
    val home = Files.createTempDirectory("monet-uitest-home-").toRealPath()

    val testCase = when (product) {
      // The 2026.3.1 release candidate is only in the `rc` feed; the build on its IdeInfo pins it (StarterSmokeTest).
      "IU" -> TestCase(IdeInfo.IdeaUltimate, LocalProjectInfo(projectDir)).useRC().let { it.copy(ideInfo = it.ideInfo.copy(buildNumber = platformVersion)) }
      // Starter downloads its own RustRover into its own folders; the user's installed RustRover is never touched.
      "RR" -> TestCase(IdeInfo.RustRover, LocalProjectInfo(projectDir)).useRelease().let { it.copy(ideInfo = it.ideInfo.copy(buildNumber = RUST_ROVER_BUILD)) }
      else -> error("monet.uiTest.product must be IU or RR, not $product")
    }
    val context = Starter.newContext(testName = testName, testCase = testCase).disableAutoSetupJavaProject()
    PluginConfigurator(context).installPluginFromPath(pluginZip)
    // "JetBrains OS Integration" unpacks its helper jetbrainsd.app into user.home and launches it at every start; on macOS that
    // brought up a "jetbrainsd.app is damaged and can't be opened" dialog during the runs (findings §18.23). Nothing here needs it.
    PluginConfigurator(context).disablePlugins(OS_INTEGRATION_PLUGIN)
    stripQuarantine(context.ide.installationPath)
    context.applyVMOptionsPatch {
      addSystemProperty("idea.is.internal", true)
      addSystemProperty("monet.testBridge", true)
      addSystemProperty("user.home", home.toString())
      addSystemProperty("ide.show.tips.on.startup.default.value", false)
      addSystemProperty("ide.mac.message.dialogs.as.sheets", false)
      addSystemProperty("ide.open.project.view.on.startup", false)
      addSystemProperty("idea.trust.all.projects", true)
      addSystemProperty("jb.consents.confirmation.enabled", false)
      addSystemProperty("jb.privacy.policy.text", "<!--999.999-->")
      for ((k, v) in systemProperties) addSystemProperty(k, v)
    }
    println("Monet UI test $testName: product=$product, home=$home, project=$projectDir, config=${context.paths.configDir}")
    return MonetIde(context, projectDir, home)
  }

  /**
   * macOS only: removes the `com.apple.quarantine` attribute from the IDE that Starter downloaded, so Gatekeeper does not judge the
   * helpers it starts. Only inside Starter's own folder for downloaded builds (`…/cache/builds/<product>-<build>`), never anything
   * else; a failure is only printed.
   */
  private fun stripQuarantine(installation: Path) {
    if (!System.getProperty("os.name").startsWith("Mac")) return
    val path = installation.toAbsolutePath().normalize()
    // The build folder itself (`cache/builds/IU-263.8311.100`): the installation path is somewhere inside it (`…/IntelliJ IDEA.app/Contents`).
    val dir = generateSequence(path) { it.parent }.firstOrNull {
      it.parent?.fileName?.toString() == "builds" && it.parent?.parent?.fileName?.toString() == "cache"
    }
    if (dir == null) {
      println("Monet UI test: not stripping quarantine from $path (not in Starter's cache/builds folder)")
      return
    }
    try {
      val process = ProcessBuilder("xattr", "-dr", "com.apple.quarantine", dir.toString()).redirectErrorStream(true).start()
      val output = process.inputStream.bufferedReader().readText()
      if (!process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
      if (output.isNotBlank()) println("Monet UI test: xattr on $dir: ${output.trim()}")
    }
    catch (e: java.io.IOException) {
      println("Monet UI test: cannot strip quarantine from $dir: ${e.message}")
    }
  }

  fun fixture(name: String): Path {
    val url = MonetStarterSupport::class.java.getResource("/customizations/$name/plugin.xml") ?: error("no fixture $name in the uiTest resources")
    return Paths.get(url.toURI()).parent
  }

  /** `com.gafner.monet.c.` + the first 12 hex characters of SHA-256([id]). */
  fun pluginIdOf(id: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
    return "com.gafner.monet.c." + digest.joinToString("") { "%02x".format(it) }.take(12)
  }
}

// ---- Driver helpers ----

fun Driver.bridge(): MonetTestBridge = service(MonetTestBridge::class)

/** The IDE's `idea.log` as it is now. */
fun readIdeaLog(logPath: String): String = Files.readString(Path.of(logPath))

/** Each "expected to unload but are still referenced" warning of [log], with the plugin lines that follow it. */
fun leakReports(log: String): List<String> {
  val lines = log.lines()
  val out = ArrayList<String>()
  var i = 0
  while (i < lines.size) {
    if (MonetStarterSupport.LEAK_LINE in lines[i]) {
      val block = StringBuilder(lines[i])
      var j = i + 1
      // The plugin lines carry no log timestamp; the next record does.
      while (j < lines.size && !LOG_RECORD.containsMatchIn(lines[j])) block.append('\n').append(lines[j++])
      out += block.toString()
      i = j
    }
    else {
      i++
    }
  }
  return out
}

private val LOG_RECORD = Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2},\d{3} """)

/** Titles and contents of the IDE's notifications (the project's and the application's). */
fun Driver.notificationTexts(): List<String> = withContext(OnDispatcher.EDT) {
  val center = utility<ActionCenter>()
  val project = runCatching { singleProject() }.getOrNull()
  (center.getNotifications(project) + center.getNotifications(null)).map { "${it.getTitle()} | ${it.getContent()} | ${it.getGroupId()}" }.distinct()
}

fun Driver.expireAllNotifications() {
  withContext(OnDispatcher.EDT) {
    val center = utility<ActionCenter>()
    runCatching { center.expireNotifications(singleProject()) }
    runCatching { center.expireNotifications(null) }
  }
}

/** The descriptor of [pluginId] as the IDE's plugin set has it, or null. */
fun Driver.pluginDescriptor(pluginId: String): PluginDescriptor? = getPlugin(pluginId)

/** How many descriptors with [pluginId] the IDE's plugin set lists. */
fun Driver.descriptorCount(pluginId: String): Int =
  getInstalledPlugins().count { it.getPluginId().getIdString() == pluginId }

// ---- report JSON (the engine's `Report`) and row lines ----

fun outcomeOf(reportJson: String): String = Regex(""""outcome":"([A-Z_]+)"""").find(reportJson)?.groupValues?.get(1) ?: "?"

fun messageOf(reportJson: String): String =
  Regex(""""message":"((?:[^"\\]|\\.)*)"""").find(reportJson)?.groupValues?.get(1)?.replace("\\\"", "\"") ?: ""

/** [MonetTestBridge.rowInfo] as a map. */
fun Driver.row(id: String): Map<String, String> =
  bridge().rowInfo(id).lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=').replace("\\n", "\n") }

// ---- waiting ----

fun waitUntil(what: String, timeout: Duration, poll: Duration = 250.milliseconds, condition: () -> Boolean) {
  val deadline = TimeSource.Monotonic.markNow() + timeout
  while (!condition()) {
    check(!deadline.hasPassedNow()) { "timed out after $timeout waiting until $what" }
    Thread.sleep(poll.inWholeMilliseconds)
  }
}

/** Waits until this session's startup check has a result for [id] (its row's report). */
fun Driver.waitForStartupCheck(id: String) {
  waitUntil("the startup check has checked $id", 3.minutes) { row(id)["reportOutcome"].orEmpty().isNotEmpty() }
}
