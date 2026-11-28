package com.gafner.monet.engine

import com.gafner.monet.descriptor.DescriptorContext
import com.gafner.monet.descriptor.DescriptorResult
import com.gafner.monet.descriptor.DescriptorRules
import com.gafner.monet.snapshot.Snapshot
import com.gafner.monet.snapshot.SnapshotCopier
import com.gafner.monet.snapshot.SnapshotResult
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.testing.MonetLightTestCase
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertIs

/**
 * The packager (spec §6.1): one jar per customization, `monet-<hash12>.jar`, holding the rewritten descriptor, exactly the files
 * the compiler produced and the snapshot's `resources/` (relative to `resources/`), read back with the IDE's own loader before it
 * is handed over.
 */
class PluginPackagerTest : MonetLightTestCase() {
  private lateinit var packager: PluginPackager
  private lateinit var classes: Path
  private lateinit var outDir: Path

  override fun setUp() {
    super.setUp()
    packager = PluginPackager(gw)
    outDir = tmpHome.resolve("out")
    classes = tmpHome.resolve("classes").also { dir ->
      for (rel in CLASS_FILES) dir.resolve(rel).also { it.parent.createDirectories() }.writeBytes(byteArrayOf(0xCA.toByte(), 0xFE.toByte()))
    }
  }

  fun testJarHasDescriptorClassesAndAllowedResourcesOnly() {
    run {
      val descriptor = descriptor()
      val jar = assertIs<PackResult.Ok>(packager.pack(CID, descriptor, classes, snapshot(), outDir)).jar
      val names = entries(jar)
      assertEquals(setOf("META-INF/plugin.xml") + CLASS_FILES + setOf("icons/hello.svg", "messages/Hello.properties"), names.toSet())
      assertEquals("no duplicate entries", names.size, names.toSet().size)
      assertEquals(descriptor.xml, ZipFile(jar.toFile()).use { z -> z.getInputStream(z.getEntry("META-INF/plugin.xml")).readAllBytes().decodeToString() })
      // Only the jar is left in the output folder: no temporary file.
      assertEquals(listOf(jar), outDir.listDirectoryEntries())
    }
  }

  fun testReadBackIdMustMatch() {
    run {
      val descriptor = descriptor()
      val tampered = descriptor.copy(xml = descriptor.xml.replace(CID.pluginId, OTHER.pluginId))
      assertTrue(tampered.xml.contains(OTHER.pluginId))
      val mismatch = assertIs<PackResult.Mismatch>(packager.pack(CID, tampered, classes, snapshot(), outDir))
      assertContains(mismatch.reason, "id")
      assertFalse(outDir.resolve(CID.jarName).exists())
      assertTrue("a temporary file was left: ${outDir.listDirectoryEntries()}", outDir.listDirectoryEntries().isEmpty())
    }
  }

  fun testNoDuplicateEntries() {
    // The copier refuses `.class` under resources/, so this snapshot is built by hand: a resource whose jar path is a class path.
    val dir = tmpHome.resolve("hand-snapshot")
    dir.resolve("resources/t/Hello.class").also { it.parent.createDirectories() }.writeBytes(byteArrayOf(1, 2, 3))
    val snapshot = Snapshot(CID, dir, "0".repeat(64), listOf("resources/t/Hello.class"))
    val descriptor = DescriptorResult.Ok(
      xml = TestXml.forId(CID), name = "Packager test", declaredPlugins = listOf("com.intellij.modules.platform"),
      declaredModules = emptyList(), extensions = emptyList(), listeners = emptyList(), toolWindowIds = emptyList(), actionIds = emptyList(),
    )
    val mismatch = assertIs<PackResult.Mismatch>(packager.pack(CID, descriptor, classes, snapshot, outDir))
    assertContains(mismatch.reason, "duplicate")
    assertContains(mismatch.reason, "t/Hello.class")
    assertFalse(outDir.resolve(CID.jarName).exists())
  }

  fun testJarNameIsStable() {
    run {
      val first = assertIs<PackResult.Ok>(packager.pack(CID, descriptor(), classes, snapshot(), outDir)).jar
      assertEquals(CID.jarName, first.name)
      assertEquals(outDir.resolve(CID.jarName), first)
      // Packing again replaces the jar under the same name.
      val second = assertIs<PackResult.Ok>(packager.pack(CID, descriptor(), classes, snapshot("again"), outDir)).jar
      assertEquals(first, second)
      assertEquals(listOf(second), outDir.listDirectoryEntries())
    }
  }

  private fun descriptor(): DescriptorResult.Ok {
    val ctx = DescriptorContext(CID, 1, gw.ideBranch(), gw.availablePluginIds(), gw.availableModuleNames(), gw.composeEnabled())
    return assertIs<DescriptorResult.Ok>(DescriptorRules.apply(RAW_XML, ctx))
  }

  /** A real snapshot (through the copier) of a source folder with a descriptor, a source file and two allowed resources. */
  private suspend fun snapshot(tag: String = "first"): Snapshot {
    val source = tmpHome.resolve("source-$tag")
    source.resolve("plugin.xml").also { it.parent.createDirectories() }.writeText(RAW_XML)
    source.resolve("src/Hello.kt").also { it.parent.createDirectories() }.writeText("package t\nclass Hello\n")
    source.resolve("resources/icons/hello.svg").also { it.parent.createDirectories() }.writeText("<svg xmlns=\"http://www.w3.org/2000/svg\"/>")
    source.resolve("resources/messages/Hello.properties").also { it.parent.createDirectories() }.writeText("hello=Hello\n")
    return assertIs<SnapshotResult.Ok>(SnapshotCopier().copy(source, tmpHome.resolve("snapshot-$tag"), CID)).snapshot
  }

  private fun entries(jar: Path): List<String> = ZipFile(jar.toFile()).use { z -> z.entries().asSequence().map { it.name }.toList() }

  private object TestXml {
    fun forId(id: CustomizationId): String = """
      <idea-plugin>
        <id>${id.pluginId}</id>
        <name>Customization: Packager test</name>
        <version>1</version>
        <vendor>Monet</vendor>
        <idea-version since-build="263" until-build="263.*"/>
        <dependencies><plugin id="com.intellij.modules.platform"/></dependencies>
      </idea-plugin>
    """.trimIndent()
  }

  private companion object {
    val CID: CustomizationId = CustomizationId.parse("packager-test")!!
    val OTHER: CustomizationId = CustomizationId.parse("packager-other")!!
    val CLASS_FILES: List<String> = listOf("META-INF/main.kotlin_module", "t/Hello.class", "t/Hello\$Inner.class")
    const val RAW_XML: String = """<idea-plugin>
  <name>Packager test</name>
  <extensions defaultExtensionNs="com.intellij">
    <notificationGroup id="monet.packager.test" displayType="BALLOON"/>
  </extensions>
</idea-plugin>"""
  }
}
