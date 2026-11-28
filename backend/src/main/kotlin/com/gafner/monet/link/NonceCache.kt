package com.gafner.monet.link

/** Remembers nonces for [ttlMillis] (120 s, twice the ±60 s time window, so a replay inside the window is always caught). Thread-safe. */
class NonceCache(private val ttlMillis: Long = 120_000, private val clock: () -> Long = System::currentTimeMillis) {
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
}
