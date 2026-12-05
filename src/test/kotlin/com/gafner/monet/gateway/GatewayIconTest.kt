package com.gafner.monet.gateway

import com.gafner.monet.testing.MonetLightTestCase
import com.gafner.monet.testing.TestPluginJars
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.plugins.PluginXmlPathResolver
import com.intellij.ide.plugins.loadDescriptor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.util.IconLoader
import com.intellij.testFramework.LoggedErrorProcessor
import java.awt.GraphicsEnvironment

/** Whether a reflective icon reference loads in this IDE (spec "The check on Apply"), as `Platform263Gateway.iconExists` answers it. */
class GatewayIconTest : MonetLightTestCase() {
  fun testPlaceholdersExist() {
    assertTrue(gw.iconExists("AllIcons.Toolwindows.ToolWindowPalette", emptyList(), emptyList()))
    assertTrue(gw.iconExists("AllIcons.Nodes.Plugin", emptyList(), emptyList()))
  }

  fun testSiteSuffixIsNotAReference() {
    assertTrue(gw.iconExists("AllIcons.Toolwindows.ToolWindowChanges", emptyList(), emptyList()))
    assertFalse(gw.iconExists("AllIcons.Toolwindows.ToolWindowChanges@20x20", emptyList(), emptyList()))
  }

  fun testUnknownIconDoesNotExist() {
    assertFalse(gw.iconExists("AllIcons.Nope.Nope", emptyList(), emptyList()))
    assertFalse(gw.iconExists("AllIcons.Nodes.Nope", emptyList(), emptyList()))
  }

  /** The skill's example of an icon class outside AllIcons, written with its full class name. */
  fun testGitIconLoadsWithItsPlugin() {
    assertTrue(gw.iconExists("com.intellij.vcs.git.icons.GitIcons.Worktree", listOf("Git4Idea"), emptyList()))
  }

  /**
   * A light test puts the bundled plugins' jars on the core class path, so none of them can show the lookup going through the
   * declared plugin's own class loader. A plugin loaded from a jar outside the class path, as in the real IDE, can.
   */
  fun testPluginIconNeedsItsDeclaration() {
    loadProbePlugin()
    assertFalse(gw.iconExists(PROBE_ICON, emptyList(), emptyList()))
    assertTrue(gw.iconExists(PROBE_ICON, listOf(PROBE_ID), emptyList()))
  }

  /**
   * The platform logs a WARN with a stack trace for every class loader that lacks the icon class. A plugin icon found through
   * its declared plugin (with the platform, which every descriptor declares) must not leave one in idea.log.
   */
  fun testDeclaredPluginIconLogsNoWarning() {
    loadProbePlugin()
    val warnings = mutableListOf<String>()
    var exists = false
    LoggedErrorProcessor.executeWith<Throwable>(object : LoggedErrorProcessor() {
      override fun processWarn(category: String, message: String, t: Throwable?): Boolean {
        warnings += message
        return super.processWarn(category, message, t)
      }
    }) {
      exists = gw.iconExists(PROBE_ICON, listOf("com.intellij.modules.platform", PROBE_ID), emptyList())
    }
    assertTrue(exists)
    assertEquals(emptyList<String>(), warnings.filter { "ProbeIcons" in it })
  }

  /**
   * A declared plugin's class loader does not see another declared plugin's classes, so asking the first one for the second
   * one's icon would log a WARN although the icon exists.
   */
  fun testIconOfTheSecondDeclaredPluginLogsNoWarning() {
    loadProbePlugin(PROBE2_ID, "monet-probe2-icons.jar", "Probe2Icons")
    loadProbePlugin()
    val warnings = mutableListOf<String>()
    var exists = false
    LoggedErrorProcessor.executeWith<Throwable>(object : LoggedErrorProcessor() {
      override fun processWarn(category: String, message: String, t: Throwable?): Boolean {
        warnings += message
        return super.processWarn(category, message, t)
      }
    }) {
      exists = gw.iconExists(PROBE_ICON, listOf(PROBE2_ID, PROBE_ID), emptyList())
    }
    assertTrue(exists)
    assertEquals(emptyList<String>(), warnings.filter { "ProbeIcons" in it })
  }

  /** A declared module is resolved as the compile step resolves it; in a light test its loader is the core one, which has the class. */
  fun testIconFoundWithADeclaredModule() {
    assertTrue(gw.iconExists("com.intellij.vcs.git.icons.GitIcons.Worktree", emptyList(), listOf("intellij.platform.jewel.ui")))
    assertFalse(gw.iconExists("com.intellij.vcs.git.icons.GitIcons.Nope", emptyList(), listOf("intellij.platform.jewel.ui")))
  }

  /**
   * Apply accepts `icons/x.svg` and `/icons/x.svg` for a packed `resources/icons/x.svg` (ApplyPipeline.context): this pins that
   * the platform loads both forms from a plugin's own jar, and nothing for a file the jar lacks.
   */
  fun testPlatformLoadsAPluginPathWithOrWithoutTheLeadingSlash() {
    val loader = loadProbePlugin(resources = mapOf("icons/probe.svg" to SVG))
    // The platform strips the leading / before it asks the plugin's class loader, so both forms name the jar entry.
    assertNotNull(loader.getResource("icons/probe.svg"))
    // A headless IDE (CI) loads no icons at all: every path gives a 1x1 stand-in, so drawing proves something only with a
    // display, as in the local gate. findIcon answers a path with a lazy icon even for a missing file: only drawing it shows
    // whether the file loads.
    if (GraphicsEnvironment.isHeadless()) return
    fun draws(path: String) = IconLoader.findIcon(path, loader)?.let { IconLoader.toImage(it, null) } != null
    assertTrue(draws("/icons/probe.svg"))
    assertTrue(draws("icons/probe.svg"))
    assertFalse(draws("/icons/none.svg"))
  }

  fun testPathIsNotAskedHere() {
    assertFalse(gw.iconExists("/icons/x.svg", emptyList(), emptyList()))
    assertFalse(gw.iconExists("", emptyList(), emptyList()))
  }

  private fun loadProbePlugin(
    id: String = PROBE_ID,
    jarName: String = "monet-probe-icons.jar",
    iconClass: String = "ProbeIcons",
    resources: Map<String, String> = emptyMap(),
  ): ClassLoader {
    // monet-*.jar: tearDown deletes the installed copy from the plugins folder; testPluginIds makes it unload the plugin.
    val jar = TestPluginJars(tmpHome.resolve("jars")).jar(
      jarName,
      """
        <idea-plugin>
          <id>$id</id>
          <name>$iconClass</name>
          <version>1</version>
          <vendor>Monet</vendor>
          <idea-version since-build="263" until-build="263.*"/>
          <dependencies><plugin id="com.intellij.modules.platform"/></dependencies>
        </idea-plugin>
      """.trimIndent(),
      mapOf(
        "com/example/probe/$iconClass.java" to
          "package com.example.probe; public final class $iconClass { public static final javax.swing.Icon Probe = " +
          "new javax.swing.ImageIcon(new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB)); }",
      ),
      resources,
    )
    val descriptor = loadDescriptor(jar, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)!!
    testPluginIds += id
    var loaded = false
    ApplicationManager.getApplication().invokeAndWait { loaded = PluginInstaller.installAndLoadDynamicPlugin(jar, descriptor) }
    assertTrue("the probe plugin $id loads", loaded && PluginManagerCore.isLoaded(PluginId.getId(id)))
    return PluginManagerCore.getPlugin(PluginId.getId(id))!!.pluginClassLoader!!
  }

  private companion object {
    const val PROBE_ID = "com.example.probe"
    const val PROBE_ICON = "com.example.probe.ProbeIcons.Probe"
    const val PROBE2_ID = "com.example.probe2"
    const val SVG = """<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16"><rect width="16" height="16"/></svg>"""
  }
}
