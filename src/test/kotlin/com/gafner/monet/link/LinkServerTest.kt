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
  private fun call(path: String, body: ByteArray = stateBody(), key: ByteArray = token): Reply {
    val nonce = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
    val time = System.currentTimeMillis()
    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
      .header("X-Monet-Nonce", nonce)
      .header("X-Monet-Time", time.toString())
      .header("X-Monet-Session", "test-session")
      .header("X-Monet-Signature", Signing.requestMac(key, "POST", path, nonce, time, body))
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofByteArray(body))
      .build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
    return Reply(response.statusCode(), response.headers().map(), response.body(), nonce)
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
