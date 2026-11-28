package com.gafner.monet.startup

import com.gafner.monet.link.LinkApproval
import com.gafner.monet.link.LinkServer
import com.gafner.monet.store.RecordStore
import com.gafner.monet.testing.MonetLightTestCase
import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.extensions.PluginId
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

class StartOnceTest : MonetLightTestCase() {
  private val startOnce: StartOnce get() = StartOnce.getInstance()

  override fun setUp() {
    super.setUp()
    // Allowed, so the start asks no question.
    LinkApproval.getInstance().allow()
  }

  override fun tearDown() {
    try {
      LinkServer.getInstanceIfCreated()?.stop()
      RecordStore.getInstance().linkAllowed = null
    }
    finally {
      super.tearDown()
    }
  }

  fun testOurOwnPluginLoadedStartsOnceAndOtherPluginsDoNot() {
    run {
      startOnce.optInForTests(testRootDisposable)
      assertNull(LinkServer.getInstance().port)
      // Another plugin's load starts nothing.
      publishLoaded(PluginManagerCore.getPlugin(PluginId.getId(PluginManagerCore.CORE_PLUGIN_ID))!!)
      delay(500)
      assertEquals(0, startOnce.starts)
      assertNull(LinkServer.getInstance().port)
      // Our own load (a live install) starts the link, through the listener registered in Monet.backend.xml.
      val ours = PluginManagerCore.getPlugin(PluginId.getId(OwnPluginLoadedListener.OWN_PLUGIN_ID))!!
      publishLoaded(ours)
      waitUntil(10.seconds) { startOnce.starts == 1 && LinkServer.getInstance().port != null }
      // Again: the guard keeps it at one.
      publishLoaded(ours)
      delay(500)
      assertEquals(1, startOnce.starts)
    }
  }

  /** As the IDE does: on the EDT, to every `DynamicPluginListener` on the application bus. */
  private fun publishLoaded(descriptor: IdeaPluginDescriptor) {
    ApplicationManager.getApplication().invokeAndWait {
      ApplicationManager.getApplication().messageBus.syncPublisher(DynamicPluginListener.TOPIC).pluginLoaded(descriptor)
    }
  }
}
