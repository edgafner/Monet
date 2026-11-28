package com.gafner.monet.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Spec §6.3 step 4 with real dialogs (light tests are headless and cannot show one, Task 16): an open modal dialog blocks an apply
 * after the 10 s wait and the message names its title; the Plugins settings page blocks at once.
 *
 * 263.8311.100 opens Settings in a NON-modal window by default (`SettingsNonModalDialogFactory`, advanced setting
 * `ide.ui.non.modal.settings.window`; findings §18.23). So the first run forces the modal Settings dialog (the same setting, as a
 * system property) to have a real modal dialog with a known title; the second run uses the default: a non-modal Settings window
 * does not block, the Plugins page in it does, at once.
 */
@Tag("ui")
class OpenDialogsTest {
  @Test
  fun openDialogsBlockApply() {
    val ide = MonetStarterSupport.newIde("OpenDialogsTest", mapOf(NON_MODAL_SETTINGS to "false"))
    val id = "uitest-open-dialogs"
    try {
      var baseline = Duration.ZERO
      ide.run {
        val bridge = bridge()
        bridge.createFromFixture(id, ide.fixture("tool-window").toString())
        // The time a full apply takes here with no dialog (snapshot, compile, load): what "at once" is measured against.
        val first = timed { bridge.applyAndWait(id, APPLY_WAIT_MS) }
        baseline = first.second
        assertEquals("LOADED", outcomeOf(first.first), first.first)

        changeSource(ide, id, "v2")
        bridge.openSettingsLater("")
        waitUntil("the modal Settings dialog shows", 30.seconds) { bridge.modalDialogTitles().isNotEmpty() }
        val (blocked, settingsTook) = timed { bridge.applyAndWait(id, APPLY_WAIT_MS) }
        println("OpenDialogsTest with the modal Settings open (${bridge.modalDialogTitles()}): $blocked after $settingsTook (baseline apply $baseline)")
        assertEquals("BLOCKED", outcomeOf(blocked), blocked)
        assertTrue("Settings" in messageOf(blocked), "the message does not name the dialog: ${messageOf(blocked)}")
        // About 10 s: the wait itself, plus at most the work before it (as long as the baseline apply) and a margin.
        assertTrue(settingsTook >= 10.seconds, "blocked after $settingsTook, before the 10 s wait ended")
        assertTrue(settingsTook <= 10.seconds + baseline + 3.seconds, "blocked after $settingsTook: much later than the 10 s wait (baseline apply $baseline)")
        assertEquals(1, bridge.closeModalDialogs())

        bridge.openSettingsLater(PLUGINS_PAGE)
        waitUntil("the modal Settings dialog on the Plugins page shows", 30.seconds) { bridge.modalDialogTitles().isNotEmpty() && bridge.pluginsPageShowing() }
        val (atOnce, pluginsTook) = timed { bridge.applyAndWait(id, APPLY_WAIT_MS) }
        println("OpenDialogsTest with the Plugins page open (modal): $atOnce after $pluginsTook")
        assertBlockedAtOnce(atOnce, pluginsTook, baseline)
        assertEquals(1, bridge.closeModalDialogs())

        waitUntil("no dialog is open", 30.seconds) { bridge.modalDialogTitles().isEmpty() }
        val loaded = bridge.applyAndWait(id, APPLY_WAIT_MS)
        assertEquals("LOADED", outcomeOf(loaded), loaded)
        assertEquals("v2", bridge.callStatic(id, "uitest.tw.Marker", "text"))
      }

      // The default: Settings in a non-modal window.
      ide.context.applyVMOptionsPatch { removeSystemProperty(NON_MODAL_SETTINGS, false) }
      ide.run {
        val bridge = bridge()
        changeSource(ide, id, "v3")
        // A page that is not the Plugins page (opening on the default page would show the page selected last: Plugins).
        bridge.openSettingsLater(APPEARANCE_PAGE)
        waitUntil("the Settings window shows", 30.seconds) { bridge.dialogTitles().contains("Settings") }
        assertEquals("", bridge.modalDialogTitles(), "the default Settings window is modal here")
        val (notBlocked, took) = timed { bridge.applyAndWait(id, APPLY_WAIT_MS) }
        println("OpenDialogsTest with the non-modal Settings window open (${bridge.dialogTitles()}): $notBlocked after $took")
        assertEquals("LOADED", outcomeOf(notBlocked), "a non-modal Settings window on another page does not block: $notBlocked")
        assertTrue(took < 10.seconds, "the apply waited for the non-modal Settings window ($took)")

        changeSource(ide, id, "v4")
        bridge.openSettingsLater(PLUGINS_PAGE)
        waitUntil("the Settings window shows the Plugins page", 30.seconds) { bridge.pluginsPageShowing() }
        val (atOnce, pluginsTook) = timed { bridge.applyAndWait(id, APPLY_WAIT_MS) }
        println("OpenDialogsTest with the Plugins page open (non-modal window, ${bridge.dialogTitles()}): $atOnce after $pluginsTook")
        assertBlockedAtOnce(atOnce, pluginsTook, baseline)
        assertEquals("v3", bridge.callStatic(id, "uitest.tw.Marker", "text"))
      }
    }
    finally {
      ide.cleanUp()
    }
  }

  private fun assertBlockedAtOnce(report: String, took: Duration, baseline: Duration) {
    assertEquals("BLOCKED", outcomeOf(report), report)
    assertTrue("Plugins" in messageOf(report), "the message does not name the Plugins page: ${messageOf(report)}")
    // Within 2 s of the work before the quiet check (the snapshot and the compile, which the baseline apply also did), and never as
    // long as the 10 s wait for a modal dialog.
    assertTrue(took <= baseline + 2.seconds, "blocked after $took: not at once (baseline apply $baseline)")
    assertTrue(took < 10.seconds, "blocked after $took: that is the 10 s dialog wait, not at once")
  }

  private fun <T> timed(block: () -> T): Pair<T, Duration> {
    val start = TimeSource.Monotonic.markNow()
    val result = block()
    return result to start.elapsedNow()
  }

  private fun changeSource(ide: MonetIde, id: String, marker: String) {
    val source = ide.sourceDir(id).resolve("src/uitest/tw/Factory.kt")
    Files.writeString(source, Files.readString(source).replace(Regex("\"v\\d+\""), "\"$marker\""))
  }

  private companion object {
    const val APPLY_WAIT_MS = 180_000L
    const val NON_MODAL_SETTINGS = "ide.ui.non.modal.settings.window"

    /** `PluginManagerConfigurable.ID`. */
    const val PLUGINS_PAGE = "preferences.pluginManager"
    const val APPEARANCE_PAGE = "preferences.lookFeel"
  }
}
