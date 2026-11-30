package com.gafner.monet.gateway

import com.gafner.monet.store.CustomizationId
import com.gafner.monet.testing.MonetLightTestCase
import com.gafner.monet.testing.TestPluginJars
import com.intellij.ide.plugins.DisabledPluginsState
import com.intellij.ide.plugins.PluginEnabler
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.plugins.PluginXmlPathResolver
import com.intellij.ide.plugins.loadDescriptor
import com.intellij.ide.startup.StartupActionScriptManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.extensions.PluginId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertIs

/**
 * The proof spec §11 asks for before anything else is built on §6.1: an INSTALLED customization is replaced live (uninstall v1,
 * install v2, v2's code runs), also while a v1 class is still held. v1, v2 and v3 all carry the store's file name
 * `monet-<hash12>.jar`; a live install puts each build in the plugins folder under a name of its own,
 * `monet-<hash12>-<sha12>.jar` ([Platform263Gateway.installedJarName]).
 */
class GatewayInstallTest : MonetLightTestCase() {
  private lateinit var jars: TestPluginJars
  private lateinit var v1: Path
  private lateinit var v2: Path
  private lateinit var v3: Path

  override fun setUp() {
    super.setUp()
    testPluginIds += listOf(ID, FRESH.pluginId, OTHER.pluginId)
    jars = TestPluginJars(tmpHome.resolve("jars"))
    v1 = jars.customization(CID, "1")
    v2 = jars.customization(CID, "2")
    v3 = jars.customization(CID, "3")
  }

  fun testReadDescriptorOfBuiltJar() {
    val info = gw.readDescriptor(v1)!!
    assertEquals(ID, info.id)
    assertEquals("1", info.version)
  }

  fun testInstallsAndLoadsFreshJar() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      assertEquals("1", callV())
    }
  }

  fun testReplacesInstalledVersionLive() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      val p = gw.installedJar(ID)!!
      val cl1 = gw.classLoaderOf(ID)
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      assertFalse(p.exists())
      assertNull(gw.loaded(ID))
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v2))
      assertEquals("2", callV())
      assertNotSame(cl1, gw.classLoaderOf(ID))
      assertEquals("2", gw.loaded(ID)!!.version)
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v3))
      assertEquals("3", callV())
      assertEquals("3", gw.loaded(ID)!!.version)
    }
  }

  fun testReplacesWhileOldClassloaderIsHeld() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      val held = gw.classLoaderOf(ID)!!.loadClass("t.V")
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v2))
      assertEquals("2", callV())
      assertEquals("1", held.getMethod("v").invoke(null))
    }
  }

  fun testInstallWhileOldLoadedRefusesWithoutTouchingTheJar() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      val before = gw.installedJar(ID)!!.readBytes()
      assertIs<InstallResult.NeedsRestart>(gw.installAndLoad(v2))
      assertContentEquals(before, gw.installedJar(ID)!!.readBytes())
      assertEquals("1", callV())
      // Still loaded but disabled on disk (pending a restart): the disabled branch must not copy over the open jar either.
      DisabledPluginsState.setEnabledState(setOf(PluginId.getId(ID)), false)
      assertIs<InstallResult.NeedsRestart>(gw.installAndLoad(v2))
      assertContentEquals(before, gw.installedJar(ID)!!.readBytes())
      // Its uninstall leaves no stale descriptor in the IDE's plugin set, and the id stays disabled.
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      assertNull(PluginManagerCore.getPlugin(PluginId.getId(ID)))
      assertNull(gw.installedJar(ID))
      assertTrue(gw.isDisabled(ID))
    }
  }

  fun testDisabledIdIsCopiedNotLoaded() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      DisabledPluginsState.setEnabledState(setOf(PluginId.getId(ID)), false)
      assertEquals(InstallResult.Disabled, gw.installAndLoad(v2))
      assertNull(gw.loaded(ID))
      assertTrue(gw.installedJar(ID)!!.exists())
      assertTrue(gw.isDisabled(ID))
    }
  }

  /**
   * An id that was never installed, disabled first, then handed straight to the platform's install call (not the gateway, which
   * never calls the platform for a disabled id). Pins what 263.8311.100 does, so a platform change shows up here: the call
   * returns false (restart), nothing is loaded, the jar is left in the plugins folder, and the disabled flag is DROPPED anyway.
   * The load is refused because the actual context still has the id disabled ("was expected to be loaded but was excluded: ...
   * is marked disabled"), and `PluginInstaller` then enables it regardless of the result.
   */
  fun testFreshDisabledIdBehaviourIsPinned() {
    run {
      val jar = jars.customization(FRESH, "1")
      val id = PluginId.getId(FRESH.pluginId)
      DisabledPluginsState.setEnabledState(setOf(id), false)
      assertTrue(PluginEnabler.HEADLESS.isDisabled(id))
      val descriptor = loadDescriptor(jar, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)!!
      val result = withContext(Dispatchers.EDT) { PluginInstaller.installAndLoadDynamicPlugin(jar, descriptor) }
      val loaded = PluginManagerCore.isLoaded(id)
      val disabled = PluginEnabler.HEADLESS.isDisabled(id)
      val copied = gw.installedJar(FRESH.pluginId) != null
      assertEquals("result, loaded, disabled, copied", listOf(false, false, false, true), listOf(result, loaded, disabled, copied))
    }
  }

  fun testReasonForComponents() {
    val jar = jars.customization(OTHER, "1", extraXml = "<application-components><component><implementation-class>t.V</implementation-class></component></application-components>")
    assertContains(gw.reasonCannotLoad(jar)!!, "component", ignoreCase = true)
  }

  /**
   * `com.intellij.projectIndexesWarmupSupport` is the first extension point without `dynamic="true"` in the 2026.3.1 (263.8311.100)
   * `lib/` jar descriptors (`lib/intellij.idea.ultimate.customization.jar`, `META-INF/plugin.xml`).
   */
  fun testReasonForNonDynamicExtensionPoint() {
    val jar = jars.customization(OTHER, "1", extraXml = """<extensions defaultExtensionNs="com.intellij"><projectIndexesWarmupSupport implementation="t.V"/></extensions>""")
    assertContains(gw.reasonCannotLoad(jar)!!, "uses non-dynamic extension point 'com.intellij.projectIndexesWarmupSupport' from module intellij.platform.warmup")
  }

  fun testInstalledCustomizationsListsUnloadedJars() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      copyIntoPluginsDir(v2)
      assertNull(gw.loaded(ID))
      assertEquals(listOf(ID), gw.installedCustomizations().map { it.id })
    }
  }

  /** Remove deletes a jar of the id that is not loaded; a loaded one is refused. */
  fun testDeleteUnloadedJarRefusesLoadedAndDeletesUnloaded() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      assertFalse(gw.deleteUnloadedJar(ID))
      assertNotNull(gw.installedJar(ID))
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      copyIntoPluginsDir(v2)
      assertTrue(gw.deleteUnloadedJar(ID))
      assertNull(gw.installedJar(ID))
      assertFalse(gw.deleteUnloadedJar(ID))
    }
  }

  /**
   * Characterization pin: a plugin that is loaded but disabled on disk (pending a restart) still counts as loaded for the gateway's
   * install/delete checks, though `loaded` hides it. Guards the swap to the public `PluginManagerCore.isLoaded(PluginId)`.
   */
  fun testLoadedButDisabledOnDiskStillCountsAsLoaded() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      val id = PluginId.getId(ID)
      PluginEnabler.HEADLESS.disableById(setOf(id))
      try {
        assertTrue(gw.isDisabled(ID))
        assertNull(gw.loaded(ID))
        assertEquals(InstallResult.NeedsRestart("an older version is still loaded"), gw.installAndLoad(v2))
        assertFalse(gw.deleteUnloadedJar(ID))
        assertNotNull(gw.installedJar(ID))
      }
      finally {
        PluginEnabler.HEADLESS.enableById(setOf(id))
      }
    }
  }

  fun testLiveInstallUsesTheBuildsOwnFileName() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      val name = gw.installedJar(ID)!!.fileName.toString()
      assertEquals(Platform263Gateway.installedJarName(CID.hash12, v1), name)
      assertFalse(name == CID.jarName)
    }
  }

  fun testReplacedBuildGetsANewNameAndOnlyOneJarStays() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      val first = gw.installedJar(ID)!!.fileName.toString()
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v2))
      val second = gw.installedJar(ID)!!.fileName.toString()
      assertFalse("$first == $second", first == second)
      assertEquals(listOf(second), jarsOfId())
      assertEquals("2", gw.classLoaderOf(ID)!!.loadClass("t.V").getMethod("v").invoke(null))
    }
  }

  fun testReapplyingTheSameBytesGivesTheSameName() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      val first = gw.installedJar(ID)!!.fileName.toString()
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      assertEquals(first, gw.installedJar(ID)!!.fileName.toString())
    }
  }

  fun testDisabledCopyReplacesAnEarlierJar() {
    run {
      DisabledPluginsState.setEnabledState(setOf(PluginId.getId(ID)), false)
      assertEquals(InstallResult.Disabled, gw.installAndLoad(v1))
      assertEquals(InstallResult.Disabled, gw.installAndLoad(v2))
      assertEquals(1, jarsOfId().size)
      assertContentEquals(v2.readBytes(), gw.installedJar(ID)!!.readBytes())
    }
  }

  fun testLegacyNamedJarIsStillHandled() {
    run {
      val legacy = PathManager.getPluginsDir().resolve(CID.jarName)
      Files.createDirectories(legacy.parent)
      Files.copy(v1, legacy)
      assertEquals(legacy, gw.installedJar(ID))
      assertEquals(listOf(ID), gw.installedCustomizations().map { it.id })
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v2))
      assertEquals(listOf(Platform263Gateway.installedJarName(CID.hash12, v2)), jarsOfId())
      assertEquals("2", callV())
      // A fresh run: nothing loaded, only a legacy-named jar (what a restart-staged install leaves).
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      Files.copy(v1, legacy)
      assertTrue(gw.deleteUnloadedJar(ID))
      assertFalse(legacy.exists())
      assertEquals(emptyList<String>(), jarsOfId())
    }
  }

  /** Final review T8: an uninstall the platform did also deletes every other jar of the id left in the plugins folder. */
  fun testUninstallDeletesEveryJarOfTheId() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      Files.copy(v2, PathManager.getPluginsDir().resolve(CID.jarName))
      assertEquals(2, jarsOfId().size)
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      assertEquals(emptyList<String>(), jarsOfId())
    }
  }

  /**
   * Final review T8: a restart-staged replace deletes the installed jar at the next start. When the IDE's descriptor names a path
   * that is no longer a file (its jar went), the jar in the plugins folder is the one to delete.
   */
  fun testStagedReplaceDeletesTheJarThatIsThere() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      val gone = gw.installedJar(ID)!!
      Files.delete(gone)
      val legacy = PathManager.getPluginsDir().resolve(CID.jarName)
      Files.copy(v1, legacy)
      gw.stageForRestart(v2, ID)
      val script = PathManager.getStartupScriptDir().resolve(StartupActionScriptManager.ACTION_SCRIPT_FILE)
      val commands = StartupActionScriptManager.loadActionScript(script).map { it.toString() }
      assertTrue(commands.toString(), commands.any { it.startsWith("delete[") && legacy.toString() in it })
      assertFalse(commands.toString(), commands.any { gone.toString() in it })
    }
  }

  private fun callV(): String = gw.classLoaderOf(ID)!!.loadClass("t.V").getMethod("v").invoke(null) as String

  /** The file names of every `monet-<hash12>*.jar` of [ID] in the plugins folder, sorted. */
  private fun jarsOfId(): List<String> {
    val dir = PathManager.getPluginsDir()
    if (!Files.isDirectory(dir)) return emptyList()
    return Files.newDirectoryStream(dir, "monet-${CID.hash12}*.jar").use { s -> s.map { it.fileName.toString() }.sorted() }
  }

  private fun copyIntoPluginsDir(jar: Path) {
    Files.copy(jar, PathManager.getPluginsDir().resolve(jar.fileName))
  }

  private companion object {
    val CID: CustomizationId = CustomizationId.parse("gateway-proof")!!
    val ID: String = CID.pluginId
    val FRESH: CustomizationId = CustomizationId.parse("gateway-fresh-disabled")!!
    val OTHER: CustomizationId = CustomizationId.parse("gateway-reasons")!!
  }
}
