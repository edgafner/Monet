package com.gafner.monet.tools

import com.gafner.monet.engine.CustomizationEngine
import com.gafner.monet.engine.CustomizationView
import com.gafner.monet.engine.JobId
import com.gafner.monet.engine.JobState
import com.gafner.monet.engine.Report
import com.gafner.monet.gateway.AttributedError
import com.gafner.monet.link.Answer
import com.gafner.monet.link.Call
import com.gafner.monet.link.LinkServer
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.InsecureFolderException
import com.gafner.monet.store.MonetPathsService
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.openapi.components.service
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.FileAlreadyExistsException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The core tools over the link (spec §7.1, §7.2), on [CustomizationEngine]. Registers on a [LinkServer]:
 *
 * - `POST /v1/state`: [StateRoute], with the protocol of [ToolsDefinition].
 * - `POST /v1/tools/<name>` for each of [names], with the tool's input as the body (`tools.json` holds each input schema):
 *   - `customization_list` `{}` → `{ customizations: [CustomizationView] }`
 *   - `customization_create` `{ id, name, compose? }` → `{ id, path }` (409 when the folder exists, or when the work folder is
 *     not safe to use: then the text names the folder and the `chmod` that fixes it)
 *   - `customization_apply` `{ id }`, `customization_set_enabled` `{ id, enabled }`, `customization_remove` `{ id, everywhere? }`
 *     start an engine job and answer at once with `{ job, state, report? }` (see the wait below)
 *   - `customization_errors` `{ id }` → `{ id, errors: [AttributedError] }`
 * - `POST /v1/jobs/<job>/wait` `{ maxMs? }` → `{ job, state, report? }` after the job ended or after `min(maxMs, waitCap)`
 *   (no `maxMs`: [waitCap]). `state` is `"running"` (queued or running: the caller only needs "not done yet") or `"done"`,
 *   which carries the [Report]. A cut-off wait never stops the job. A job the engine no longer knows is a 404.
 *
 * A body that does not fit the tool (unknown field, wrong type, invalid id) is a 400 whose text names the rule, never the
 * value that broke it. Answers are compact JSON; field names are the Kotlin property names of the engine's DTOs, and every
 * field is sent, defaults and nulls included (`connector/contract/` records them).
 */
class ToolHandlers(private val engine: CustomizationEngine, private val waitCap: Duration = 25.seconds) {
  /** One tool: the input fields it takes (any other is refused) and what it does with a body that has only those. */
  private class Tool(val fields: Set<String>, val handler: suspend (JsonObject) -> Answer)

  private val tools: Map<String, Tool> = linkedMapOf(
    "customization_list" to Tool(emptySet(), ::list),
    "customization_create" to Tool(setOf("id", "name", "compose"), ::create),
    "customization_apply" to Tool(setOf("id"), ::apply),
    "customization_set_enabled" to Tool(setOf("id", "enabled"), ::setEnabled),
    "customization_remove" to Tool(setOf("id", "everywhere"), ::remove),
    "customization_errors" to Tool(setOf("id"), ::errors),
  )

  /** The tools this serves; [register] refuses to serve any other set than that of `tools.json`. */
  val names: List<String> get() = tools.keys.toList()

  /** The input fields each tool takes; a test checks each against its `properties` in `tools.json`. */
  val inputFields: Map<String, Set<String>> get() = tools.mapValues { it.value.fields }

  /**
   * Registers the state route, one route per tool and the job prefix on [server] (replacing earlier routes of those paths).
   *
   * @throws IllegalStateException when the tools served here are not exactly those of `tools.json`
   */
  fun register(server: LinkServer) {
    val definition = ToolsDefinition.load()
    check(definition.names.toSet() == tools.keys) { "tools.json names ${definition.names}, the IDE serves ${tools.keys}" }
    val state = StateRoute(definition.protocol, ::ownVersion, ::ideInfo)
    server.route(LinkServer.STATE_PATH) { state.answer(it) }
    for ((name, tool) in tools) {
      server.route(TOOLS_PREFIX + name) { call ->
        refusingBadInput {
          call.body.only(tool.fields)
          tool.handler(call.body)
        }
      }
    }
    server.route(JOBS_PREFIX) { call -> refusingBadInput { wait(call) } }
  }

  // ---- tools ----

  @Suppress("UNUSED_PARAMETER")
  private suspend fun list(body: JsonObject): Answer {
    val views = withContext(Dispatchers.IO) { engine.list() }
    return ok(buildJsonObject { put("customizations", JSON.encodeToJsonElement(ListSerializer(CustomizationView.serializer()), views)) })
  }

  private suspend fun create(body: JsonObject): Answer {
    val id = body.id()
    val name = body.string("name") ?: throw BadInput("name is required: the name shown in the IDE")
    if (name.isBlank()) throw BadInput("name must not be blank")
    val compose = body.boolean("compose") ?: false
    val dir = try {
      withContext(Dispatchers.IO) { engine.create(id, name, compose) }
    }
    catch (_: FileAlreadyExistsException) {
      return Answer(409, error("a customization with this id exists already; call customization_list"))
    }
    catch (e: InsecureFolderException) {
      // The work folder is not safe to use: nothing was created. The text says which folder and the chmod that fixes it.
      return Answer(409, error(service<MonetPathsService>().paths.adviceFor(e)))
    }
    return ok(buildJsonObject {
      put("id", id.value)
      put("path", dir.toString())
    })
  }

  private suspend fun apply(body: JsonObject): Answer {
    return started(engine.submitApply(body.id()))
  }

  private suspend fun setEnabled(body: JsonObject): Answer {
    val id = body.id()
    val enabled = body.boolean("enabled") ?: throw BadInput("enabled is required: true or false")
    return started(if (enabled) engine.submitEnable(id) else engine.submitDisable(id))
  }

  private suspend fun remove(body: JsonObject): Answer {
    val id = body.id()
    return started(engine.submitRemove(id, body.boolean("everywhere") ?: false))
  }

  private suspend fun errors(body: JsonObject): Answer {
    val id = body.id()
    val errors = withContext(Dispatchers.IO) { engine.errors(id) }
    return ok(buildJsonObject {
      put("id", id.value)
      put("errors", JSON.encodeToJsonElement(ListSerializer(AttributedError.serializer()), errors))
    })
  }

  // ---- jobs ----

  /** The answer of a tool that started [job]: its state right now, without waiting. */
  private suspend fun started(job: JobId): Answer = jobAnswer(job, Duration.ZERO)

  private suspend fun wait(call: Call): Answer {
    val rest = call.path.removePrefix(JOBS_PREFIX)
    val job = WAIT_PATH.matchEntire(rest)?.groupValues?.get(1) ?: return Answer(404, error("no such path"))
    call.body.only(setOf("maxMs"))
    val max = when (val raw = call.body["maxMs"]) {
      null -> waitCap
      else -> {
        val ms = (raw as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        if (ms == null || ms < 0) throw BadInput("maxMs must be a whole number of milliseconds, 0 or more")
        minOf(ms.milliseconds, waitCap)
      }
    }
    return jobAnswer(JobId(job), max)
  }

  private suspend fun jobAnswer(job: JobId, max: Duration): Answer {
    val state = engine.awaitOrNull(job, max) ?: return Answer(404, error(UNKNOWN_JOB))
    return ok(buildJsonObject {
      put("job", job.value)
      when (state) {
        is JobState.Done -> {
          put("state", DONE)
          put("report", JSON.encodeToJsonElement(Report.serializer(), state.report))
        }
        JobState.Queued, JobState.Running -> put("state", RUNNING)
      }
    })
  }

  // ---- input ----

  private class BadInput(message: String) : Exception(message)

  private suspend fun refusingBadInput(block: suspend () -> Answer): Answer =
    try {
      block()
    }
    catch (e: BadInput) {
      Answer(400, error(e.message ?: "bad input"))
    }

  /** Refuses a field other than [fields]; names the allowed ones, never the one sent. */
  private fun JsonObject.only(fields: Set<String>) {
    if (keys.all { it in fields }) return
    throw BadInput(if (fields.isEmpty()) "this takes no fields" else "unknown field; the fields are: ${fields.joinToString()}")
  }

  private fun JsonObject.id(): CustomizationId {
    val raw = string("id") ?: throw BadInput("id is required: $ID_RULE")
    return CustomizationId.parse(raw) ?: throw BadInput("invalid id: $ID_RULE")
  }

  /** The string [field], or null when absent. */
  private fun JsonObject.string(field: String): String? {
    val value = this[field] ?: return null
    return (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw BadInput("$field must be a string")
  }

  /** The boolean [field], or null when absent. */
  private fun JsonObject.boolean(field: String): Boolean? {
    val value = this[field] ?: return null
    return (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: throw BadInput("$field must be true or false")
  }

  // ---- helpers ----

  private fun ok(body: JsonElement) = Answer(200, body)

  private fun error(text: String) = buildJsonObject { put("error", text) }

  private fun ownVersion(): String = engine.ownVersion()

  private fun ideInfo(): StateIde {
    val app = ApplicationInfo.getInstance()
    return StateIde(ApplicationNamesInfo.getInstance().fullProductName, app.fullVersion, app.build.asString())
  }

  companion object {
    const val TOOLS_PREFIX: String = "/v1/tools/"
    const val JOBS_PREFIX: String = "/v1/jobs/"
    const val RUNNING: String = "running"
    const val DONE: String = "done"
    const val ID_RULE: String = "1 to 40 lowercase letters, digits and hyphens, starting and ending with a letter or digit"
    const val UNKNOWN_JOB: String = "unknown job: it is from an earlier IDE start or finished long ago; call customization_list"
    private val WAIT_PATH = Regex("^([A-Za-z0-9._~-]+)/wait$")

    /** Every field is sent, defaults and nulls included, so the wire shape never depends on a value. */
    private val JSON = Json {
      encodeDefaults = true
      explicitNulls = true
    }
  }
}
