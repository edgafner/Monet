package com.gafner.monet.store

import java.security.MessageDigest

/**
 * The id of one customization: its source folder name under `~/.monet/customizations/`.
 * Only [parse] makes one, so every instance is valid (`^[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?$`).
 */
@JvmInline
value class CustomizationId private constructor(val value: String) {
  /** First 12 lowercase hex chars of SHA-256(id). Everything the platform sees is named by this, never by the user's words. */
  val hash12: String get() = sha256Hex(value).take(12)

  /** The id of the generated plugin. Always with the trailing `.c.`: `com.gafner.monet` alone is our own plugin. */
  val pluginId: String get() = "$PLUGIN_ID_PREFIX$hash12"

  /** The jar file name, in the applied store and in the plugins folder. */
  val jarName: String get() = "monet-$hash12.jar"

  override fun toString(): String = value

  companion object {
    const val PLUGIN_ID_PREFIX: String = "com.gafner.monet.c."

    /** The id rule as a regular expression; `claude-plugin/tools.json` repeats it in every `id` schema (a test compares). */
    const val PATTERN_SOURCE: String = "^[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?$"
    private val PATTERN = Regex(PATTERN_SOURCE)

    /** The id for [raw], or null when it is not a valid customization id. */
    fun parse(raw: String): CustomizationId? = if (PATTERN.matches(raw)) CustomizationId(raw) else null
  }
}

/** Lowercase hex of the SHA-256 of the UTF-8 bytes of [s]. */
internal fun sha256Hex(s: String): String =
  MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
