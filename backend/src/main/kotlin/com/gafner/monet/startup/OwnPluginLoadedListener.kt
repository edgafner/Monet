package com.gafner.monet.startup

import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor

/**
 * Starts the one-time work after a live install or update of Monet itself: then neither the app-frame callbacks nor (with no
 * project open) the project activity run again. The IDE calls this on the EDT after our listeners are registered, and never at a
 * normal IDE start. Registered in `Monet.backend.xml` (`applicationListeners`).
 */
class OwnPluginLoadedListener : DynamicPluginListener {
  override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) {
    if (pluginDescriptor.pluginId.idString == OWN_PLUGIN_ID) StartOnce.getInstance().triggerInBackground()
  }

  companion object {
    const val OWN_PLUGIN_ID: String = "com.gafner.monet"
  }
}
