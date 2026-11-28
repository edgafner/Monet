package com.gafner.monet.engine

import kotlin.time.Duration

/** A [UiQuiescer] without an IDE. [log] is shared with a [FakePlatformGateway] when a test needs the order of both. */
class FakeUiQuiescer(private val log: MutableList<String> = mutableListOf()) : UiQuiescer {
  /** Method names, in call order (`afterUninstall` included). */
  val calls: List<String> get() = _calls
  private val _calls = ArrayList<String>()

  var quiet: QuietResult = QuietResult.Quiet

  val lastMax: Duration? get() = _lastMax
  private var _lastMax: Duration? = null

  private fun record(method: String) {
    _calls += method
    log += method
  }

  override suspend fun closeOwnedWindows(pluginId: String) = record("closeOwnedWindows")

  override suspend fun waitForQuiet(max: Duration): QuietResult {
    record("waitForQuiet")
    _lastMax = max
    return quiet
  }

  override suspend fun hideAndClose(pluginId: String, toolWindowIds: List<String>): RestoreToken {
    record("hideAndClose")
    return RestoreToken(emptyMap(), emptyMap())
  }

  override suspend fun restore(token: RestoreToken) = record("restore")

  override suspend fun afterUninstall(pluginId: String) = record("afterUninstall")
}
