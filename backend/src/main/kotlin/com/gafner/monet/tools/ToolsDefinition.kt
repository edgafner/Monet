package com.gafner.monet.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The one tool definition (spec §7.1, §7.4): `claude-plugin/tools.json`, packed into the backend jar as `monet/tools.json` at
 * build time. The connector registers the tools of the same file, so [names] is exactly what Claude sees; [protocol] is the
 * whole number both halves must share.
 */
class ToolsDefinition(val protocol: Int, val names: List<String>) {
  companion object {
    const val RESOURCE: String = "monet/tools.json"

    /**
     * Reads [RESOURCE] from our own class loader.
     *
     * @throws IllegalStateException when the resource is missing or not the expected shape
     */
    fun load(): ToolsDefinition {
      val text = checkNotNull(ToolsDefinition::class.java.classLoader.getResourceAsStream(RESOURCE)) { "$RESOURCE is not in our jar" }
        .use { it.readBytes().toString(Charsets.UTF_8) }
      return parse(text)
    }

    /** Parses the text of `tools.json`. */
    fun parse(text: String): ToolsDefinition {
      val root = Json.parseToJsonElement(text).jsonObject
      val protocol = checkNotNull(root["protocol"]) { "tools.json has no protocol" }.jsonPrimitive.int
      val names = checkNotNull(root["tools"]) { "tools.json has no tools" }.jsonArray.map {
        checkNotNull(it.jsonObject["name"]) { "a tool in tools.json has no name" }.jsonPrimitive.content
      }
      check(names.toSet().size == names.size) { "tools.json names a tool twice" }
      return ToolsDefinition(protocol, names)
    }
  }
}
