package com.gafner.monet.engine

import com.gafner.monet.testing.MonetLightTestCase
import com.gafner.monet.testing.TestPluginJars
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.impl.LaterInvocator
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.replaceService
import com.intellij.toolWindow.ToolWindowHeadlessManagerImpl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLClassLoader
import javax.swing.JDialog
import javax.swing.JPanel
import javax.swing.JWindow
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The real [PlatformUiQuiescer] in a light test. Light tests are headless: no AWT dialog can be shown, so modality is entered
 * directly (`LaterInvocator.enterModal`), and the headless tool window manager's windows are never visible, so the light project
 * gets a tool window manager whose one test tool window keeps its visibility. The dialog title and the Plugins page are covered
 * in the real IDE (Task 23's `openDialogsBlockApply`).
 */
class PlatformUiQuiescerTest : MonetLightTestCase() {
  private val ui by lazy { PlatformUiQuiescer(gw) }

  fun testModalDialogBlocksWithinBound() {
    run {
      val modal = Any()
      withContext(Dispatchers.EDT) { LaterInvocator.enterModal(modal) }
      try {
        val t0 = TimeSource.Monotonic.markNow()
        val r = ui.waitForQuiet(300.milliseconds)
        val took = t0.elapsedNow()
        assertEquals(QuietResult.Blocked("a dialog"), r)
        assertTrue("took $took", took in 300.milliseconds..2.seconds)
      }
      finally {
        // In any modality: while the modal entity is entered, a non-modal EDT dispatch would wait behind it forever.
        withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { LaterInvocator.leaveModal(modal) }
      }
    }
  }

  fun testQuietWhenNothingOpen() {
    run {
      assertEquals(QuietResult.Quiet, ui.waitForQuiet(300.milliseconds))
    }
  }

  fun testSkipHideOnlyWithTestBridge() {
    run {
      val engine = CustomizationEngine.getInstance()
      val before = System.getProperty(TEST_BRIDGE)
      System.clearProperty(TEST_BRIDGE)
      try {
        assertFailsWith<IllegalStateException> { engine.setSkipHideForTests(true) }
        assertFalse(engine.uiQuiescer.skipHideForTests)

        System.setProperty(TEST_BRIDGE, "true")
        val window = installTestToolWindow()
        window.show()
        engine.setSkipHideForTests(true)
        try {
          val token = engine.uiQuiescer.hideAndClose(PLUGIN_ID, listOf(TOOL_WINDOW_ID))
          assertTrue("the negative control must leave the tool window visible", window.isVisible)
          assertTrue(token.visibleToolWindows.isEmpty())
          assertTrue(token.openFiles.isEmpty())
        }
        finally {
          engine.setSkipHideForTests(false)
        }
        assertFalse(engine.uiQuiescer.skipHideForTests)
      }
      finally {
        if (before == null) System.clearProperty(TEST_BRIDGE) else System.setProperty(TEST_BRIDGE, before)
      }
    }
  }

  fun testHideAndRestoreToolWindow() {
    run {
      val window = installTestToolWindow()
      window.show()
      assertTrue(window.isVisible)

      val token = ui.hideAndClose(PLUGIN_ID, listOf(TOOL_WINDOW_ID, "monet.test.notThere"))
      assertFalse(window.isVisible)
      assertEquals(listOf(TOOL_WINDOW_ID), token.visibleToolWindows.values.single())

      ui.restore(token)
      assertTrue(window.isVisible)
    }
  }

  /**
   * Only the window's own class, its dialog wrapper's or its popup's content component's counts (fix round 1): an IDE dialog that
   * hosts a customization's panel (the Settings dialog on its page) is not the customization's, so Apply never cancels it.
   * Headless: the predicate takes classes and an unshown component, no window is created.
   */
  fun testOnlyWhatTheCustomizationDefinedIsOwned() {
    val jar = TestPluginJars(tmpHome.resolve("owned")).jar(
      "owned.jar", "<idea-plugin/>",
      mapOf(
        "w/OwnDialog.java" to "package w; public class OwnDialog extends java.awt.Dialog { public OwnDialog() { super((java.awt.Frame) null); } }",
        "w/OwnPanel.java" to "package w; public class OwnPanel extends javax.swing.JPanel {}",
      ),
    )
    URLClassLoader(arrayOf(jar.toUri().toURL()), ClassLoader.getPlatformClassLoader()).use { loader ->
      val ownPanel = loader.loadClass("w.OwnPanel").getConstructor().newInstance() as JPanel
      val ideHost = JPanel().apply { add(ownPanel) }

      assertTrue(PlatformUiQuiescer.isOwnedBy(loader.loadClass("w.OwnDialog"), null, null, loader))
      assertTrue(PlatformUiQuiescer.isOwnedBy(JDialog::class.java, loader.loadClass("w.OwnDialog"), null, loader))
      assertTrue(PlatformUiQuiescer.isOwnedBy(JWindow::class.java, null, ownPanel, loader))

      // The IDE's dialog (here: its wrapper class is the platform's) showing the customization's panel somewhere inside.
      assertFalse(PlatformUiQuiescer.isOwnedBy(JDialog::class.java, DialogWrapper::class.java, null, loader))
      // An IDE popup whose content is the IDE's panel, with the customization's panel inside it.
      assertFalse(PlatformUiQuiescer.isOwnedBy(JWindow::class.java, null, ideHost, loader))
    }
  }

  /** Replaces the light project's tool window manager (until the test ends) with one whose test tool window keeps its visibility. */
  private fun installTestToolWindow(): ToolWindow {
    val manager = TestToolWindowManager(project)
    project.replaceService(ToolWindowManager::class.java, manager, testRootDisposable)
    return manager.window
  }

  /** The headless manager, plus one tool window ([TOOL_WINDOW_ID]) that is shown and hidden for real. */
  private class TestToolWindowManager(project: Project) : ToolWindowHeadlessManagerImpl(project) {
    val window = VisibleToolWindow(project)

    override fun getToolWindow(id: String?): ToolWindow? = if (id == TOOL_WINDOW_ID) window else super.getToolWindow(id)
  }

  private class VisibleToolWindow(project: Project) : ToolWindowHeadlessManagerImpl.MockToolWindow(project) {
    @Volatile
    private var visible = false

    override fun getId(): String = TOOL_WINDOW_ID

    override fun isVisible(): Boolean = visible

    override fun show(runnable: Runnable?) {
      visible = true
      runnable?.run()
    }

    override fun hide(runnable: Runnable?) {
      visible = false
      runnable?.run()
    }
  }

  private companion object {
    const val TEST_BRIDGE = "monet.testBridge"
    const val TOOL_WINDOW_ID = "monet.test.toolWindow"

    /** A customization id that is not installed: the quiescer hides by tool window id, whoever owns it. */
    const val PLUGIN_ID = "com.gafner.monet.c.000000000000"
  }
}
