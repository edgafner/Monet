package com.gafner.monet.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RequestRulesTest {
  private val port = 41234
  private val now = 1_790_000_000_000L
  private val token = ByteArray(32) { it.toByte() }
  private val otherToken = ByteArray(32) { (it + 1).toByte() }
  private val body = """{"query":"hello"}""".toByteArray()
  private var counter = 0

  private fun rulesAt(clock: Long = now) = RequestRules(port, token, NonceCache { clock }, { clock })
  private val rules = rulesAt()

  private fun signed(key: ByteArray = token, host: String = "127.0.0.1:$port", time: Long = now): Map<String, List<String>> {
    val nonce = "nonce-${counter++}"
    val mac = Signing.requestMac(key, "POST", "/v1/state", nonce, time, body)
    return mapOf(
      "Host" to listOf(host), "X-Monet-Nonce" to listOf(nonce), "X-Monet-Time" to listOf(time.toString()),
      "X-Monet-Session" to listOf("session-1"), "X-Monet-Signature" to listOf(mac),
    )
  }

  private fun refused(r: RuleResult) = (r as RuleResult.Refused).status

  @Test
  fun acceptsGoodRequest() {
    val ok = rules.check("POST", "/v1/state", signed(), body)
    assertIs<RuleResult.Ok>(ok)
    assertEquals("session-1", ok.session)
  }

  @Test
  fun acceptsHttpServerNormalizedHeaderNames() {
    assertIs<RuleResult.Ok>(rules.check("POST", "/v1/state", signed().mapKeys { (k, _) -> k.lowercase().replaceFirstChar { it.uppercase() } }, body))
  }

  @Test
  fun refusesMissingOrWrongSignature() {
    assertEquals(401, refused(rules.check("POST", "/v1/state", signed() - "X-Monet-Signature", body)))
    assertEquals(401, refused(rules.check("POST", "/v1/state", signed(otherToken), body)))
  }

  @Test
  fun refusesReusedNonce() {
    val h = signed()
    assertIs<RuleResult.Ok>(rules.check("POST", "/v1/state", h, body))
    assertEquals(401, refused(rules.check("POST", "/v1/state", h, body)))
  }

  @Test
  fun refusesStaleTime() {
    assertEquals(401, refused(rulesAt(clock = now + 61_000).check("POST", "/v1/state", signed(), body)))
  }

  @Test
  fun refusesOriginAndSecFetch() = listOf("Origin" to "https://evil", "sec-fetch-site" to "cross-site", "Sec-fetch-mode" to "cors").forEach { (h, v) ->
    assertEquals(403, refused(rules.check("POST", "/v1/state", signed() + (h to listOf(v)), body)), h)
  }

  @Test
  fun refusesWrongHost() = listOf("localhost:$port", "127.0.0.1", "127.0.0.1:${port + 1}", "").forEach {
    assertEquals(403, refused(rules.check("POST", "/v1/state", signed(host = it), body)), it)
  }
}
