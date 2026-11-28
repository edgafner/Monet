package com.gafner.monet.testing

import com.gafner.monet.store.MonetPathsService
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.application.PathManager
import java.nio.file.Files
import java.nio.file.Path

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

  /**
   * The plugins folder the IDE installs into (and that [MonetLightTestCase.tearDown] deletes `monet-*.jar` from) is the test
   * sandbox's, never the user's real one. [MonetLightTestCase.setUp] asserts the same as a precondition of every light test.
   */
  fun testPluginsDirIsTheTestSandbox() {
    assertPluginsDirIsTheTestSandbox()
  }

  /** The startup action script ([MonetLightTestCase.tearDown] deletes it) is the test sandbox's, never the user's IDE's. */
  fun testStartupScriptDirIsTheTestSandbox() {
    val dir = PathManager.getStartupScriptDir().toAbsolutePath().normalize()
    assertTrue("not in the test sandbox: $dir", dir.startsWith(testSandboxRoot()))
    assertTrue("not in the test sandbox: $dir", isInTestSandbox(dir))
    assertFalse("the real IDE folders: $dir", dir.startsWith(REAL_JETBRAINS))
    val realCaches = Path.of(System.getProperty("user.home"), "Library", "Caches", "JetBrains")
    assertFalse("the real IDE caches: $dir", dir.startsWith(realCaches))
  }

  /** No test touches the real `~/.monet`, the real private folder or the real applied store: the service holds temp roots. */
  fun testPathsServiceUsesTempRoots() {
    val p = service<MonetPathsService>().paths
    assertTrue(p.work.startsWith(tmpHome))
    assertTrue(p.privateDir.startsWith(tmpHome))
    assertTrue(p.applied.startsWith(tmpHome))
  }
}
