package com.gafner.monet.testing

import com.intellij.ide.plugins.InstalledPluginsState
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginMainDescriptor
import com.intellij.ide.plugins.PluginEnabler
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.MonetPathsService
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.PluginId
import com.intellij.testFramework.common.timeoutRunBlocking
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineScope
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.time.Duration.Companion.seconds

/**
 * Base of every platform light test that needs our plugin. Tier a, run with `./gradlew :test`.
 *
 * Rules every subclass follows:
 * - Test methods have block bodies that return `Unit`: `fun testX() { run { ... } }`, never `fun testX() = run { ... }`. JUnit 3
 *   silently skips a test method that does not return `void`.
 * - Paths are rooted in [tmpHome], never in the real `~/.monet` or the real private folder.
 * - Every plugin id a test installs goes into [testPluginIds], so [tearDown] can unload it.
 *
 * Minimal on purpose: later tasks extend it (temp paths for the services, the platform gateway, waiting helpers).
 */
@OptIn(ExperimentalPathApi::class)
abstract class MonetLightTestCase : BasePlatformTestCase() {
  /** A fresh temporary folder per test, deleted in [tearDown]. */
  protected lateinit var tmpHome: Path

  /** Ids of the customization plugins this test installed; [tearDown] uninstalls those that are still loaded. */
  protected val testPluginIds: MutableSet<String> = linkedSetOf()

  // The body runs in `timeoutRunBlocking`, which must not be called on the EDT: a light test blocks its own thread while
  // the coroutines it starts need the EDT (that is a deadlock).
  override fun runInDispatchThread(): Boolean = false

  override fun setUp() {
    super.setUp()
    tmpHome = Files.createTempDirectory("monet-light-")
    // Every path the services use is under the temp folder, never the real ~/.monet or the real private folder.
    service<MonetPathsService>().useForTests(MonetPaths(tmpHome, tmpHome.resolve("private"), tmpHome.resolve("config")), testRootDisposable)
  }

  override fun tearDown() {
    // Platform calls only, and always: a failing test must not leave a loaded plugin, a jar or a restart flag for the next test.
    // Each step is guarded by its own try/finally, so one failing step does not skip the others. ProcessCanceledException and
    // CancellationException are never caught here, so they pass through untouched.
    try {
      uninstallLoadedTestPlugins()
    }
    finally {
      try {
        deleteTestJarsFromPluginsDir()
      }
      finally {
        try {
          PluginEnabler.HEADLESS.enableById(testPluginIds.map { PluginId.getId(it) }.toSet())
          InstalledPluginsState.getInstance().isRestartRequired = false
        }
        finally {
          try {
            if (this::tmpHome.isInitialized) tmpHome.deleteRecursively()
          }
          finally {
            super.tearDown()
          }
        }
      }
    }
  }

  /** Runs [body] with a 60 s limit. Unit only: a test method must not return a value (see the class comment). */
  protected fun run(body: suspend CoroutineScope.() -> Unit) {
    timeoutRunBlocking(60.seconds) { body() }
  }

  /** The folder our plugin was loaded from (the test sandbox). */
  protected fun ourPluginPath(): Path = PluginManagerCore.getPlugin(OUR_PLUGIN_ID)!!.pluginPath

  /** The class loader of our plugin. */
  protected fun ourPluginClassLoader(): ClassLoader = PluginManagerCore.getPlugin(OUR_PLUGIN_ID)!!.pluginClassLoader!!

  private fun uninstallLoadedTestPlugins() {
    for (id in testPluginIds) {
      val descriptor = PluginManagerCore.getPlugin(PluginId.getId(id)) as? PluginMainDescriptor ?: continue
      if (!PluginManagerCore.isLoaded(descriptor.pluginId)) continue
      // The uninstall must run on the EDT; the test thread itself is not it (runInDispatchThread is false).
      ApplicationManager.getApplication().invokeAndWait { PluginInstaller.uninstallDynamicPlugin(descriptor) }
    }
  }

  private fun deleteTestJarsFromPluginsDir() {
    val pluginsDir = PathManager.getPluginsDir()
    if (!pluginsDir.exists()) return
    Files.newDirectoryStream(pluginsDir, "monet-*.jar").use { jars -> jars.forEach(Files::deleteIfExists) }
  }

  private companion object {
    val OUR_PLUGIN_ID: PluginId = PluginId.getId("com.gafner.monet")
  }
}
