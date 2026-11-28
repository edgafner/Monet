package com.gafner.monet.link

import kotlin.math.abs

sealed interface RuleResult {
  data class Ok(val session: String, val nonce: String) : RuleResult
  data class Refused(val status: Int, val reason: String) : RuleResult
}

/**
 * The rules every request must pass (§7.2): no `Origin` and no `Sec-Fetch-*` header (a browser sent it), `Host` exactly `127.0.0.1:<port>`, a fresh time (±60 s),
 * a nonce not seen before, and a valid signature. `Host` and every `X-Monet-*` header must come exactly once with one value (400 otherwise),
 * and the time must be decimal digits only. [clock] is epoch milliseconds. Header names are compared case-insensitively. A reason never echoes header values.
 */
class RequestRules(private val port: Int, private val token: ByteArray, private val nonces: NonceCache, private val clock: () -> Long) {
  fun check(method: String, path: String, headers: Map<String, List<String>>, body: ByteArray): RuleResult {
    val byName = HashMap<String, String>()
    val keysSeen = HashSet<String>()
    for ((name, values) in headers) {
      val lower = name.lowercase()
      if (lower == "origin" || lower.startsWith("sec-fetch-")) return Refused(403, "browser request refused")
      val security = lower == "host" || lower.startsWith("x-monet-")
      // A security header must come once, with one value: two keys that differ only in case, or two values, are refused.
      if (security && (!keysSeen.add(lower) || values.size > 1)) return Refused(400, "repeated header")
      if (values.isNotEmpty()) byName.putIfAbsent(lower, values.first())
    }
    if (byName["host"] != "127.0.0.1:$port") return Refused(403, "host refused")

    val nonce = byName["x-monet-nonce"]
    val timeText = byName["x-monet-time"]
    val session = byName["x-monet-session"]
    val signature = byName["x-monet-signature"]
    if (nonce.isNullOrEmpty() || timeText == null || session.isNullOrEmpty() || signature.isNullOrEmpty()) return Refused(401, "signature headers missing")
    // Digits only (no sign, no spaces); toLongOrNull refuses an overflow.
    val time = (if (DIGITS.matches(timeText)) timeText.toLongOrNull() else null) ?: return Refused(401, "time unreadable")
    if (abs(clock() - time) > 60_000) return Refused(401, "time out of range")

    val expected = Signing.requestMac(token, method, path, nonce, time, body)
    if (!Signing.equalsConstantTime(expected, signature)) return Refused(401, "signature invalid")
    // Only a correctly signed nonce is remembered, so a stranger cannot fill the cache.
    if (!nonces.add(nonce)) return Refused(401, "nonce reused")
    return Ok(session, nonce)
  }

  private companion object {
    val DIGITS = Regex("^[0-9]{1,19}$")
  }

  private fun Refused(status: Int, reason: String) = RuleResult.Refused(status, reason)
  private fun Ok(session: String, nonce: String) = RuleResult.Ok(session, nonce)
}
