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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Spec §10.2: Monet itself unloads cleanly while the link runs, after an apply, a changed apply and a remove (so the gateway's
 * install and uninstall have both run from the engine), and with a compile in flight. Unloaded through the platform's own live
 * unload (as the Plugins page does it); then the link's port is closed, the run file is gone, the compiler process is gone, and the
 * IDE's own check finds no class loader of Monet still referenced.
 */
@Tag("ui")
class OwnUnloadTest {
  @Test
  fun ownPluginUnloadsCleanlyWithLinkRunning() {
    val ide = MonetStarterSupport.newIde("OwnUnloadTest")
    val id = "uitest-own-unload"
    val compiling = "uitest-own-unload-compiling"
    try {
      ide.run {
        val bridge = bridge()
        waitUntil("the link runs", 2.minutes) { bridge.linkPort() > 0 }
        val port = bridge.linkPort()
        val runFile = Path.of(bridge.runFilePath())
        val pid = bridge.processId()
        val logPath = bridge.logPath()
        assertTrue(Files.exists(runFile), "no run file at $runFile while the link runs")

        // Apply, a changed apply (an uninstall and an install through the gateway) and a remove (an uninstall): every platform
        // call that can run from the engine's stack has run before Monet goes.
        bridge.createFromFixture(id, ide.fixture("status-widget").toString())
        val report = bridge.applyAndWait(id, 180_000)
        assertEquals("LOADED", outcomeOf(report), report)
        val source = ide.sourceDir(id).resolve("src/uitest/sw/Factory.kt")
        Files.writeString(source, Files.readString(source).replace("\"v1\"", "\"v2\""))
        val changed = bridge.applyAndWait(id, 180_000)
        assertEquals("LOADED", outcomeOf(changed), changed)
        assertEquals("v2", bridge.callStatic(id, "uitest.sw.Marker", "text"))
        val removed = bridge.remove(id)
        assertEquals("REMOVED", outcomeOf(removed), removed)
        assertFalse(isPluginLoaded(MonetStarterSupport.pluginIdOf(id)))

        // A compile in flight when Monet unloads: its process must not outlive our plugin. Applies are held after their compile
        // (a test gate in the engine, reachable only with the test bridge), so this build can never be installed before the unload,
        // however fast the compile is: the unload lands while it compiles or while it waits at the gate.
        bridge.holdSwaps()
        bridge.createFromFixture(compiling, ide.fixture("compose-tool-window").toString())
        val started = bridge.applyAndWait(compiling, 1)
        assertEquals("WAIT_TIMED_OUT", outcomeOf(started), started)
        waitUntil("the compiler process runs", 30.seconds, poll = 20.milliseconds) { compilerProcessesOf(pid).isNotEmpty() }

        val unloaded = withContext(OnDispatcher.EDT) { utility(DynamicPluginsRef::class).unloadPlugin(pluginDescriptor(OWN_ID)!!) }
        ide.unloaded()
        assertTrue(unloaded, "the IDE could not unload Monet without a restart")
        assertFalse(isPluginLoaded(OWN_ID))

        waitUntil("the link's port is closed", 1.minutes) { !accepts(port) }
        waitUntil("the run file is gone", 1.minutes) { !Files.exists(runFile) }
        waitUntil("no compiler process of the IDE is left", 1.minutes) { compilerProcessesOf(pid).isEmpty() }
        assertFalse(isPluginLoaded(MonetStarterSupport.pluginIdOf(compiling)), "the compile in flight still loaded its build")
        ide.waitForUnloadChecks()
        val leaks = leakReports(readIdeaLog(logPath)).filter { OWN_REF.containsMatchIn(it) }
        println("OwnUnloadTest: port $port closed, run file $runFile gone, leaks naming Monet: $leaks")
        assertEquals(emptyList<String>(), leaks, "the IDE found Monet's class loader still referenced")
      }
    }
    finally {
      ide.cleanUp()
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
