package com.gafner.monet.ui

import com.gafner.monet.ui.MonetStarterSupport.RESTART_ADVISED
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Spec §6.3 step 5 and spike finding 2: a tool window that is visible when its build is unloaded keeps that build's class loader
 * (`ToolWindowImpl` → its factory → the plugin's loader), so the engine hides every contributed tool window first.
 *
 * Per fixture: apply, show its tool window, restart (the IDE restores it visible from the saved layout, the case of the spike),
 * apply a changed version, remove. Passes only when the IDE's own check logs no "expected to unload but are still referenced"
 * line for it, shows no "Restart advised" notification, and Monet's own check (a weak reference, 20 s) leaves no note. The
 * negative control runs the same steps with hide-before-unload switched off and was meant to see the leak. It is `@Disabled`:
 * 263.8311.100 no longer leaks a visible tool window (findings §18.23; the detectors do fire for a build pinned on purpose). So the
 * positive test proves "the replaced and the removed build are freed", but not that hiding is what frees them.
 */
@Tag("ui")
class ToolWindowLeakTest {
  @ParameterizedTest
  @ValueSource(strings = ["tool-window", "compose-tool-window"])
  fun visibleToolWindowIsFreedAfterChangedApply(fixture: String) {
    val seen = scenario("ToolWindowLeakTest-$fixture", fixture, skipHide = false)
    assertEquals(emptyList<String>(), seen.leaksAfterApply, "the IDE found the replaced build still referenced")
    assertEquals(emptyList<String>(), seen.restartAdvisedAfterApply, "the IDE advised a restart after the changed apply")
    assertEquals("", seen.noteAfterApply, "Monet's own check found the replaced build still in memory")
    assertEquals(emptyList<String>(), seen.leaksAfterRemove, "the IDE found the removed build still referenced")
    assertEquals(emptyList<String>(), seen.restartAdvisedAfterRemove, "the IDE advised a restart after the remove")
  }

  @Test
  @Disabled(
    "Vacuous on 263.8311.100 (findings §18.23): with hide-before-unload switched off, a tool window restored visible from the " +
    "layout is still freed (Swing and Compose fixtures); the three leak detectors do fire when the old build is pinned on " +
    "purpose. Waiting for a ruling on the hide-before-unload rule / a fixture that leaks without it.",
  )
  fun negativeControlWithoutHideFails() {
    val seen = scenario("ToolWindowLeakTest-negative", "tool-window", skipHide = true)
    assertTrue(seen.leaksAfterApply.isNotEmpty(), "with hide-before-unload switched off the IDE must find the replaced build still referenced")
    assertEquals(NOT_FREED, seen.noteAfterApply, "with hide-before-unload switched off Monet's own check must note the leak")
  }

  private class Seen(
    val leaksAfterApply: List<String>,
    val restartAdvisedAfterApply: List<String>,
    val noteAfterApply: String,
    val leaksAfterRemove: List<String>,
    val restartAdvisedAfterRemove: List<String>,
  )

  private fun scenario(testName: String, fixture: String, skipHide: Boolean): Seen {
    val ide = MonetStarterSupport.newIde(testName)
    val id = ID_OF.getValue(fixture)
    val toolWindow = TOOL_WINDOW_OF.getValue(fixture)
    val pluginId = MonetStarterSupport.pluginIdOf(id)
    try {
      ide.run {
        val bridge = bridge()
        bridge.createFromFixture(id, ide.fixture(fixture).toString())
        val first = bridge.applyAndWait(id, APPLY_WAIT_MS)
        assertEquals("LOADED", outcomeOf(first), first)
        assertTrue(bridge.showToolWindow(toolWindow), "the tool window $toolWindow is not registered")
        waitUntil("$toolWindow is visible", 30.seconds) { bridge.toolWindowVisible(toolWindow) }
      }

      lateinit var seen: Seen
      ide.run {
        val bridge = bridge()
        waitForStartupCheck(id)
        // The precondition of the whole test: the IDE restored it visible from the saved layout, as in the spike.
        waitUntil("$toolWindow is restored visible after the restart", 1.minutes) { bridge.toolWindowVisible(toolWindow) }
        if (skipHide) bridge.setSkipHideBeforeUnload(true)

        val marker = ide.sourceDir(id).resolve("src/${MARKER_DIR.getValue(fixture)}/Factory.kt")
        Files.writeString(marker, Files.readString(marker).replace("\"v1\"", "\"v2\""))
        val changed = bridge.applyAndWait(id, APPLY_WAIT_MS)
        ide.unloaded()
        assertEquals("LOADED", outcomeOf(changed), changed)
        assertEquals("v2", bridge.callStatic(id, MARKER_CLASS.getValue(fixture), "text"), "the changed build is not the one running")
        ide.waitForUnloadChecks()
        val logPath = bridge.logPath()
        val leaksAfterApply = leakReports(readIdeaLog(logPath)).filter { pluginId in it }
        val restartAfterApply = notificationTexts().filter { RESTART_ADVISED in it }
        val note = bridge.noteOf(id)
        println("$testName after the changed apply: leaks=$leaksAfterApply restartAdvised=$restartAfterApply note='$note'")

        val removed = bridge.remove(id)
        ide.unloaded()
        assertEquals("REMOVED", outcomeOf(removed), removed)
        ide.waitForUnloadChecks()
        val leaksAfterRemove = leakReports(readIdeaLog(logPath)).filter { pluginId in it } - leaksAfterApply.toSet()
        val restartAfterRemove = notificationTexts().filter { RESTART_ADVISED in it } - restartAfterApply.toSet()
        println("$testName after the remove: leaks=$leaksAfterRemove restartAdvised=$restartAfterRemove")
        seen = Seen(leaksAfterApply, restartAfterApply, note, leaksAfterRemove, restartAfterRemove)
      }
      return seen
    }
    finally {
      ide.cleanUp()
    }
  }

  private companion object {
    const val APPLY_WAIT_MS = 180_000L
    const val NOT_FREED = "old version still in memory; a restart frees it"
    val ID_OF = mapOf("tool-window" to "uitest-tool-window", "compose-tool-window" to "uitest-compose-tool-window")
    val TOOL_WINDOW_OF = mapOf("tool-window" to "Monet UI Test", "compose-tool-window" to "Monet Compose UI Test")
    val MARKER_DIR = mapOf("tool-window" to "uitest/tw", "compose-tool-window" to "uitest/ctw")
    val MARKER_CLASS = mapOf("tool-window" to "uitest.tw.Marker", "compose-tool-window" to "uitest.ctw.Marker")
  }
}
