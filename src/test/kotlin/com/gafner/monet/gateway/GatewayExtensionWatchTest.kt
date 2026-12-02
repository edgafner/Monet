package com.gafner.monet.gateway

import com.gafner.monet.store.CustomizationId
import com.gafner.monet.testing.MonetLightTestCase
import com.gafner.monet.testing.TestPluginJars
import com.intellij.openapi.application.ApplicationManager
import java.nio.file.Path
import kotlin.test.assertContains

/**
 * Spec item 12: a live load's extensions are verified with public `ExtensionPoint.addChangeListener` listeners opened around the
 * install ([PlatformGateway.watchExtensionPoints]), never with the internal descriptor's extension map, and without creating any
 * extension instance.
 */
class GatewayExtensionWatchTest : MonetLightTestCase() {
  private lateinit var jars: TestPluginJars

  override fun setUp() {
    super.setUp()
    testPluginIds += ID
    jars = TestPluginJars(tmpHome.resolve("jars"))
  }

  fun testWatchSeesAnApplicationLevelLoad() {
    run {
      val jar = withConfigurable("""<applicationConfigurable instance="t.Conf" displayName="Monet watch"/>""")
      gw.watchExtensionPoints(listOf(APP_CONFIGURABLE)).use { watch ->
        assertEquals(InstallResult.Loaded, gw.installAndLoad(jar))
        assertEquals(emptyList<String>(), watch.unchanged())
      }
      assertFalse("the watch created an extension instance", confCreated())
    }
  }

  fun testWatchSeesAProjectLevelLoad() {
    run {
      assertNull(ApplicationManager.getApplication().extensionArea.getExtensionPointIfRegistered<Any>(PROJECT_CONFIGURABLE))
      val jar = withConfigurable("""<projectConfigurable instance="t.Conf" displayName="Monet watch"/>""")
      gw.watchExtensionPoints(listOf(PROJECT_CONFIGURABLE)).use { watch ->
        assertEquals(InstallResult.Loaded, gw.installAndLoad(jar))
        assertEquals(emptyList<String>(), watch.unchanged())
      }
      assertFalse("the watch created an extension instance", confCreated())
    }
  }

  fun testWatchReportsPointsTheLoadDidNotTouch() {
    run {
      val v1 = jars.customization(CID, "1")
      gw.watchExtensionPoints(listOf(APP_CONFIGURABLE)).use { watch ->
        assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
        assertEquals(listOf(APP_CONFIGURABLE), watch.unchanged())
      }
    }
  }

  fun testUnknownPointIsUnchanged() {
    gw.watchExtensionPoints(listOf(NO_SUCH_POINT)).use { watch ->
      assertContains(watch.unchanged(), NO_SUCH_POINT)
    }
  }

  fun testClosedWatchStopsListening() {
    run {
      val jar = withConfigurable("""<applicationConfigurable instance="t.Conf" displayName="Monet watch"/>""")
      val watch = gw.watchExtensionPoints(listOf(APP_CONFIGURABLE))
      watch.close()
      watch.close() // idempotent
      assertEquals(InstallResult.Loaded, gw.installAndLoad(jar))
      assertEquals(listOf(APP_CONFIGURABLE), watch.unchanged())
    }
  }

  /** A customization jar whose class `t.Conf` is a plain class that records, in `created`, whether it was ever constructed. */
  private fun withConfigurable(extension: String): Path =
    jars.jar(
      fileName = CID.jarName,
      pluginXml = TestPluginJars.pluginXml(CID, "1", """<extensions defaultExtensionNs="com.intellij">$extension</extensions>"""),
      javaSources = mapOf("t/Conf.java" to "package t; public class Conf { public static boolean created; public Conf() { created = true; } }"),
    )

  private fun confCreated(): Boolean = gw.classLoaderOf(ID)!!.loadClass("t.Conf").getField("created").getBoolean(null)

  private companion object {
    val CID: CustomizationId = CustomizationId.parse("gateway-watch")!!
    val ID: String = CID.pluginId
    const val APP_CONFIGURABLE = "com.intellij.applicationConfigurable"
    const val PROJECT_CONFIGURABLE = "com.intellij.projectConfigurable"
    const val NO_SUCH_POINT = "com.intellij.noSuchThing"
  }
}
