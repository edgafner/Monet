package com.gafner.monet.compiler

import java.nio.file.Files
import java.nio.file.Path

/**
 * The bundled compiler in `<pluginPath>/compiler/` (packed outside `lib/`, so it is never on our plugin's class path), and the
 * JBR it runs on.
 */
class CompilerLocator(pluginPath: Path) {
  private val folder: Path = pluginPath.resolve("compiler")

  /**
   * The compiler's own class path: every jar in the compiler folder except the Compose compiler plugin, which is only ever
   * passed as `-Xplugin=` (spec §6.2), never on `-cp`.
   *
   * @throws IllegalStateException when the folder has no compiler jars.
   */
  fun compilerJars(): List<Path> {
    val jars = jars().filterNot { it.fileName.toString().startsWith(COMPOSE_PLUGIN_PREFIX) }
    check(jars.isNotEmpty()) { "No Kotlin compiler jars in the compiler folder $folder" }
    return jars
  }

  /**
   * The Compose compiler plugin jar.
   *
   * @throws IllegalStateException when the compiler folder has none.
   */
  fun composePluginJar(): Path =
    jars().firstOrNull { it.fileName.toString().startsWith(COMPOSE_PLUGIN_PREFIX) }
    ?: throw IllegalStateException("No Compose compiler plugin ($COMPOSE_PLUGIN_PREFIX*.jar) in the compiler folder $folder")

  /** The JBR the IDE runs on: the compiler runs on it, and compiles against its JDK, so no separate JDK is needed. */
  fun javaHome(): Path = Path.of(System.getProperty("java.home"))

  private fun jars(): List<Path> {
    if (!Files.isDirectory(folder)) return emptyList()
    return Files.newDirectoryStream(folder, "*.jar").use { stream -> stream.filter { Files.isRegularFile(it) }.sorted() }
  }

  private companion object {
    const val COMPOSE_PLUGIN_PREFIX = "kotlin-compose-compiler-plugin-embeddable-"
  }
}
