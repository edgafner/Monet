package com.gafner.monet.testing

import com.intellij.ide.plugins.InstalledPluginsState
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginMainDescriptor
import com.intellij.ide.plugins.PluginEnabler
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.gafner.monet.engine.CustomizationEngine
import com.gafner.monet.gateway.OwnPlugin
import com.gafner.monet.gateway.Platform263Gateway
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.MonetPathsService
import com.intellij.ide.startup.StartupActionScriptManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.PluginId
import com.intellij.testFramework.common.timeoutRunBlocking
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Base of every platform light test that needs our plugin. Tier a, run with `./gradlew :test`.
 *
 * Rules every subclass follows:
 * - Test methods have block bodies that return `Unit`: `fun testX() { run { ... } }`, never `fun testX() = run { ... }`. JUnit 3
 *   silently skips a test method that does not return `void`.
 * - Paths are rooted in [tmpHome], never in the real `~/.monet` or the real private folder.
 * - Every plugin id a test installs goes into [testPluginIds], so [tearDown] can unload it.
 *
 * Later tasks extend it.
 */
@OptIn(ExperimentalPathApi::class)
abstract class MonetLightTestCase : BasePlatformTestCase() {
  /** A fresh temporary folder per test, deleted in [tearDown]. */
  protected lateinit var tmpHome: Path

  /** Ids of the customization plugins this test installed; [tearDown] uninstalls those that are still loaded. */
  protected val testPluginIds: MutableSet<String> = linkedSetOf()

  /** A fresh gateway per test, so its in-memory staged list dies with the test. */
  protected val gw: Platform263Gateway = Platform263Gateway()

  // The body runs in `timeoutRunBlocking`, which must not be called on the EDT: a light test blocks its own thread while
  // the coroutines it starts need the EDT (that is a deadlock).
  override fun runInDispatchThread(): Boolean = false

  override fun setUp() {
    super.setUp()
    // A real precondition: every test may install into the plugins folder, and tearDown deletes `monet-*.jar` from it, so it
    // must be the test sandbox's, never the user's.
    assertPluginsDirIsTheTestSandbox()
    // Light tests do not load Monet in a plugin class loader, so the gateway's own-plugin lookup needs the descriptor from the plugin set.
    OwnPlugin.setForTests(PluginManagerCore.getPlugin(OUR_PLUGIN_ID))
    tmpHome = Files.createTempDirectory("monet-light-")
    // Every path the services use is under the temp folder, never the real ~/.monet or the real private folder.
    service<MonetPathsService>().useForTests(MonetPaths(tmpHome, tmpHome.resolve("private"), tmpHome.resolve("config")), testRootDisposable)
  }

  override fun tearDown() {
    // Platform calls only, and always: a failing test must not leave a loaded plugin, a jar, a startup script or a restart flag
    // for the next test. Every step runs even when an earlier one failed; the first failure is rethrown at the end with the later
    // ones attached as suppressed, so none of them hides another. ProcessCanceledException and CancellationException are rethrown
    // like any other failure, never swallowed.
    val failures = Failures()
    // Re-enable first: 263 unloads a loaded plugin that is disabled on disk but keeps its descriptor in the plugin set, and that
    // stale descriptor breaks the next test that installs the same id.
    failures.step { PluginEnabler.HEADLESS.enableById(testPluginIds.map { PluginId.getId(it) }.toSet()) }
    for (id in testPluginIds) failures.step { uninstallIfLoaded(id) }
    failures.step { deleteTestJarsFromPluginsDir() }
    failures.step { Files.deleteIfExists(PathManager.getStartupScriptDir().resolve(StartupActionScriptManager.ACTION_SCRIPT_FILE)) }
    failures.step { InstalledPluginsState.getInstance().isRestartRequired = false }
    // The engine service outlives the test: its gateway's in-memory staged list must not reach the next test's pre-flight.
    failures.step { ApplicationManager.getApplication().getServiceIfCreated(CustomizationEngine::class.java)?.forgetStagedForTests() }
    failures.step { OwnPlugin.setForTests(null) }
    failures.step { if (this::tmpHome.isInitialized) tmpHome.deleteRecursively() }
    failures.step { super.tearDown() }
    failures.rethrow()
  }

  /** Runs [body] with a 60 s limit. Unit only: a test method must not return a value (see the class comment). */
  protected fun run(body: suspend CoroutineScope.() -> Unit) {
    timeoutRunBlocking(60.seconds) { body() }
  }

  /** Like [run], with the limit [limit]: for tests whose waits are bounded by longer budgets (a busy CI runner). Unit only. */
  protected fun runWithin(limit: Duration, body: suspend CoroutineScope.() -> Unit) {
    timeoutRunBlocking(limit) { body() }
  }

  /** Polls [cond] every 50 ms; fails the test when it is still false after [max]. */
  protected suspend fun waitUntil(max: Duration, cond: () -> Boolean) {
    val deadline = TimeSource.Monotonic.markNow() + max
    while (!cond()) {
      if (deadline.hasPassedNow()) fail("condition still false after $max")
      delay(50.milliseconds)
    }
  }

  /** Whether a live process below this test JVM has `K2JVMCompiler` on its command line (the compiler Task 10 starts). */
  protected fun childJavaWithK2JVMCompilerAlive(): Boolean =
    ProcessHandle.current().descendants().anyMatch { process ->
      val info = process.info()
      process.isAlive && (info.commandLine().orElse("") + " " + info.arguments().orElse(emptyArray()).joinToString(" "))
        .contains("K2JVMCompiler")
    }

  /**
   * Fails unless the plugins folder the IDE installs into is the test sandbox's: IJPGP's
   * `<project>/.intellijPlatform/sandbox/<plugin>/<IDE>/plugins-test`, the folder our plugin was loaded from, and not under the
   * real `~/Library/Application Support/JetBrains`.
   */
  protected fun assertPluginsDirIsTheTestSandbox() {
    val pluginsDir = PathManager.getPluginsDir().toAbsolutePath().normalize()
    assertEquals(ourPluginPath().parent.toAbsolutePath().normalize(), pluginsDir)
    assertTrue("not in the test sandbox: $pluginsDir", isInTestSandbox(pluginsDir))
    assertEquals("plugins-test", pluginsDir.fileName.toString())
    assertFalse("the real plugins folder: $pluginsDir", pluginsDir.startsWith(REAL_JETBRAINS))
  }

  /** The IDE folder of the test sandbox (`.../sandbox/<plugin>/<IDE>`), the parent of `plugins-test`. */
  protected fun testSandboxRoot(): Path = ourPluginPath().parent.parent.toAbsolutePath().normalize()

  /** The folder our plugin was loaded from (the test sandbox). */
  protected fun ourPluginPath(): Path = PluginManagerCore.getPlugin(OUR_PLUGIN_ID)!!.pluginPath

  /** The class loader of our plugin. */
  protected fun ourPluginClassLoader(): ClassLoader = PluginManagerCore.getPlugin(OUR_PLUGIN_ID)!!.pluginClassLoader!!

  private fun uninstallIfLoaded(id: String) {
    val descriptor = PluginManagerCore.getPlugin(PluginId.getId(id)) as? PluginMainDescriptor ?: return
    if (!PluginManagerCore.isLoaded(descriptor.pluginId)) return
    // The uninstall must run on the EDT; the test thread itself is not it (runInDispatchThread is false).
    ApplicationManager.getApplication().invokeAndWait { PluginInstaller.uninstallDynamicPlugin(descriptor) }
  }

  private fun deleteTestJarsFromPluginsDir() {
    val pluginsDir = PathManager.getPluginsDir()
    if (!pluginsDir.exists()) return
    Files.newDirectoryStream(pluginsDir, "monet-*.jar").use { jars -> jars.forEach(Files::deleteIfExists) }
  }

  /** Runs every step; keeps the first failure and attaches the later ones to it. */
  private class Failures {
    private var first: Throwable? = null

    fun step(block: () -> Unit) {
      try {
        block()
      }
      catch (t: Throwable) {
        // Rethrown by rethrow() below, cancellation included: nothing is swallowed.
        val earlier = first
        if (earlier == null) first = t else earlier.addSuppressed(t)
      }
    }

    fun rethrow() {
      first?.let { throw it }
    }
  }

  protected companion object {
    private val OUR_PLUGIN_ID: PluginId = PluginId.getId("com.gafner.monet")

    /** The real JetBrains folders on macOS, where no test may write. */
    val REAL_JETBRAINS: Path = Path.of(System.getProperty("user.home"), "Library", "Application Support", "JetBrains")

    /** Whether [path] lies under an IJPGP sandbox (`.intellijPlatform/sandbox`). */
    fun isInTestSandbox(path: Path): Boolean =
      path.any { it.toString() == ".intellijPlatform" } && path.any { it.toString() == "sandbox" }
  }
}
