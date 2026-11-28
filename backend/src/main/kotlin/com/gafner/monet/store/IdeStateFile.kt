package com.gafner.monet.store

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * `<state>/<ideKey>.json`: the customization ids this IDE wants, so another IDE can tell that a customization it is about
 * to remove is still wanted elsewhere. [ideKey] is the IDE's config folder name (for example `IntelliJIdea2026.3`).
 */
class IdeStateFile(private val stateDir: Path, private val ideKey: String) {
  // The state folder is a managed root of this helper: created 0700, checked, and every file in it is written 0600.
  private val paths = MonetPaths(stateDir, stateDir, stateDir)

  fun writeOnIds(ids: Set<String>) {
    paths.ensureSecureDir(stateDir)
    val json = JsonObject(mapOf("ids" to JsonArray(ids.sorted().map { JsonPrimitive(it) })))
    paths.replaceSecureFile(stateDir.resolve("$ideKey.json"), json.toString().toByteArray(Charsets.UTF_8))
  }

  /** The keys of the other IDEs whose file lists [id], sorted. A file that cannot be read or parsed is ignored. */
  fun othersHaving(id: String): List<String> {
    if (!Files.isDirectory(stateDir)) return emptyList()
    val result = ArrayList<String>()
    try {
      Files.newDirectoryStream(stateDir, "*.json").use { files ->
        for (file in files) {
          val key = file.fileName.toString().removeSuffix(".json")
          if (key == ideKey || !Files.isRegularFile(file)) continue
          if (id in idsOf(file)) result += key
        }
      }
    }
    catch (_: IOException) {
      // An unreadable folder tells us nothing about other IDEs.
    }
    return result.sorted()
  }

  private fun idsOf(file: Path): Set<String> = try {
    val root = Json.parseToJsonElement(Files.readString(file)) as? JsonObject
    (root?.get("ids") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
  }
  catch (_: IOException) {
    emptySet()
  }
  catch (_: IllegalArgumentException) {
    // kotlinx.serialization's SerializationException extends it: not valid JSON.
    emptySet()
  }
}
