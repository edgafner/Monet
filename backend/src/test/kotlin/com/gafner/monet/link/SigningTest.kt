package com.gafner.monet.link

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SigningTest {
  private class Contract(
    val token: ByteArray, val nonce: String, val time: Long, val method: String, val path: String, val body: ByteArray,
    val requestMac: String, val status: Int, val responseBody: ByteArray, val responseMac: String,
  )

  private fun contract(name: String): Contract {
    val dir = Path.of(requireNotNull(System.getProperty("monet.contractDir")) { "monet.contractDir is not set" })
    val o = Json.parseToJsonElement(Files.readString(dir.resolve(name))).jsonObject
    fun s(k: String) = o.getValue(k).jsonPrimitive.content
    return Contract(
      token = s("token").chunked(2).map { it.toInt(16).toByte() }.toByteArray(), nonce = s("nonce"), time = o.getValue("time").jsonPrimitive.long,
      method = s("method"), path = s("path"), body = s("body").toByteArray(Charsets.UTF_8), requestMac = s("requestMac"),
      status = o.getValue("status").jsonPrimitive.int, responseBody = s("responseBody").toByteArray(Charsets.UTF_8), responseMac = s("responseMac"),
    )
  }

  @Test
  fun matchesContractVectors() {
    val c = contract("signing.json")
    assertEquals(32, c.token.size)
    assertEquals(c.requestMac, Signing.requestMac(c.token, c.method, c.path, c.nonce, c.time, c.body))
    assertEquals(c.responseMac, Signing.responseMac(c.token, c.nonce, c.status, c.responseBody))
  }

  @Test
  fun constantTimeCompare() {
    assertFalse(Signing.equalsConstantTime("ab", "abc"))
    assertTrue(Signing.equalsConstantTime("ab", "ab"))
    assertFalse(Signing.equalsConstantTime("ab", "ac"))
  }
}
