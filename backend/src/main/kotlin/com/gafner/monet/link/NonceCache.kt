package com.gafner.monet.link

/**
 * Remembers nonces for [ttlMillis] (150 s). A request is accepted while its time is within ±60 s, so the same signed request can
 * pass the time check for up to 120 s after it was first seen (sent 60 s ahead, replayed 60 s behind); the extra 30 s keeps a
 * nonce remembered strictly longer than that. Thread-safe.
 */
class NonceCache(private val ttlMillis: Long = DEFAULT_TTL_MILLIS, private val clock: () -> Long = System::currentTimeMillis) {
  private val seen = LinkedHashMap<String, Long>()

  /** True if [nonce] was not seen within the window (and records it); false for a repeat. */
  @Synchronized
  fun add(nonce: String): Boolean {
    val now = clock()
    val it = seen.entries.iterator()
    while (it.hasNext()) {
      if (now - it.next().value >= ttlMillis) it.remove() else break // insertion order is time order
    }
    if (seen.containsKey(nonce)) return false
    seen[nonce] = now
    return true
  }

  companion object {
    const val DEFAULT_TTL_MILLIS: Long = 150_000
  }
}
