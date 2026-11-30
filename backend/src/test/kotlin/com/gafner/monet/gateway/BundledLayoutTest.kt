package com.gafner.monet.gateway

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BundledLayoutTest {
  private fun home(): Path = Files.createTempDirectory("monet-home")

  @Test
  fun testParsesCoreJarsFromTheFirstLaunch() {
    val home = home()
    val layout = BundledLayout.parse(
      """{"launch":[{"bootClassPathJarNames":["a.jar","b.jar"]},{"bootClassPathJarNames":["z.jar"]}],"layout":[]}""",
      home,
    )
    assertEquals(listOf(home.resolve("lib/a.jar"), home.resolve("lib/b.jar")), layout.coreJars)
  }

  @Test
  fun testParsesPluginAndModuleLayout() {
    val home = home()
    val layout = BundledLayout.parse(
      """
      {"launch":[],"layout":[
        {"name":"com.x","kind":"plugin","classPath":["plugins/x/lib/x.jar"]},
        {"name":"intellij.y","kind":"moduleV2","classPath":["lib/modules/y.jar"]},
        {"name":"intellij.z","kind":"productModuleV2","classPath":["lib/modules/z.jar"]},
        {"name":"com.alias","kind":"pluginAlias","classPath":["lib/alias.jar"]},
        {"name":"com.future","kind":"futureKind","classPath":["lib/future.jar"]},
        {"name":"com.empty","kind":"plugin","classPath":[]}
      ]}
      """.trimIndent(),
      home,
    )
    assertEquals(mapOf("com.x" to listOf(home.resolve("plugins/x/lib/x.jar"))), layout.pluginJars)
    assertEquals(setOf("intellij.y", "intellij.z"), layout.moduleJars.keys)
    assertEquals(listOf(home.resolve("lib/modules/y.jar")), layout.moduleJars["intellij.y"])
  }

  @Test
  fun testIgnoresUnknownFields() {
    val home = home()
    val layout = BundledLayout.parse(
      """
      {"name":"IntelliJ IDEA","buildNumber":"263.1","launch":[{"os":"macOS","bootClassPathJarNames":["a.jar"],"extra":1}],
       "layout":[{"name":"com.x","kind":"plugin","classPath":["p.jar"],"futureField":{"a":[1]}}],"somethingNew":true}
      """.trimIndent(),
      home,
    )
    assertEquals(listOf(home.resolve("lib/a.jar")), layout.coreJars)
    assertEquals(listOf(home.resolve("p.jar")), layout.pluginJars["com.x"])
  }

  @Test
  fun testFindsProductInfoAtHomeOrUnderResources() {
    val atHome = home().also { it.resolve("product-info.json").writeText("{}") }
    assertEquals(atHome.resolve("product-info.json"), BundledLayout.productInfoFile(atHome))

    val mac = home().also { it.resolve("Resources").createDirectories(); it.resolve("Resources/product-info.json").writeText("{}") }
    assertEquals(mac.resolve("Resources/product-info.json"), BundledLayout.productInfoFile(mac))

    assertNull(BundledLayout.productInfoFile(home()))
  }

  @Test
  fun testReadFailsClearlyWithoutProductInfo() {
    val e = assertFailsWith<IllegalStateException> { BundledLayout.read(home()) }
    assertTrue(e.message.orEmpty().contains("product-info.json"), e.message)
  }
}
