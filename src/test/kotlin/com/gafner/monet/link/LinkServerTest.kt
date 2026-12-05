package com.gafner.monet.link

import com.gafner.monet.startup.StartOnce
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.MonetPathsService
import com.gafner.monet.store.RecordStore
import com.gafner.monet.testing.MonetLightTestCase
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.createTestOpenProjectOptions
import com.intellij.testFramework.useProjectAsync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Collections
import java.util.HexFormat
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val LOG = logger<LinkServerTest>()

class LinkServerTest : MonetLightTestCase() {
  private val server: LinkServer get() = LinkServer.getInstance()
  private val approval: LinkApproval get() = LinkApproval.getInstance()
  private val paths: MonetPaths get() = service<MonetPathsService>().paths
  private val runFilePath: Path get() = paths.run.resolve("ide-${ProcessHandle.current().pid()}.json")
  private val tokenHex: String get() = readRunFile().token
  private val token: ByteArray get() = HexFormat.of().parseHex(tokenHex)
  private val port: Int get() = server.port!!
  private val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
  private val random = SecureRandom()

  override fun setUp() {
    super.setUp()
    server.route("/v1/state") {
      Answer(200, buildJsonObject { put("link", if (approval.allowed) "allowed" else "waiting for approval in the IDE") })
    }
    approval.allow()
    server.start()
  }

  override fun tearDown() {
    try {
      server.stop()
      RecordStore.getInstance().linkAllowed = null
    }
    finally {
      super.tearDown()
    }
  }

  fun testBindsLoopbackOnly() {
    run {
      assertEquals(InetAddress.getLoopbackAddress(), server.boundAddress().address)
      assertEquals("127.0.0.1", readRunFile().host)
      assertEquals(port, readRunFile().port)
    }
  }

  fun testServesOnlyStateBeforeAllowed() {
    run {
      approval.deny()
      server.start()
      val s = call("/v1/state")
      assertEquals(200, s.status)
      assertEquals("waiting for approval in the IDE", s.json["link"]!!.jsonPrimitive.content)
      val tool = call("/v1/tools/customization_list")
      assertEquals(403, tool.status)
      // The refusal is still a signed answer to a valid request.
      assertTrue(Signing.equalsConstantTime(tool.header("x-monet-signature")!!, Signing.responseMac(token, tool.sentNonce, 403, tool.bodyBytes)))
    }
  }

  fun testAnswersAreSigned() {
    run {
      val r = call("/v1/state")
      assertEquals(200, r.status)
      assertTrue(Signing.equalsConstantTime(r.header("x-monet-signature")!!, Signing.responseMac(token, r.sentNonce, 200, r.bodyBytes)))
      assertEquals(r.sentNonce, r.header("x-monet-nonce"))
      assertEquals("allowed", r.json["link"]!!.jsonPrimitive.content)
      // An unknown path is a signed 404; a request with a wrong signature is refused and gets no signature.
      val missing = call("/v1/nothing-here")
      assertEquals(404, missing.status)
      assertTrue(Signing.equalsConstantTime(missing.header("x-monet-signature")!!, Signing.responseMac(token, missing.sentNonce, 404, missing.bodyBytes)))
      val forged = call("/v1/state", key = ByteArray(32))
      assertEquals(401, forged.status)
      assertNull(forged.header("x-monet-signature"))
    }
  }

  fun testLongHandlerDoesNotBlockOthers() {
    run {
      server.route("/v1/test/slow") {
        delay(5.seconds)
        Answer(200, JsonNull)
      }
      val slow = async(Dispatchers.IO) { call("/v1/test/slow") }
      delay(200)
      val t0 = TimeSource.Monotonic.markNow()
      assertEquals(200, call("/v1/state").status)
      assertTrue(t0.elapsedNow() < 1.seconds)
      assertEquals(200, slow.await().status)
    }
  }

  fun testStopClosesPortAndRemovesRunFile() {
    run {
      val port = port
      assertTrue(runFilePath.exists())
      server.stop()
      assertNull(server.port)
      assertFailsWith<ConnectException> { Socket("127.0.0.1", port).close() }
      assertFalse(runFilePath.exists())
      assertFailsWith<IllegalStateException> { server.boundAddress() }
      // Its threads are gone too.
      assertTrue(Thread.getAllStackTraces().keys.none { it.isAlive && it.name.startsWith("Monet-link") })
    }
  }

  fun testSwitchingLinkOffStopsAndRemovesRunFile() {
    run {
      approval.allow()
      server.start()
      val port = port
      recordsLinkOff()
      server.applyApproval()
      assertFalse(runFilePath.exists())
      assertFailsWith<ConnectException> { Socket("127.0.0.1", port).close() }
      // Switched off, start does nothing.
      server.start()
      assertNull(server.port)
    }
  }

  fun testProjectOpenRewritesRunFile() {
    run {
      val dir = Files.createDirectories(tmpHome.resolve("opened-project"))
      ProjectManagerEx.getInstanceEx().openProjectAsync(dir, createTestOpenProjectOptions())!!.useProjectAsync { p ->
        waitUntil(20.seconds) { p.basePath in readRunFile().projects }
      }
      waitUntil(20.seconds) { dir.toString() !in readRunFile().projects }
    }
  }

  fun testNoTokenInLogs() {
    run {
      val hex = tokenHex
      val captured = captureLog {
        LOG.info("marker-123")
        call("/v1/state")
        call("/v1/state", key = ByteArray(32))
        // A second start and a stop-start cycle log too.
        server.stop()
        server.route("/v1/state") { Answer(200, JsonNull) }
        server.start()
      }
      assertContains(captured, "marker-123")
      // The capture sees the server's own records too.
      assertContains(captured, "Monet link listening")
      assertFalse(captured.contains(hex))
      assertFalse(captured.contains(tokenHex))
    }
  }

  fun testStartOnceRunsOnceForManyTriggers() {
    run {
      StartOnce.getInstance().optInForTests(testRootDisposable)
      repeat(3) { StartOnce.getInstance().trigger() }
      assertEquals(1, StartOnce.getInstance().starts)
    }
  }

  fun testStartOnceIsNoOpInUnitTestModeWithoutOptIn() {
    run {
      StartOnce.getInstance().trigger()
      assertEquals(0, StartOnce.getInstance().starts)
      val realRun = MonetPaths.privateRootFor(System.getProperty("os.name"), System.getenv(), Path(System.getProperty("user.home"))).resolve("run")
      assertFalse(realRun.resolve("ide-${ProcessHandle.current().pid()}.json").exists())
    }
  }

  fun testApprovalNotificationsExpireOnDispose() {
    run {
      RecordStore.getInstance().linkAllowed = null
      val seen = captureNotifications()
      val own = LinkApproval()
      own.askOnce()
      own.askOnce() // asked once only
      own.noteSession("session-a")
      own.noteSession("session-a") // a known session is not shown again
      assertEquals(2, seen.size)
      assertEquals(1, seen.count { it.actions.map { a -> a.templateText }.containsAll(listOf("Allow", "Not now")) })
      assertEquals(1, seen.count { it.content.contains("Claude Code session linked") })
      assertTrue(seen.none { it.isExpired })
      Disposer.dispose(own)
      assertTrue(seen.all { it.isExpired })
    }
  }

  /**
   * Final review I3: after "Not now" an authenticated request asks again at the moment of need (spec §7.3), at most once per
   * 10 minutes; an unauthenticated one never does.
   */
  fun testRequestAfterNotNowAsksAgainAtMostEveryTenMinutes() {
    run {
      val seen = captureNotifications()
      fun questions() = seen.count { it.actions.map { a -> a.templateText }.containsAll(listOf("Allow", "Not now")) }
      val realClock = approval.clock
      var now = System.currentTimeMillis()
      approval.clock = { now }
      try {
        approval.deny()
        server.start()
        // Right after "Not now": no new question.
        assertEquals(403, call("/v1/tools/customization_list").status)
        assertEquals(0, questions())
        // Ten minutes later a request asks; a forged one would not have.
        now += LinkApproval.ASK_AGAIN_AFTER_MS
        assertEquals(401, call("/v1/state", key = ByteArray(32)).status)
        assertEquals(0, questions())
        assertEquals(403, call("/v1/tools/customization_list").status)
        assertEquals(1, questions())
        // Showing: further requests add nothing; after another "Not now", not again within ten minutes.
        assertEquals(200, call("/v1/state").status)
        assertEquals(1, questions())
        approval.deny()
        now += LinkApproval.ASK_AGAIN_AFTER_MS - 1
        call("/v1/tools/customization_list")
        assertEquals(1, questions())
        now += 1
        call("/v1/state")
        assertEquals(2, questions())
      }
      finally {
        approval.clock = realClock
        approval.allow()
      }
    }
  }

  fun testStartOnceOnWindowsStartsNothing() {
    run {
      // setUp started the link for the other tests; this one checks that StartOnce starts nothing.
      server.stop()
      StartOnce.getInstance().optInForTests(testRootDisposable)
      val seen = captureNotifications()
      StartOnce.getInstance().trigger(osName = "Windows 11")
      StartOnce.getInstance().trigger(osName = "windows 10")
      assertEquals(0, StartOnce.getInstance().starts)
      assertNull(LinkServer.getInstance().port)
      assertEquals(1, seen.count { it.groupId == "Monet" && it.content.contains("Monet does not run on Windows in this version") })
    }
  }

  fun testRefusesOversizedBodyQueryAndOddPathsBeforeTheRules() {
    run {
      assertEquals(413, rawStatus("/v1/state", contentLength = (1L shl 20) + 1))
      assertEquals(400, rawStatus("/v1/state?x=1"))
      for (path in listOf("/v1/./state", "/v1/jobs/../state", "/v1/st%61te", "/v1//state/..", "/v1/a b")) {
        assertEquals(path, 400, rawStatus(path.replace(" ", "%20")))
      }
      // A signed request whose body is just over the limit is refused the same way, and unsigned. The body is never sent: the
      // server answers from Content-Length and closes, and a client still writing then sees a reset instead of the answer.
      val bigBody = ByteArray((1 shl 20) + 1) { ' '.code.toByte() }
      val big = rawReply("/v1/state", bigBody.size.toLong(), signedHeaders("/v1/state", bigBody))
      assertEquals(413, big.first)
      assertNull(big.second["x-monet-signature"])
    }
  }

  fun testRefusesOtherMethodsAndNonObjectBodiesWithSignedAnswers() {
    run {
      val get = call("/v1/state", body = ByteArray(0), method = "GET")
      assertEquals(405, get.status)
      assertSigned(get)
      for (text in listOf("[1]", "\"text\"", "not json", "{")) {
        val r = call("/v1/state", body = text.toByteArray())
        assertEquals(text, 400, r.status)
        assertSigned(r)
      }
      // An empty body is an empty object.
      assertEquals(200, call("/v1/state", body = ByteArray(0)).status)
    }
  }

  fun testAThrowingRouteGetsASigned500WithoutStackText() {
    run {
      server.route("/v1/test/boom") { throw IllegalStateException("secret-boom-marker") }
      val r = call("/v1/test/boom")
      assertEquals(500, r.status)
      assertSigned(r)
      val text = r.bodyBytes.toString(Charsets.UTF_8)
      assertFalse(text, text.contains("secret-boom-marker"))
      assertFalse(text, text.contains("IllegalStateException"))
      assertFalse(text, text.contains("\tat "))
    }
  }

  fun testRoutingExactBeforePrefixLongestPrefixWinsAndLaterReplaces() {
    run {
      fun answering(text: String): suspend (Call) -> Answer = { Answer(200, JsonPrimitive(text)) }
      server.route("/v1/r/", answering("short"))
      server.route("/v1/r/deep/", answering("long"))
      server.route("/v1/r/deep/exact", answering("exact"))
      fun body(path: String): String = call(path).also { assertEquals(path, 200, it.status) }.bodyBytes.toString(Charsets.UTF_8)
      assertEquals("\"short\"", body("/v1/r/x"))
      assertEquals("\"long\"", body("/v1/r/deep/x/y"))
      assertEquals("\"exact\"", body("/v1/r/deep/exact"))
      // A prefix route matches its own path too; an exact route only itself; no route, 404.
      assertEquals("\"short\"", body("/v1/r/"))
      assertEquals("\"long\"", body("/v1/r/deep/exact/more"))
      assertEquals(404, call("/v1/rx").status)
      server.route("/v1/r/", answering("replaced"))
      assertEquals("\"replaced\"", body("/v1/r/x"))
    }
  }

  // ---- helpers ----

  private class Reply(val status: Int, val headers: Map<String, List<String>>, val bodyBytes: ByteArray, val sentNonce: String) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.single()
    val json: JsonObject get() = Json.parseToJsonElement(bodyBytes.toString(Charsets.UTF_8)).jsonObject
  }

  private fun stateBody(): ByteArray = buildJsonObject {
    put("protocol", 1)
    put("pluginVersion", JsonPrimitive(PluginManagerCore.getPlugin(PluginId.getId("com.gafner.monet"))!!.version))
  }.toString().toByteArray()

  /** Signs with the run file's token (or [key]) and posts [body] to [path]. */
  private fun call(path: String, body: ByteArray = stateBody(), key: ByteArray = token, method: String = "POST"): Reply {
    val nonce = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
    val time = System.currentTimeMillis()
    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
      .header("X-Monet-Nonce", nonce)
      .header("X-Monet-Time", time.toString())
      .header("X-Monet-Session", "test-session")
      .header("X-Monet-Signature", Signing.requestMac(key, method, path, nonce, time, body))
      .header("Content-Type", "application/json")
      .method(method, if (body.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body))
      .build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
    return Reply(response.statusCode(), response.headers().map(), response.body(), nonce)
  }

  /** The status code of a raw, unsigned HTTP/1.1 request ([target] as sent on the request line, [contentLength] declared, no body). */
  private fun rawStatus(target: String, contentLength: Long = 0): Int = rawReply(target, contentLength).first

  /** The status and lower-cased headers of a raw HTTP/1.1 request with [headers], [contentLength] declared and no body sent. */
  private fun rawReply(target: String, contentLength: Long = 0, headers: Map<String, String> = emptyMap()): Pair<Int, Map<String, String>> =
    Socket("127.0.0.1", port).use { socket ->
      socket.soTimeout = 10_000
      val extra = headers.entries.joinToString("") { (k, v) -> "$k: $v\r\n" }
      val request = "POST $target HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Length: $contentLength\r\n${extra}Connection: close\r\n\r\n"
      socket.getOutputStream().apply { write(request.toByteArray(Charsets.US_ASCII)); flush() }
      val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
      val statusLine = reader.readLine() ?: error("the server closed the connection without a reply")
      val status = statusLine.split(' ')[1].toInt()
      val replyHeaders = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }
        .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
      status to replyHeaders
    }

  /** The headers [call] signs a POST of [body] to [path] with. */
  private fun signedHeaders(path: String, body: ByteArray): Map<String, String> {
    val nonce = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
    val time = System.currentTimeMillis()
    return mapOf(
      "X-Monet-Nonce" to nonce,
      "X-Monet-Time" to time.toString(),
      "X-Monet-Session" to "test-session",
      "X-Monet-Signature" to Signing.requestMac(token, "POST", path, nonce, time, body),
      "Content-Type" to "application/json",
    )
  }

  private fun assertSigned(r: Reply) {
    assertEquals(r.sentNonce, r.header("x-monet-nonce"))
    assertTrue(Signing.equalsConstantTime(r.header("x-monet-signature")!!, Signing.responseMac(token, r.sentNonce, r.status, r.bodyBytes)))
  }

  private fun readRunFile(): RunInfo = Json.decodeFromString(RunInfo.serializer(), runFilePath.readText())

  private fun recordsLinkOff() {
    RecordStore.getInstance().linkAllowed = false
  }

  /** Every notification published on the application bus until the test ends. */
  private fun captureNotifications(): List<Notification> {
    val seen = Collections.synchronizedList(ArrayList<Notification>())
    ApplicationManager.getApplication().messageBus.connect(testRootDisposable).subscribe(
      Notifications.TOPIC,
      object : Notifications {
        override fun notify(notification: Notification) {
          seen += notification
        }
      },
    )
    return seen
  }

  /**
   * Everything logged (any level, message, parameters and stack text) while [block] runs. Records reach the root handlers on the
   * platform's log thread, in order, so an end marker logged last is waited for.
   */
  private suspend fun captureLog(block: suspend () -> Unit): String {
    val lines = Collections.synchronizedList(ArrayList<String>())
    val handler = object : Handler() {
      override fun publish(record: LogRecord) {
        lines += buildString {
          append(record.loggerName).append(' ').append(record.message)
          record.parameters?.forEach { append(' ').append(it) }
          record.thrown?.let { append(' ').append(it.stackTraceToString()) }
        }
      }

      override fun flush() {}

      override fun close() {}
    }
    val root = Logger.getLogger("")
    root.addHandler(handler)
    try {
      block()
      val end = "end-marker-${System.nanoTime()}"
      LOG.info(end)
      waitUntil(10.seconds) { synchronized(lines) { lines.any { it.contains(end) } } }
    }
    finally {
      root.removeHandler(handler)
    }
    return synchronized(lines) { lines.joinToString("\n") }
  }
}
