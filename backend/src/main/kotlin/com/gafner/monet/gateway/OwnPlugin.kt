package com.gafner.monet.gateway

import com.intellij.ide.plugins.cl.PluginAwareClassLoader
import com.intellij.openapi.extensions.PluginDescriptor
import org.jetbrains.annotations.TestOnly

/**
 * Monet's own plugin descriptor, read from Monet's own plugin class loader (public API), not from the plugin set.
 *
 * Light tests do not load Monet in a plugin class loader, so they install a descriptor with [setForTests].
 */
object OwnPlugin {
  @Volatile
  private var testDescriptor: PluginDescriptor? = null

  /** The test override when one is set, else the descriptor of the plugin class loader that loaded Monet; null outside one. */
  fun descriptor(): PluginDescriptor? =
    testDescriptor ?: (OwnPlugin::class.java.classLoader as? PluginAwareClassLoader)?.pluginDescriptor

  @TestOnly
  fun setForTests(descriptor: PluginDescriptor?) {
    testDescriptor = descriptor
  }
}
