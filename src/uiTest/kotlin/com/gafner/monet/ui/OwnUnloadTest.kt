package com.gafner.monet.ui

import com.intellij.driver.client.utility
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.isPluginLoaded
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.jvm.optionals.getOrNull
import kotlin.time.Duration.Companion.minutes

/**
 * Spec §10.2: Monet itself unloads cleanly while the link runs and after an apply. Unloaded through the platform's own live unload
 * (as the Plugins page does it); then the link's port is closed, the run file is gone, no compiler process of the IDE is left, and
 * the IDE's own check finds no class loader of Monet still referenced.
 */
@Tag("ui")
class OwnUnloadTest {
  @Test
  fun ownPluginUnloadsCleanlyWithLinkRunning() {
    val ide = MonetStarterSupport.newIde("OwnUnloadTest")
    val id = "uitest-own-unload"
    try {
      ide.run {
        val bridge = bridge()
        waitUntil("the link runs", 2.minutes) { bridge.linkPort() > 0 }
        val port = bridge.linkPort()
        val runFile = Path.of(bridge.runFilePath())
        val pid = bridge.processId()
        val logPath = bridge.logPath()
        assertTrue(Files.exists(runFile), "no run file at $runFile while the link runs")

        bridge.createFromFixture(id, ide.fixture("status-widget").toString())
        val report = bridge.applyAndWait(id, 180_000)
        assertEquals("LOADED", outcomeOf(report), report)

        val unloaded = withContext(OnDispatcher.EDT) { utility(DynamicPluginsRef::class).unloadPlugin(pluginDescriptor(OWN_ID)!!) }
        ide.unloaded()
        assertTrue(unloaded, "the IDE could not unload Monet without a restart")
        assertFalse(isPluginLoaded(OWN_ID))
        // The customization does not depend on Monet and stays.
        assertTrue(isPluginLoaded(MonetStarterSupport.pluginIdOf(id)))

        waitUntil("the link's port is closed", 1.minutes) { !accepts(port) }
        waitUntil("the run file is gone", 1.minutes) { !Files.exists(runFile) }
        val compilers = compilerProcessesOf(pid)
        assertEquals(emptyList<String>(), compilers, "compiler processes of the IDE are left")

        ide.waitForUnloadChecks()
        val leaks = leakReports(readIdeaLog(logPath)).filter { OWN_REF.containsMatchIn(it) }
        println("OwnUnloadTest: port $port closed, run file $runFile gone, leaks naming Monet: $leaks")
        assertEquals(emptyList<String>(), leaks, "the IDE found Monet's class loader still referenced")
      }
    }
    finally {
      ide.projectDir.toFile().deleteRecursively()
    }
  }

  private fun accepts(port: Int): Boolean =
    try {
      Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 1_000) }
      true
    }
    catch (_: IOException) {
      false
    }

  /** The command lines of the processes under the IDE [pid] that run the Kotlin compiler. */
  private fun compilerProcessesOf(pid: Long): List<String> {
    val ide = ProcessHandle.of(pid).getOrNull() ?: return emptyList()
    return ide.descendants().toList()
      .mapNotNull { it.info().commandLine().getOrNull() }
      .filter { "K2JVMCompiler" in it || "kotlin-compiler" in it }
  }

  private companion object {
    const val OWN_ID = "com.gafner.monet"

    /** Our own plugin or one of its content modules, never a customization (`com.gafner.monet.c.`). */
    val OWN_REF = Regex("""com\.gafner\.monet(?!\.c\.)|Monet\.(backend|frontend|shared)""")
  }
}
