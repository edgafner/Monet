package com.gafner.monet.gateway

import com.intellij.openapi.application.PathManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

/**
 * The IDE's own jar layout from its `product-info.json`, with paths resolved against the IDE home: the core jars (the boot class
 * path, `launch[0].bootClassPathJarNames` under `<home>/lib`) and the jars of every bundled plugin and content module.
 *
 * Monet parses the file itself instead of calling the IDE's internal `IdeProductInfo`. Unknown fields and unknown layout kinds are
 * ignored, so a newer IDE's file still reads.
 */
class BundledLayout(val coreJars: List<Path>, val pluginJars: Map<String, List<Path>>, val moduleJars: Map<String, List<Path>>) {
  @Serializable
  private class ProductInfo(val launch: List<Launch> = emptyList(), val layout: List<LayoutItem> = emptyList())

  @Serializable
  private class Launch(val bootClassPathJarNames: List<String> = emptyList())

  @Serializable
  private class LayoutItem(val name: String, val kind: String = "", val classPath: List<String> = emptyList())

  companion object {
    private const val FILE_NAME = "product-info.json"
    private val json = Json { ignoreUnknownKeys = true }

    fun read(home: Path = Path.of(PathManager.getHomePath())): BundledLayout {
      val file = checkNotNull(productInfoFile(home)) { "No $FILE_NAME under $home (nor under $home/Resources)" }
      return parse(Files.readString(file), home)
    }

    fun parse(json: String, home: Path): BundledLayout {
      val info = this.json.decodeFromString<ProductInfo>(json)
      val lib = home.resolve("lib")
      val core = info.launch.firstOrNull()?.bootClassPathJarNames.orEmpty().map { lib.resolve(it) }
      val plugins = HashMap<String, List<Path>>()
      val modules = HashMap<String, List<Path>>()
      for (item in info.layout) {
        if (item.classPath.isEmpty()) continue
        val paths = item.classPath.map { home.resolve(it) }
        when (item.kind) {
          "plugin" -> plugins[item.name] = paths
          "moduleV2", "productModuleV2" -> modules[item.name] = paths
        }
      }
      return BundledLayout(core, plugins, modules)
    }

    /** The IDE's own lookup: `<home>/product-info.json`, else `<home>/Resources/product-info.json` (macOS, where home is `.../Contents`). */
    fun productInfoFile(home: Path): Path? =
      listOf(home.resolve(FILE_NAME), home.resolve("Resources").resolve(FILE_NAME)).firstOrNull { Files.isRegularFile(it) }
  }
}
