package com.gafner.monet.link

import com.gafner.monet.engine.CustomizationEngine
import com.gafner.monet.store.MonetPathsService
import com.gafner.monet.tools.ToolHandlers
import com.gafner.monet.store.RecordStore
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.future.asCompletableFuture
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

private val LOG = logger<LinkServer>()

/**
 * One request that passed the rules. [path] is the request path (a prefix route such as `/v1/jobs/` reads the rest of it);
 * [body] is the request's JSON object (empty for an empty body).
 */
data class Call(val session: String, val body: JsonObject, val path: String = "")

/** A route's answer. The server adds `X-Monet-Nonce` and `X-Monet-Signature`; [headers] cannot replace those. */
data class Answer(val status: Int, val body: JsonElement, val headers: Map<String, String> = emptyMap())

/**
 * The IDE side of the link (spec §7.2): an HTTP server of the JDK on `127.0.0.1`, port 0, with its own pool of [POOL_SIZE] threads
 * named `Monet-link-<n>` (never the UI thread), and the run file in the private folder.
 *
 * Every request must pass [RequestRules] (one [NonceCache] per start, the same clock for both). Requests that pass get a signed
 * answer: the route's, or the server's own 403 for any path but `/v1/state` while the link is not allowed, 404 for a path no route
 * matches, 405 for a method other than POST, 400 for a body that is not a JSON object, 503/500 when the route took longer than
 * [ROUTE_LIMIT_SECONDS] or failed. A request that does not pass the rules (or is malformed before they can run: a query, an odd
 * path, a body over 1 MiB) gets a plain, unsigned refusal: only an answer to an authenticated request is signed, so a stranger
 * gets no signature for a nonce of its choice. No answer echoes a request header; the token and signatures are never logged.
 *
 * The server, its threads and the run file are released by [stop], by [applyApproval] when the link is switched off, and by
 * [dispose] (our plugin's unload).
 */
@Service(Service.Level.APP)
class LinkServer(private val cs: CoroutineScope) : Disposable {
  private class Running(
    val server: HttpServer,
    val executor: ExecutorService,
    val port: Int,
    val token: ByteArray,
    val tokenHex: String,
    val rules: RequestRules,
    val runFile: RunFile,
    val startedAt: Long,
  )

  private val lock = Any()

  /** Guarded by [lock]. */
  private var running: Running? = null

  private val routes = ConcurrentHashMap<String, suspend (Call) -> Answer>()

  /** Taken when the service starts: the start time when the OS does not tell this process's own. */
  private val serviceStartedAt = System.currentTimeMillis()

  private val random = SecureRandom()

  /** The port while the link is running, else null. */
  val port: Int? get() = synchronized(lock) { running?.port }

  /** @throws IllegalStateException when the link is not running */
  fun boundAddress(): InetSocketAddress = synchronized(lock) { checkNotNull(running) { "the link is not running" }.server.address }

  /**
   * Registers [handler] for [path]: a path ending in `/` matches every path that starts with it, itself included (the longest such
   * prefix wins), any other path only itself; an exact route wins over a prefix. A later route for the same path replaces the
   * earlier one. Kept until [stop].
   */
  fun route(path: String, handler: suspend (Call) -> Answer) {
    require(path.startsWith("/")) { "a route path starts with /" }
    routes[path] = handler
  }

  /**
   * Starts the link unless it is running or switched off (`linkAllowed == false`): sweeps stale run files, binds, registers the
   * tool routes ([ToolHandlers]), writes the run file with a new token. Throws when it cannot (then nothing is left running).
   */
  fun start() {
    synchronized(lock) {
      if (running != null) return
      if (records().linkAllowed == false) return
      val paths = service<MonetPathsService>().paths
      val runFile = RunFile(paths)
      try {
        runFile.sweepStale(RunFile::processAlive)
      }
      catch (e: IOException) {
        LOG.info("cannot sweep the run folder", e)
      }
      val tokenBytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
      val tokenHex = HexFormat.of().formatHex(tokenBytes)
      val clock: () -> Long = System::currentTimeMillis
      val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
      // From here on the socket is open: anything thrown releases it and the pool, and leaves the run folder as it was.
      var executor: ExecutorService? = null
      val state = try {
        val pool = Executors.newFixedThreadPool(POOL_SIZE, NamedThreads()).also { executor = it }
        val port = server.address.port
        val startedAt = ProcessHandle.current().info().startInstant().map { it.toEpochMilli() }.orElse(serviceStartedAt)
        val ready = Running(server, pool, port, tokenBytes, tokenHex, RequestRules(port, tokenBytes, NonceCache(clock = clock), clock), runFile, startedAt)
        server.executor = pool
        server.createContext("/") { exchange -> handle(ready, exchange) }
        // The real routes (state, tools, jobs), after the bind and before the first request can arrive.
        ToolHandlers(CustomizationEngine.getInstance()).register(this)
        server.start()
        runFile.write(runInfo(ready, projectPaths(null, null)))
        ready
      }
      catch (t: Throwable) {
        releaseAfterFailedStart(server, executor)
        throw t
      }
      running = state
      LOG.info("Monet link listening on 127.0.0.1:${state.port}")
    }
  }

  /** Stops listening, stops the threads, removes the run file and clears every route. */
  fun stop() {
    synchronized(lock) {
      routes.clear()
      val state = running ?: return
      running = null
      release(state, removeRunFile = true)
      LOG.info("Monet link stopped")
    }
  }

  /** Follows the user's say: switched off (`false`) stops the link and removes the run file; otherwise starts it if needed. */
  fun applyApproval() {
    if (records().linkAllowed == false) stop() else start()
  }

  /** Rewrites the run file with the open projects (plus [including], minus [excluding]) while the link is running. */
  fun refreshProjects(including: Project? = null, excluding: Project? = null) {
    synchronized(lock) {
      val state = running ?: return
      try {
        state.runFile.rewrite(runInfo(state, projectPaths(including, excluding)))
      }
      catch (e: IOException) {
        LOG.warn("cannot rewrite the run file", e)
      }
    }
  }

  override fun dispose() {
    stop()
  }

  // ---- requests ----

  private fun handle(state: Running, exchange: HttpExchange) {
    try {
      val method = exchange.requestMethod
      val uri = exchange.requestURI
      val path = uri.rawPath ?: ""
      if (uri.rawQuery != null || uri.rawFragment != null || !PATH.matches(path) || path.split('/').any { it == "." || it == ".." }) {
        return plain(exchange, 400, "bad path")
      }
      val declared = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
      if (declared != null && declared > MAX_BODY) return plain(exchange, 413, "body too large")
      val body = exchange.requestBody.readNBytes(MAX_BODY + 1)
      if (body.size > MAX_BODY) return plain(exchange, 413, "body too large")

      when (val result = state.rules.check(method, path, exchange.requestHeaders, body)) {
        is RuleResult.Refused -> plain(exchange, result.status, result.reason)
        is RuleResult.Ok -> signed(state, exchange, result.nonce, answer(method, path, result.session, body))
      }
    }
    catch (e: IOException) {
      LOG.debug("link exchange failed", e)
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ProcessCanceledException) throw e
      LOG.warn("link exchange failed", e)
    }
    finally {
      exchange.close()
    }
  }

  /** The answer to a request that passed the rules. Runs on a link thread; waits for the route at most [ROUTE_LIMIT_SECONDS]. */
  private fun answer(method: String, path: String, session: String, body: ByteArray): Answer {
    if (method != "POST") return error(405, "use POST")
    val approval = LinkApproval.getInstance()
    if (!approval.allowed) {
      // Spec §7.3: an authenticated request while the user has not said yes (or said "Not now") asks at the moment of need.
      approval.askWhenNeeded()
      if (path != STATE_PATH) return Answer(403, buildJsonObject { put("link", WAITING) })
    }
    else {
      approval.noteSession(session)
    }
    val json = if (body.isEmpty()) JsonObject(emptyMap()) else try {
      Json.parseToJsonElement(body.toString(Charsets.UTF_8)) as? JsonObject
    }
    catch (_: IllegalArgumentException) {
      null
    }
    if (json == null) return error(400, "the body must be a JSON object")
    val handler = routeFor(path) ?: return error(404, "no such path")
    val deferred = cs.async(Dispatchers.Default + CoroutineName("monet-link $path")) { handler(Call(session, json, path)) }
    return try {
      deferred.asCompletableFuture().get(ROUTE_LIMIT_SECONDS, TimeUnit.SECONDS)
    }
    catch (_: TimeoutException) {
      error(503, "the IDE took too long to answer")
    }
    catch (_: InterruptedException) {
      // The link is stopping (shutdownNow).
      Thread.currentThread().interrupt()
      error(503, "the link is stopping")
    }
    catch (e: ExecutionException) {
      val cause = e.cause
      if (cause is CancellationException) {
        error(503, "the link is stopping")
      }
      else {
        LOG.warn("link route $path failed", cause)
        error(500, "internal error in the IDE")
      }
    }
    catch (_: CancellationException) {
      // The future itself was cancelled (our scope is going away): answer, do not cancel the link thread.
      error(503, "the link is stopping")
    }
    finally {
      if (!deferred.isCompleted) deferred.cancel()
    }
  }

  private fun routeFor(path: String): (suspend (Call) -> Answer)? {
    routes[path]?.let { return it }
    return routes.entries.filter { it.key.endsWith("/") && path.startsWith(it.key) }.maxByOrNull { it.key.length }?.value
  }

  private fun signed(state: Running, exchange: HttpExchange, nonce: String, answer: Answer) {
    val bytes = Json.encodeToString(JsonElement.serializer(), answer.body).toByteArray(Charsets.UTF_8)
    val headers = exchange.responseHeaders
    for ((name, value) in answer.headers) {
      val lower = name.lowercase()
      if (lower.startsWith("x-monet-") || lower == "content-length" || lower == "content-type") continue
      headers.set(name, value)
    }
    headers.set("Content-Type", "application/json; charset=utf-8")
    headers.set("X-Monet-Nonce", nonce)
    headers.set("X-Monet-Signature", Signing.responseMac(state.token, nonce, answer.status, bytes))
    send(exchange, answer.status, bytes)
  }

  /** An unsigned refusal with a fixed text (never a request value). */
  private fun plain(exchange: HttpExchange, status: Int, reason: String) {
    val bytes = Json.encodeToString(JsonElement.serializer(), buildJsonObject { put("error", reason) }).toByteArray(Charsets.UTF_8)
    exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
    send(exchange, status, bytes)
  }

  private fun send(exchange: HttpExchange, status: Int, bytes: ByteArray) {
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }

  private fun error(status: Int, text: String) = Answer(status, buildJsonObject { put("error", text) })

  // ---- helpers ----

  /** Under [lock]. */
  private fun release(state: Running, removeRunFile: Boolean) {
    state.server.stop(0)
    state.executor.shutdownNow()
    try {
      if (!state.executor.awaitTermination(2, TimeUnit.SECONDS)) LOG.warn("link threads still running after stop")
    }
    catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
    }
    if (removeRunFile) {
      try {
        state.runFile.remove()
      }
      catch (e: IOException) {
        LOG.warn("cannot remove the run file", e)
      }
    }
  }

  /** Closes the socket of a server that may not have started, and stops the pool if there is one. Never throws. */
  private fun releaseAfterFailedStart(server: HttpServer, executor: ExecutorService?) {
    try {
      server.stop(0)
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ProcessCanceledException) throw e
      LOG.debug("closing the link socket after a failed start", e)
    }
    executor?.shutdownNow()
  }

  private fun runInfo(state: Running, projects: List<String>): RunInfo {
    val app = ApplicationInfo.getInstance()
    return RunInfo(
      protocol = PROTOCOL,
      host = HOST,
      port = state.port,
      token = state.tokenHex,
      ide = IdeInfo(
        name = ApplicationNamesInfo.getInstance().fullProductName,
        version = app.fullVersion,
        build = app.build.asString(),
        pid = ProcessHandle.current().pid(),
        startedAt = state.startedAt,
        configDir = PathManager.getConfigDir().toString(),
        pluginsDir = PathManager.getPluginsDir().toString(),
      ),
      pluginVersion = CustomizationEngine.getInstance().ownVersion(),
      projects = projects,
    )
  }

  private fun projectPaths(including: Project?, excluding: Project?): List<String> {
    val open = ProjectManager.getInstanceIfCreated()?.openProjects?.toList().orEmpty()
    return (open + listOfNotNull(including))
      .filter { it !== excluding && !it.isDisposed && !it.isDefault }
      .mapNotNull { it.basePath }
      .distinct()
  }

  private fun records(): RecordStore = service<RecordStore>()

  private class NamedThreads : ThreadFactory {
    private val count = AtomicInteger()

    override fun newThread(r: Runnable): Thread = Thread(r, "Monet-link-${count.incrementAndGet()}").apply { isDaemon = true }
  }

  companion object {
    const val PROTOCOL: Int = 1
    const val HOST: String = "127.0.0.1"
    const val STATE_PATH: String = "/v1/state"
    const val WAITING: String = "waiting for approval in the IDE"
    private const val TOKEN_BYTES = 32
    private const val POOL_SIZE = 4
    private const val MAX_BODY = 1 shl 20
    private const val ROUTE_LIMIT_SECONDS = 30L
    private val PATH = Regex("^/[A-Za-z0-9._~/-]*$")

    fun getInstance(): LinkServer = service()

    fun getInstanceIfCreated(): LinkServer? = ApplicationManager.getApplication().getServiceIfCreated(LinkServer::class.java)
  }
}
