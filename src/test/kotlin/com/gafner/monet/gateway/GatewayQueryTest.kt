package com.gafner.monet.gateway

import com.gafner.monet.engine.CustomizationLogTap
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.testing.MonetLightTestCase
import com.gafner.monet.testing.TestPluginJars
import com.intellij.ide.plugins.DisabledPluginsState
import com.intellij.ide.plugins.InstalledPluginsState
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.plugins.PluginXmlPathResolver
import com.intellij.ide.plugins.loadDescriptor
import com.intellij.ide.startup.StartupActionScriptManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.updateSettings.impl.PluginUpdateSourceService
import com.intellij.openapi.updateSettings.impl.UpdateSettings
import com.intellij.openapi.util.registry.Registry
import com.intellij.platform.buildData.productInfo.ProductInfoLayoutItemKind
import com.intellij.platform.ide.productInfo.IdeProductInfo
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.logging.Level
import java.util.logging.LogRecord
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * What the gateway reads from the running IDE (spec §6.2, §6.3 pre-flight, §6.5, §9): the pre-flight, the declared-only compile
 * classpath, extension points, attributed errors, the update source, and the plugins, modules and ids the IDE has.
 */
class GatewayQueryTest : MonetLightTestCase() {
  private lateinit var jars: TestPluginJars
  private lateinit var v1: Path
  private lateinit var v2: Path
  private lateinit var v9: Path
  private lateinit var other: Path

  override fun setUp() {
    super.setUp()
    testPluginIds += listOf(ID, OTHER)
    jars = TestPluginJars(tmpHome.resolve("jars"))
    v1 = jars.customization(CID, "1", extraXml = """<actions><group id="$GROUP_ID" text="Monet query test"/></actions>""")
    v2 = jars.customization(CID, "2", extraXml = """<actions><group id="$GROUP_ID" text="Monet query test 2"/></actions>""")
    v9 = jars.customization(CID, "9")
    other = jars.customization(OTHER_CID, "1")
  }

  fun testPreflightClearForPlainPlugin() {
    run { assertEquals(Preflight.Clear, gw.preflight(v1, null)) }
  }

  fun testPreflightRestartWhenAnotherPluginWouldChange() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(other))
      DisabledPluginsState.setEnabledState(setOf(PluginId.getId(OTHER)), false) // loaded but disabled on disk
      val p = gw.preflight(v1, null) as Preflight.RestartNeeded
      assertTrue(p.toString(), OTHER in p.otherPlugins)
    }
  }

  /** The path Task 14 takes: v1 loaded, v2 (same id, same jar name, same group id) replacing it. */
  fun testPreflightClearForReplace() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      assertEquals(Preflight.Clear, gw.preflight(v2, ID))
      // Its id is loaded, so the caller must say it replaces it.
      assertFailsWith<IllegalArgumentException> { gw.preflight(v2, null) }
    }
  }

  /** Control for the replace path: our own id leaving and coming back is not "another plugin", but a disabled OTHER is. */
  fun testReplacePreflightStillNamesAnotherPluginThatWouldChange() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      assertEquals(InstallResult.Loaded, gw.installAndLoad(other))
      DisabledPluginsState.setEnabledState(setOf(PluginId.getId(OTHER)), false) // loaded but disabled on disk
      val p = gw.preflight(v2, ID) as Preflight.RestartNeeded
      assertEquals(p.toString(), listOf(OTHER), p.otherPlugins)
    }
  }

  fun testPreflightRestartWhenWeStagedSomething() {
    run {
      gw.stageForRestart(v9, null)
      assertIs<Preflight.RestartNeeded>(gw.preflight(v1, null))
    }
  }

  /**
   * Spec item #7, accepted trade-off: another plugin's pending startup command (not Monet's) no longer blocks a live apply,
   * because the gateway no longer reads the IDE's internal startup action script.
   */
  fun testAnotherPluginsStagedInstallDoesNotBlock() {
    run {
      val otherDescriptor = loadDescriptor(other, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)!!
      PluginInstaller.installAfterRestart(otherDescriptor, other, null, false) // not through our gateway
      assertTrue(gw.stagedByUs().isEmpty())
      assertEquals(Preflight.Clear, gw.preflight(v1, null))
    }
  }

  fun testPreflightRestartWhenAnEarlierInstanceStaged() {
    run {
      val earlier = Platform263Gateway(pendingRestart = { listOf(OTHER) })
      assertTrue(earlier.stagedByUs().isEmpty())
      val p = earlier.preflight(v1, null) as Preflight.RestartNeeded
      assertEquals(p.toString(), listOf(OTHER), p.otherPlugins)
    }
  }

  fun testPreflightClearOnceThePendingMarkIsGone() {
    run {
      val marks = mutableListOf(OTHER)
      val live = Platform263Gateway(pendingRestart = { marks.toList() })
      assertIs<Preflight.RestartNeeded>(live.preflight(v1, null))
      marks.clear()
      assertEquals(Preflight.Clear, live.preflight(v1, null))
    }
  }

  /** Disable and remove take back an install staged for the next restart; another plugin's command stays. */
  fun testUnstageRemovesOnlyThatCustomizationsInstall() {
    run {
      val script = PathManager.getStartupScriptDir().resolve(StartupActionScriptManager.ACTION_SCRIPT_FILE)
      gw.stageForRestart(v2, ID)
      val otherDescriptor = loadDescriptor(other, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)!!
      PluginInstaller.installAfterRestart(otherDescriptor, other, null, false) // not through our gateway
      val ours = v2.fileName.toString()
      val before = StartupActionScriptManager.loadActionScript(script)
      assertTrue(before.toString(), before.any { ours in it.toString() })
      assertTrue(gw.unstage(ID))
      val after = StartupActionScriptManager.loadActionScript(script)
      assertFalse(after.toString(), after.any { ours in it.toString() })
      assertEquals(after.toString(), before.filterNot { ours in it.toString() }.map { it.toString() }, after.map { it.toString() })
      assertTrue(after.toString(), after.any { other.fileName.toString() in it.toString() })
      assertTrue(gw.stagedByUs().isEmpty())
      assertFalse(gw.unstage(ID))
    }
  }

  /**
   * Final review I1b: the platform's `saveActionScript` deletes the file it fails to write. Writing the real script through it
   * dropped every other plugin's pending install when the script could not be opened for writing (here: made read-only). The
   * gateway writes a new file beside it and moves it over, so the unstage succeeds and the other install stays.
   */
  fun testUnstageOfAReadOnlyScriptKeepsTheOtherInstalls() {
    run {
      val script = PathManager.getStartupScriptDir().resolve(StartupActionScriptManager.ACTION_SCRIPT_FILE)
      gw.stageForRestart(v2, ID)
      val otherDescriptor = loadDescriptor(other, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)!!
      PluginInstaller.installAfterRestart(otherDescriptor, other, null, false)
      Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("r--------"))
      assertTrue(gw.unstage(ID))
      val after = StartupActionScriptManager.loadActionScript(script)
      assertTrue(after.toString(), after.any { other.fileName.toString() in it.toString() })
      assertFalse(after.toString(), after.any { v2.fileName.toString() in it.toString() })
    }
  }

  /** Final review I1b: a write that cannot happen at all (a read-only folder) throws and leaves the script as it was. */
  fun testFailedUnstageLeavesTheScriptUnchanged() {
    run {
      val script = PathManager.getStartupScriptDir().resolve(StartupActionScriptManager.ACTION_SCRIPT_FILE)
      gw.stageForRestart(v2, ID)
      val otherDescriptor = loadDescriptor(other, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)!!
      PluginInstaller.installAfterRestart(otherDescriptor, other, null, false)
      val before = Files.readAllBytes(script)
      val dir = script.parent
      val dirPermissions = Files.getPosixFilePermissions(dir)
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"))
      try {
        assertFailsWith<IOException> { gw.unstage(ID) }
      }
      finally {
        Files.setPosixFilePermissions(dir, dirPermissions)
      }
      assertTrue(before.contentEquals(Files.readAllBytes(script)))
      Files.list(dir).use { files -> assertTrue(files.noneMatch { it.fileName.toString().endsWith(".tmp") }) }
    }
  }

  /**
   * Final review I2: the settling read waits for the IDE's log path through a marker of its own; when the marker arrives (the
   * platform's logger) it answers at once instead of polling for its whole second.
   */
  fun testSettledErrorsOfAnswersQuicklyAndReadsThePool() {
    run {
      val started = System.nanoTime()
      assertTrue(gw.settledErrorsOf(ID, Instant.now()).isEmpty())
      val millis = (System.nanoTime() - started) / 1_000_000
      assertTrue("took $millis ms: the log marker never arrived, so it polled", millis < 900)
    }
  }

  fun testPreflightRestartWhenIdeFlagSet() {
    run {
      InstalledPluginsState.getInstance().isRestartRequired = true
      assertIs<Preflight.RestartNeeded>(gw.preflight(v1, null))
    }
  }

  fun testClasspathHasCoreAndDeclaredModuleOnly() {
    val cp = gw.compileClasspath(listOf("com.intellij.modules.platform"), listOf("intellij.platform.jewel.ui"))
    assertTrue(cp.unresolved.toString(), cp.unresolved.isEmpty())
    assertTrue(cp.jars.toString(), cp.jars.any { it.toString().contains("jewel") })
    assertFalse(cp.jars.toString(), cp.jars.any { it.fileName.toString().contains("searchEverywhere") })
    // The core jars are there (util.jar is on the IDE's boot class path), and every jar exists.
    assertTrue(cp.jars.toString(), cp.jars.any { it.fileName.toString() == "util.jar" })
    assertTrue(cp.jars.all { it.toFile().isFile })
    // The Compose UI plugin is on in the test IDE, its modules are available, and the branch is the one we build for.
    assertTrue(gw.composeEnabled())
    assertTrue("intellij.platform.jewel.ui" in gw.availableModuleNames())
    assertEquals("263", gw.ideBranch())
  }

  /** Our own `product-info.json` parser reads the same layout as the IDE's internal one (test code may use the internal API). */
  fun testBundledLayoutMatchesTheIdesOwnReading() {
    val info = IdeProductInfo.getInstance().currentProductInfo
    val home = Path.of(PathManager.getHomePath())
    val core = info.launch.firstOrNull()?.bootClassPathJarNames.orEmpty().map { home.resolve("lib").resolve(it) }
    val plugins = HashMap<String, List<Path>>()
    val modules = HashMap<String, List<Path>>()
    for (item in info.layout) {
      if (item.classPath.isEmpty()) continue
      val paths = item.classPath.map { home.resolve(it) }
      when (item.kind) {
        ProductInfoLayoutItemKind.plugin -> plugins[item.name] = paths
        ProductInfoLayoutItemKind.moduleV2, ProductInfoLayoutItemKind.productModuleV2 -> modules[item.name] = paths
        ProductInfoLayoutItemKind.pluginAlias -> {}
      }
    }
    val ours = BundledLayout.read()
    assertTrue(ours.coreJars.isNotEmpty())
    assertEquals(core, ours.coreJars)
    assertEquals(plugins, ours.pluginJars)
    assertEquals(modules, ours.moduleJars)
  }

  /** A customization may not depend on Monet (DescriptorRules refuses it); the classpath never carries Monet's jars either. */
  fun testClasspathNeverHasMonetItself() {
    val cp = gw.compileClasspath(listOf("com.gafner.monet"), emptyList())
    assertEquals(listOf("com.gafner.monet"), cp.unresolved)
    val ours = ourPluginPath().toAbsolutePath().normalize()
    assertFalse(cp.jars.toString(), cp.jars.any { it.toAbsolutePath().normalize().startsWith(ours) })
  }

  fun testUnknownModuleIsUnresolved() {
    assertEquals(listOf("no.such.module"), gw.compileClasspath(emptyList(), listOf("no.such.module")).unresolved)
  }

  fun testExtensionPointDynamicFlag() {
    val ep = gw.extensionPoint("com.intellij.toolWindow")!!
    assertTrue(ep.dynamic)
    assertNull(gw.extensionPoint("com.intellij.noSuchThing"))
    // A project-level one (area IDEA_PROJECT) is found too.
    assertTrue(gw.extensionPoint("com.intellij.projectViewNodeDecorator")!!.dynamic)
    // The non-dynamic one Task 8 found in 263.8311.100.
    assertFalse(gw.extensionPoint("com.intellij.projectIndexesWarmupSupport")!!.dynamic)
  }

  /** Spec item #9: a SEVERE record whose throwable the IDE attributes to the customization reaches the gateway through the tap. */
  fun testErrorsAttributedToPlugin() {
    run {
      val tap = CustomizationLogTap().also { it.install() }
      val gw = Platform263Gateway(errors = tap)
      try {
        assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
        val t = gw.classLoaderOf(ID)!!.loadClass("t.V").getMethod("boom").invoke(null) as Throwable // its top frame is in t.V
        assertEquals("t.V", t.stackTrace.first().className)
        java.util.logging.Logger.getLogger("").log(LogRecord(Level.SEVERE, "boom").apply { thrown = t })
        val errors = gw.errorsOf(ID, Instant.EPOCH)
        assertEquals(errors.toString(), 1, errors.size)
        assertTrue(errors.single().stack, errors.single().stack.contains("boom from t.V"))
        assertTrue(gw.errorsOf(OTHER, Instant.EPOCH).isEmpty())
        assertTrue(gw.errorsOf(ID, Instant.now().plusSeconds(60)).isEmpty())
      }
      finally {
        tap.uninstall()
      }
    }
  }

  fun testUpdateSourceIsSkippedWhenFeatureOff() {
    // Switched off explicitly: in 263.8311.100 the registry flag is on by default (the light test IDE reports the feature on).
    Registry.get(UPDATE_SOURCE_FEATURE).setValue(false, testRootDisposable)
    assertFalse(gw.assignUpdateSource(ID))
    assertNull(updateSourceOf(ID))
  }

  fun testUpdateSourceIsStoredWhenFeatureOn() {
    run {
      Registry.get(UPDATE_SOURCE_FEATURE).setValue(true, testRootDisposable)
      try {
        assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
        assertTrue(gw.assignUpdateSource(ID))
        assertNotNull(updateSourceOf(ID))
      }
      finally {
        // Erased while the feature is still on (the service ignores the call when it is off).
        PluginUpdateSourceService.getInstance().erasePluginUpdateSourceId(PluginId.getId(ID))
      }
    }
  }

  /** Our own plugin's update source is the dorka repository the user configured (a mirror's path), not the made-up host. */
  fun testOwnSourceIsTheConfiguredRepository() {
    Registry.get(UPDATE_SOURCE_FEATURE).setValue(true, testRootDisposable)
    val hosts = UpdateSettings.getInstance().storedPluginHosts
    hosts += CONFIGURED_REPOSITORY
    try {
      assertTrue(gw.assignUpdateSource(OWN))
      assertEquals("https://example.test/m/plugins/monet/updatePlugins.xml", updateSourceOf(OWN)) // the IDE trims the query
    }
    finally {
      hosts -= CONFIGURED_REPOSITORY
      // Erased while the feature is still on (the service ignores the call when it is off).
      PluginUpdateSourceService.getInstance().erasePluginUpdateSourceId(PluginId.getId(OWN))
    }
  }

  fun testOwnSourceFallsBackToDorkag() {
    Registry.get(UPDATE_SOURCE_FEATURE).setValue(true, testRootDisposable)
    try {
      assertTrue(gw.assignUpdateSource(OWN))
      assertEquals("https://dorkag.com/plugins/monet/updatePlugins.xml", updateSourceOf(OWN))
    }
    finally {
      PluginUpdateSourceService.getInstance().erasePluginUpdateSourceId(PluginId.getId(OWN))
    }
  }

  /** A customization keeps the made-up host even when the user configured Monet's repository. */
  fun testCustomizationSourceStaysTheInvalidHost() {
    run {
      Registry.get(UPDATE_SOURCE_FEATURE).setValue(true, testRootDisposable)
      val hosts = UpdateSettings.getInstance().storedPluginHosts
      hosts += CONFIGURED_REPOSITORY
      try {
        assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
        assertTrue(gw.assignUpdateSource(ID))
        assertEquals("updates.monet.invalid", updateSourceOf(ID))
      }
      finally {
        hosts -= CONFIGURED_REPOSITORY
        PluginUpdateSourceService.getInstance().erasePluginUpdateSourceId(PluginId.getId(ID))
      }
    }
  }

  fun testAvailablePluginsExcludeDisabled() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(other))
      assertTrue(OTHER in gw.availablePluginIds()) // control: loaded and enabled
      DisabledPluginsState.setEnabledState(setOf(PluginId.getId(OTHER)), false)
      // Still loaded (the brief's `gw.loaded(OTHER)` is null here by design: it reports enabled AND loaded only).
      assertTrue(PluginManagerCore.isLoaded(PluginId.getId(OTHER)))
      assertNull(gw.loaded(OTHER))
      assertFalse(OTHER in gw.availablePluginIds()) // still loaded, disabled on disk; tearDown uninstalls
    }
  }

  fun testIdeActionIdCollides() {
    assertEquals(listOf("EditorCopy"), gw.collidingIds(listOf("EditorCopy"), emptyList(), null))
    assertEquals(listOf("EditorCopy"), gw.collidingIds(listOf("EditorCopy"), emptyList(), ID))
  }

  fun testFreshIdsDoNotCollide() {
    assertEquals(emptyList<String>(), gw.collidingIds(listOf("monet.no.such.action"), listOf("monet.no.such.toolWindow"), null))
  }

  fun testIdeToolWindowIdCollides() {
    assertEquals(listOf("Project"), gw.collidingIds(emptyList(), listOf("Project"), null))
  }

  fun testOwnActionIdDoesNotCollideWhenReplacing() {
    run {
      assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
      assertEquals(emptyList<String>(), gw.collidingIds(listOf(GROUP_ID), emptyList(), ID))
      // Control: the id is registered, so for anyone else it collides.
      assertEquals(listOf(GROUP_ID), gw.collidingIds(listOf(GROUP_ID), emptyList(), null))
      assertEquals(listOf(GROUP_ID), gw.collidingIds(listOf(GROUP_ID), emptyList(), OTHER))
    }
  }

  private fun updateSourceOf(pluginId: String): String? =
    PluginUpdateSourceService.getInstance().getPluginUpdateSourceId(PluginId.getId(pluginId))?.presentableName

  private companion object {
    val CID: CustomizationId = CustomizationId.parse("gateway-query")!!
    val ID: String = CID.pluginId
    val OTHER_CID: CustomizationId = CustomizationId.parse("gateway-query-other")!!
    val OTHER: String = OTHER_CID.pluginId
    val GROUP_ID: String = "monet.test.group.${CID.hash12}"
    const val OWN = "com.gafner.monet"
    const val CONFIGURED_REPOSITORY = "https://example.test/m/plugins/monet/updatePlugins.xml?channel=eap"
    const val UPDATE_SOURCE_FEATURE = "platform.enable.plugin.update.source.feature"
  }
}
