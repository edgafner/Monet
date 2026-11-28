package com.gafner.monet.link

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Request and response signatures of the loopback endpoint (§7.2). [token] is the 32 random bytes themselves (the run file carries them as hex; decode before
 * calling). MACs are lowercase-hex HMAC-SHA256. Nothing here logs or returns the token or a signature on failure.
 */
object Signing {
  fun requestMac(token: ByteArray, method: String, path: String, nonce: String, time: Long, body: ByteArray): String =
    hmac(token, "monet-req-v1\n$method\n$path\n$nonce\n$time\n${sha256Hex(body)}")

  fun responseMac(token: ByteArray, nonce: String, status: Int, body: ByteArray): String =
    hmac(token, "monet-resp-v1\n$nonce\n$status\n${sha256Hex(body)}")

  /** Compares in constant time for equal lengths; a length difference is not secret (a signature has a fixed length). */
  fun equalsConstantTime(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

  private fun hmac(key: ByteArray, message: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return hex(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
  }

  private fun sha256Hex(body: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(body))

  private fun hex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    val out = StringBuilder(bytes.size * 2)
    for (b in bytes) out.append(digits[(b.toInt() shr 4) and 0xf]).append(digits[b.toInt() and 0xf])
    return out.toString()
  }
}
