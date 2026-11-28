package com.gafner.monet.tools

import com.gafner.monet.link.Answer
import com.gafner.monet.link.Call
import com.gafner.monet.link.LinkApproval
import com.gafner.monet.link.LinkServer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** The IDE as `/v1/state` names it. */
data class StateIde(val name: String, val version: String, val build: String)

/**
 * `POST /v1/state` (spec §7.2, §7.4): the link's state and both halves' versions. Served before the link is allowed, so it
 * answers nothing but that.
 *
 * Request `{ protocol, pluginVersion }` (the connector's). Answer, always 200:
 * `{ link, protocol, pluginVersion, olderHalf?, ide: { name, version, build } }`, where `protocol` and `pluginVersion` are this
 * IDE plugin's and `link` is
 * - `"version mismatch"` when the request's protocol is a whole number other than ours; `olderHalf` is then `"IDE plugin"`
 *   when theirs is higher, `"Claude plugin"` when it is lower. Checked first: allowing the link would not help.
 * - [LinkServer.WAITING] while the user has not allowed the link,
 * - `"allowed"` otherwise.
 *
 * A request without a whole-number protocol gets no version verdict: the answer carries ours, for the caller to compare.
 */
class StateRoute(
  private val protocol: Int,
  private val pluginVersion: () -> String,
  private val ide: () -> StateIde,
  private val allowed: () -> Boolean = { LinkApproval.getInstance().allowed },
) {
  fun answer(call: Call): Answer {
    val theirs = (call.body["protocol"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    val olderHalf = when {
      theirs == null || theirs == protocol -> null
      theirs > protocol -> IDE_PLUGIN
      else -> CLAUDE_PLUGIN
    }
    val link = when {
      olderHalf != null -> VERSION_MISMATCH
      !allowed() -> LinkServer.WAITING
      else -> ALLOWED
    }
    val info = ide()
    val body: JsonObject = buildJsonObject {
      put("link", link)
      put("protocol", protocol)
      put("pluginVersion", pluginVersion())
      if (olderHalf != null) put("olderHalf", olderHalf)
      put("ide", buildJsonObject {
        put("name", info.name)
        put("version", info.version)
        put("build", info.build)
      })
    }
    return Answer(200, body)
  }

  companion object {
    const val ALLOWED: String = "allowed"
    const val VERSION_MISMATCH: String = "version mismatch"
    const val IDE_PLUGIN: String = "IDE plugin"
    const val CLAUDE_PLUGIN: String = "Claude plugin"
  }
}
