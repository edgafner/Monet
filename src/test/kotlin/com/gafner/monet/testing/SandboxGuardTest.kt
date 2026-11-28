package com.gafner.monet.testing

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import java.nio.file.Files

/** Our plugin is in the test sandbox: the light tests of later tasks depend on it. */
class SandboxGuardTest : MonetLightTestCase() {
  fun testOurPluginIsLoaded() {
    assertNotNull(PluginManagerCore.getPlugin(PluginId.getId("com.gafner.monet")))
  }

  /** The bundled compiler sits in `<plugin>/compiler/`, never `lib/`, in the test sandbox too (Task 10's CompilerLocator reads it). */
  fun testCompilerFolderInTestSandbox() {
    val descriptor = PluginManagerCore.getPlugin(PluginId.getId("com.gafner.monet"))
    assertNotNull(descriptor)
    val jar = descriptor!!.pluginPath.resolve("compiler/kotlin-compiler-embeddable-2.4.21.jar")
    assertTrue("missing $jar", Files.isRegularFile(jar))
  }
}
