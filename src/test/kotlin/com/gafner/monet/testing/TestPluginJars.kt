package com.gafner.monet.testing

import com.gafner.monet.store.CustomizationId
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo
import kotlin.io.path.writeText
import kotlin.streams.toList

/**
 * Builds customization plugin jars for light tests: `monet-<hash12>.jar` with a given `META-INF/plugin.xml` and optional Java
 * classes, compiled in-process with the test JDK's `javac` (`javax.tools`). Every jar goes into its own new folder under [root],
 * so several versions of one customization can carry the same file name, as they do in the IDE's plugins folder.
 */
class TestPluginJars(private val root: Path) {
  private var counter = 0

  /**
   * A jar for [id] at [version] whose class `t.V` has `public static String v()` returning [v] and
   * `public static RuntimeException boom()` (an exception whose top frame is in `t.V`), with the platform dependency and a
   * `notificationGroup` extension. [extraXml] goes inside `<idea-plugin>` after them.
   */
  fun customization(id: CustomizationId, version: String, v: String = version, extraXml: String = ""): Path =
    jar(
      fileName = id.jarName,
      pluginXml = pluginXml(id, version, extraXml),
      javaSources = mapOf(
        "t/V.java" to "package t; public class V { public static String v() { return \"$v\"; } " +
          "public static RuntimeException boom() { return new RuntimeException(\"boom from t.V\"); } }",
      ),
    )

  /** A jar with the given descriptor and Java sources (relative path → source text). */
  fun jar(fileName: String, pluginXml: String, javaSources: Map<String, String> = emptyMap(), resources: Map<String, String> = emptyMap()): Path {
    val dir = root.resolve("jar-${counter++}").createDirectories()
    val classes = compile(dir.resolve("src"), dir.resolve("classes"), javaSources)
    val jar = dir.resolve(fileName)
    JarOutputStream(jar.outputStream()).use { out ->
      out.putNextEntry(JarEntry("META-INF/plugin.xml"))
      out.write(pluginXml.toByteArray(Charsets.UTF_8))
      out.closeEntry()
      if (classes != null) {
        val files = Files.walk(classes).use { s -> s.filter { it.isRegularFile() }.sorted().toList() }
        for (file in files) {
          out.putNextEntry(JarEntry(file.relativeTo(classes).joinToString("/")))
          out.write(file.readBytes())
          out.closeEntry()
        }
      }
      for ((name, text) in resources) {
        out.putNextEntry(JarEntry(name))
        out.write(text.toByteArray(Charsets.UTF_8))
        out.closeEntry()
      }
    }
    return jar
  }

  private fun compile(srcDir: Path, outDir: Path, sources: Map<String, String>): Path? {
    if (sources.isEmpty()) return null
    val files = sources.map { (rel, text) ->
      srcDir.resolve(rel).also { it.parent.createDirectories(); it.writeText(text) }
    }
    outDir.createDirectories()
    val javac = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "the test JDK has no javac (javax.tools)" }
    val log = StringWriter()
    val ok = javac.getStandardFileManager(null, null, Charsets.UTF_8).use { fm ->
      javac.getTask(log, fm, null, listOf("--release", "21", "-d", outDir.toString()), null,
                    fm.getJavaFileObjectsFromPaths(files)).call()
    }
    check(ok) { "javac failed:\n$log" }
    return outDir
  }

  companion object {
    fun pluginXml(id: CustomizationId, version: String, extraXml: String = ""): String = """
      <idea-plugin>
        <id>${id.pluginId}</id>
        <name>Customization: test ${id.value}</name>
        <version>$version</version>
        <vendor>Monet</vendor>
        <idea-version since-build="263" until-build="263.*"/>
        <dependencies><plugin id="com.intellij.modules.platform"/></dependencies>
        <extensions defaultExtensionNs="com.intellij">
          <notificationGroup id="monet.test.${id.hash12}" displayType="BALLOON"/>
        </extensions>
        $extraXml
      </idea-plugin>
    """.trimIndent()
  }
}
