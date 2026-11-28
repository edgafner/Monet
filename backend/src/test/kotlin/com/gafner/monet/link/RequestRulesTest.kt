package com.gafner.monet.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RequestRulesTest {
  private val port = 41234
  private val now = 1_790_000_000_000L
  private val token = ByteArray(32) { it.toByte() }
  private val otherToken = ByteArray(32) { (it + 1).toByte() }
  private val body = """{"query":"hello"}""".toByteArray()
  private var counter = 0

  private fun rulesAt(clock: Long = now) = RequestRules(port, token, NonceCache { clock }, { clock })
  private val rules = rulesAt()

  private fun signed(
    key: ByteArray = token,
    host: String = "127.0.0.1:$port",
    time: Long = now,
    method: String = "POST",
    path: String = "/v1/state",
    signedBody: ByteArray = body,
  ): Map<String, List<String>> {
    val nonce = "nonce-${counter++}"
    val mac = Signing.requestMac(key, method, path, nonce, time, signedBody)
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

  // ---- carried from the Task 17 review ----

  @Test
  fun acceptsTheExact60SecondBoundaryBothWays() {
    assertIs<RuleResult.Ok>(rulesAt(clock = now + 60_000).check("POST", "/v1/state", signed(), body))
    assertIs<RuleResult.Ok>(rulesAt(clock = now - 60_000).check("POST", "/v1/state", signed(), body))
    assertEquals(401, refused(rulesAt(clock = now + 60_001).check("POST", "/v1/state", signed(), body)))
  }

  @Test
  fun refusesFutureSkewedTime() {
    assertEquals(401, refused(rules.check("POST", "/v1/state", signed(time = now + 60_001), body)))
  }

  @Test
  fun refusesMalformedTime() = listOf("+$now", "-1", " $now", "${now}x", "", "1e12", "99999999999999999999").forEach { text ->
    val h = signed().toMutableMap()
    h["X-Monet-Time"] = listOf(text)
    assertEquals(401, refused(rules.check("POST", "/v1/state", h, body)), text)
  }

  @Test
  fun refusesMalformedSignature() = listOf("", "zz", "A".repeat(64), "not hex at all").forEach { text ->
    val h = signed().toMutableMap()
    h["X-Monet-Signature"] = listOf(text)
    assertEquals(401, refused(rules.check("POST", "/v1/state", h, body)), text)
  }

  @Test
  fun refusesTamperedBodyPathOrMethod() {
    assertEquals(401, refused(rules.check("POST", "/v1/state", signed(), """{"query":"other"}""".toByteArray())))
    assertEquals(401, refused(rules.check("POST", "/v1/tools/customization_list", signed(), body)))
    assertEquals(401, refused(rules.check("GET", "/v1/state", signed(), body)))
    // The same request signed for what was sent is fine.
    assertIs<RuleResult.Ok>(rules.check("GET", "/v1/tools/x", signed(method = "GET", path = "/v1/tools/x"), body))
  }

  @Test
  fun anInvalidSignatureDoesNotConsumeTheNonce() {
    val good = signed()
    val bad = good + ("X-Monet-Signature" to listOf("0".repeat(64)))
    assertEquals(401, refused(rules.check("POST", "/v1/state", bad, body)))
    assertIs<RuleResult.Ok>(rules.check("POST", "/v1/state", good, body))
  }

  @Test
  fun refusesSecurityHeadersWithTwoValues() = listOf("Host", "X-Monet-Nonce", "X-Monet-Time", "X-Monet-Session", "X-Monet-Signature").forEach { name ->
    val h = signed()
    val twice = h + (name to (h.getValue(name) + h.getValue(name)))
    assertTrue(refused(rules.check("POST", "/v1/state", twice, body)) in setOf(400, 401, 403), name)
  }

  @Test
  fun refusesCaseCollidingSecurityHeaders() = listOf("Host", "X-Monet-Nonce", "X-Monet-Time", "X-Monet-Session", "X-Monet-Signature").forEach { name ->
    val h = signed()
    val colliding = h + (name.lowercase() to h.getValue(name))
    assertTrue(refused(rules.check("POST", "/v1/state", colliding, body)) in setOf(400, 401, 403), name)
  }

  @Test
  fun nonceIsRememberedForTheWholeWindowAndForgottenAfter() {
    var clock = now
    val cache = NonceCache { clock }
    assertTrue(cache.add("n"))
    // Still remembered when its request time could still pass the ±60 s check (sent at now + 60 s, seen at now + 120 s).
    clock = now + 120_000
    assertEquals(false, cache.add("n"))
    clock = now + 150_001
    assertTrue(cache.add("n"))
  }

  @Test
  fun aReplayAtTheEdgeOfTheWindowIsRefused() {
    var clock = now
    val cache = NonceCache { clock }
    val r = RequestRules(port, token, cache) { clock }
    // Signed for 60 s in the future, accepted now; then replayed 120 s later, when its time is 60 s in the past.
    val h = signed(time = now + 60_000)
    assertIs<RuleResult.Ok>(r.check("POST", "/v1/state", h, body))
    clock = now + 120_000
    assertEquals(401, refused(r.check("POST", "/v1/state", h, body)))
  }
}
