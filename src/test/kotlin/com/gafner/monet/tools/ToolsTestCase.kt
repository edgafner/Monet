package com.gafner.monet.tools

import com.gafner.monet.engine.CustomizationEngine
import com.gafner.monet.engine.CustomizationView
import com.gafner.monet.engine.JobId
import com.gafner.monet.link.LinkApproval
import com.gafner.monet.link.LinkServer
import com.gafner.monet.link.RunInfo
import com.gafner.monet.link.Signing
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.MonetPathsService
import com.gafner.monet.store.RecordStore
import com.gafner.monet.testing.MonetLightTestCase
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.PluginId
import com.intellij.testFramework.common.timeoutRunBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.security.SecureRandom
import java.util.HexFormat
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.io.path.ExperimentalPathApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Base of the tool tests: the real link (started with temp paths, link allowed), the real tool routes ([LinkServer.start]
 * registers them), and a client that signs every request with the run file's token and checks every answer's signature.
 *
 * Records are emptied for each test and put back after it (the record store is an app service). Every job a test starts
 * through [tool] is awaited in [tearDown] before the base class unloads what the test installed.
 */
@OptIn(ExperimentalPathApi::class)
abstract class ToolsTestCase : MonetLightTestCase() {
  protected val engine: CustomizationEngine get() = CustomizationEngine.getInstance()
  protected val server: LinkServer get() = LinkServer.getInstance()
  protected val records: RecordStore get() = service<RecordStore>()
  protected val paths: MonetPaths get() = service<MonetPathsService>().paths

  /** Every job id a tool answer named; [tearDown] waits for each. */
  protected val startedJobs: MutableSet<String> = linkedSetOf()

  /** The gates of [holdQueue]; [releaseQueue] and [tearDown] complete them. */
  private val gates = ArrayList<CompletableDeferred<Unit>>()

  private lateinit var savedRecords: RecordStore.State
  private lateinit var token: ByteArray
  private var port: Int = 0
  private val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
  private val random = SecureRandom()

  override fun setUp() {
    super.setUp()
    savedRecords = records.state
    records.loadState(RecordStore.State())
    LinkApproval.getInstance().allow()
    // A link left running by another test class would keep that class's run file and token.
    server.stop()
    server.start()
    val run = Json.decodeFromString(RunInfo.serializer(), paths.run.resolve("ide-${ProcessHandle.current().pid()}.json").readText())
    token = HexFormat.of().parseHex(run.token)
    port = run.port
  }

  override fun tearDown() {
    try {
      releaseQueue()
      timeoutRunBlocking(300.seconds) {
        // A job the queue forgot (null) ended long ago.
        for (job in startedJobs) engine.awaitOrNull(JobId(job), WAIT_BUDGET)
      }
      server.stop()
      records.loadState(savedRecords)
    }
    finally {
      super.tearDown()
    }
  }

  // ---- the link ----

  protected class Reply(val status: Int, val text: String) {
    val json: JsonObject get() = Json.parseToJsonElement(text).jsonObject
  }

  /** Posts [body] to [path], signed; fails unless the answer is signed for this request. Notes any job id it names. */
  protected fun post(path: String, body: String): Reply {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val nonce = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
    val time = System.currentTimeMillis()
    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
      .header("X-Monet-Nonce", nonce)
      .header("X-Monet-Time", time.toString())
      .header("X-Monet-Session", "tools-test-session")
      .header("X-Monet-Signature", Signing.requestMac(token, "POST", path, nonce, time, bytes))
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
      .build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
    val answer = response.body()
    val signature = response.headers().firstValue("X-Monet-Signature").orElse(null)
    assertNotNull("unsigned answer to $path", signature)
    assertTrue("bad signature on $path", Signing.equalsConstantTime(signature!!, Signing.responseMac(token, nonce, response.statusCode(), answer)))
    val reply = Reply(response.statusCode(), answer.toString(Charsets.UTF_8))
    (runCatching { reply.json["job"]?.jsonPrimitive?.content }.getOrNull())?.let { startedJobs += it }
    return reply
  }

  protected fun toolRaw(name: String, body: String): Reply = post(ToolHandlers.TOOLS_PREFIX + name, body)

  /** A tool's 200 answer. */
  protected fun tool(name: String, body: String): JsonObject =
    toolRaw(name, body).also { assertEquals(it.text, 200, it.status) }.json

  /** A wait's 200 answer. */
  protected fun wait(job: String, maxMs: Long): JsonObject =
    post("${ToolHandlers.JOBS_PREFIX}$job/wait", """{"maxMs":$maxMs}""").also { assertEquals(it.text, 200, it.status) }.json

  /**
   * Waits for [job] the way the connector does: a wait of up to 25 s, repeated while it answers "running", for at most [budget]
   * in all. Returns the last answer.
   */
  protected fun waitDone(job: String, budget: Duration = WAIT_BUDGET): JsonObject {
    val deadline = TimeSource.Monotonic.markNow() + budget
    while (true) {
      val answer = wait(job, 25_000)
      if (answer.str("state") != ToolHandlers.RUNNING || deadline.hasPassedNow()) return answer
    }
  }

  /** Holds the engine's one queue until [releaseQueue]: every job submitted after this is still waiting when its tool answers. */
  protected fun holdQueue() {
    val gate = CompletableDeferred<Unit>()
    gates += gate
    startedJobs += engine.holdQueueForTests(gate).value
  }

  protected fun releaseQueue() {
    gates.forEach { it.complete(Unit) }
  }

  protected fun state(protocol: Int, pluginVersion: String = ownVersion()): JsonObject =
    post(LinkServer.STATE_PATH, buildJsonObject { put("protocol", protocol); put("pluginVersion", pluginVersion) }.toString())
      .also { assertEquals(it.text, 200, it.status) }.json

  protected fun list(): List<CustomizationView> =
    WIRE.decodeFromJsonElement(ListSerializer(CustomizationView.serializer()), tool("customization_list", "{}")["customizations"]!!.jsonArray)

  protected fun ownVersion(): String = PluginManagerCore.getPlugin(PluginId.getId("com.gafner.monet"))!!.version

  // ---- customizations ----

  /** The id [value], whose plugin [tearDown] unloads. */
  protected fun id(value: String): CustomizationId = CustomizationId.parse(value)!!.also { testPluginIds += it.pluginId }

  /** Replaces `plugin.xml` and `src/` of [src] with one action [actionId] (class `t.Say`) named [name]. */
  protected fun writeAction(src: Path, name: String, actionId: String, extraSources: Map<String, String> = emptyMap()) {
    src.resolve("plugin.xml").writeText(
      """
      <idea-plugin>
        <name>$name</name>
        <dependencies><plugin id="com.intellij.modules.platform"/></dependencies>
        <actions><action id="$actionId" class="t.Say" text="Say"/></actions>
      </idea-plugin>
      """.trimIndent(),
    )
    writeSources(src, mapOf("t/Say.kt" to SAY_KT) + extraSources)
  }

  /** A `src/` whose only file does not compile: its apply runs the compiler (seconds) and ends COMPILE_FAILED, loading nothing. */
  protected fun writeBrokenSource(src: Path) {
    writeSources(src, mapOf("t/Broken.kt" to "package t\n\nfun broken(): Int = \"not an int\"\n"))
  }

  protected fun writeSources(src: Path, sources: Map<String, String>) {
    val dir = src.resolve("src")
    dir.deleteRecursively()
    dir.createDirectories()
    for ((rel, text) in sources) dir.resolve(rel).also { it.parent.createDirectories() }.writeText(text)
  }

  protected fun JsonObject.str(key: String): String = need(key, this[key]).jsonPrimitive.content

  protected fun JsonObject.obj(key: String): JsonObject = need(key, this[key]).jsonObject

  private fun <T : Any> need(what: String, value: T?): T = value ?: throw AssertionError("$what is missing")

  protected companion object {
    val WIRE: Json = Json { ignoreUnknownKeys = false }

    /** How long a test waits for one job in all (spec: no limit on a job; a loaded CI runner is slow). */
    val WAIT_BUDGET: Duration = 120.seconds

    val SAY_KT: String = """
      package t

      import com.intellij.openapi.actionSystem.AnAction
      import com.intellij.openapi.actionSystem.AnActionEvent

      class Say : AnAction() {
        override fun actionPerformed(e: AnActionEvent) {}
      }
    """.trimIndent()

    /** [element] with its string form; for failure messages. */
    fun pretty(element: JsonElement): String = Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), element)
  }
}
