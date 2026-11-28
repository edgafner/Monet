package com.gafner.monet.testing

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId

/** Our plugin is in the test sandbox: the light tests of later tasks depend on it. */
class SandboxGuardTest : MonetLightTestCase() {
  fun testOurPluginIsLoaded() {
    assertNotNull(PluginManagerCore.getPlugin(PluginId.getId("com.gafner.monet")))
  }
}
