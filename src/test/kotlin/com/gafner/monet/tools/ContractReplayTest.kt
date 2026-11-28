package com.gafner.monet.tools

import com.gafner.monet.engine.JobId
import com.gafner.monet.engine.JobState
import com.gafner.monet.link.LinkApproval
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.MonetPathsService
import com.gafner.monet.store.RecordStore
import com.intellij.openapi.components.service
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.writeText
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Replays every recorded request of `connector/contract/` (except Task 17's `signing.json` vectors and the rules file
 * `placeholders.json`) against the real link and compares each answer after both are normalized by the rules of
 * `placeholders.json`, the one definition the connector's tests (Task 20) read too, so both halves agree on the wire.
 *
 * Each file starts from a fresh work folder and empty records; what it needs first (its `given`) is set up here by file name.
 * Files whose first answer must be "running" hold the engine's queue with a gate the test owns ([holdQueue]); it is released
 * at the end of the file, or by [beforeExchange] where the file needs the job to run.
 */
class ContractReplayTest : ToolsTestCase() {
  fun testReplaysEveryContractFile() {
    runWithin(300.seconds) {
      val rules = placeholderRules()
      val files = contractFiles()
      assertEquals(files.map { it.name }.toString(), ToolsDefinition.load().names.size + NAMED_FILES.size, files.size)
      assertEquals(ToolsDefinition.load().names.map { "tools/$it.json" }.toSet(), files.map { it.name }.filter { it.startsWith("tools/") }.toSet())
      for ((index, file) in files.withIndex()) {
        // No job of an earlier file may still run: it would read this file's paths when it starts.
        for (job in startedJobs) engine.awaitOrNull(JobId(job), WAIT_BUDGET)
        service<MonetPathsService>().useForTests(MonetPaths(tmpHome.resolve("c$index"), tmpHome.resolve("c$index-private"), tmpHome.resolve("c$index-config")), testRootDisposable)
        records.loadState(RecordStore.State(linkAllowed = true))
        given(file.name)
        val seen = HashMap<String, String>()
        for ((step, exchange) in file.exchanges.withIndex()) {
          beforeExchange(file.name, step)
          val path = rules.filter { it.inRequestPath }.fold(exchange.path) { p, rule -> seen[rule.placeholder]?.let { p.replace(rule.placeholder, it) } ?: p }
          val deadline = TimeSource.Monotonic.markNow() + WAIT_BUDGET
          var reply = post(path, exchange.body.toString())
          while (exchange.repeatWhileRunning && reply.status == 200 && reply.json["state"]?.jsonPrimitive?.content == ToolHandlers.RUNNING &&
                 !deadline.hasPassedNow()) {
            reply = post(path, exchange.body.toString())
          }
          val actual = Json.parseToJsonElement(reply.text)
          for (rule in rules.filter { it.inRequestPath }) lastValueOf(actual, rule.keys.first())?.let { seen[rule.placeholder] = it }
          val where = "${file.name} exchange ${step + 1}"
          assertEquals("$where: status; answer ${reply.text}", exchange.status, reply.status)
          assertEquals("$where: answer", pretty(normalized(exchange.answer, rules)), pretty(normalized(actual, rules)))
        }
        releaseQueue()
        LinkApproval.getInstance().allow()
      }
    }
  }

  // ---- what each file needs first ----

  private suspend fun given(name: String) {
    when (name) {
      "tools/customization_list.json" -> create("contract-list", "Contract list")
      "tools/customization_create.json" -> Unit
      // Released at the end of the file; it then ends COMPILE_FAILED and loads nothing.
      "tools/customization_apply.json" -> {
        writeBrokenSource(create("contract-apply", "Contract apply"))
        holdQueue()
      }
      "tools/customization_set_enabled.json", "tools/customization_remove.json" -> holdQueue()
      "tools/customization_errors.json" -> create("contract-errors", "Contract errors")
      "apply-cutoff-then-list.json" -> {
        id("contract-cutoff")
        writeAction(create("contract-cutoff", "Contract cutoff"), "Contract cutoff", "monet.contract.cutoff")
        holdQueue()
      }
      "apply-attaches.json" -> {
        val id = id("contract-attach")
        create(id.value, "Contract attach").resolve("plugin.xml").writeText(
          """<idea-plugin require-restart="true"><name>Contract attach</name>""" +
            """<dependencies><plugin id="com.intellij.modules.platform"/></dependencies></idea-plugin>""",
        )
        val job = engine.submitApply(id)
        startedJobs += job.value
        assertIs<JobState.Done>(engine.await(job, WAIT_BUDGET))
      }
      "create-exists.json" -> create("contract-exists", "Contract exists")
      "bad-input.json", "unknown-job.json", "version-mismatch.json" -> Unit
      "not-allowed.json" -> LinkApproval.getInstance().deny()
      else -> fail("no setup for contract file $name: add its `given` here")
    }
  }

  /** What happens in the IDE between two exchanges of a file ([step] is the index of the exchange about to be sent). */
  private fun beforeExchange(name: String, step: Int) {
    // The cut-off wait (exchange 2) has been answered "running": now the apply may run, and exchange 3 waits for it.
    if (name == "apply-cutoff-then-list.json" && step == 2) releaseQueue()
  }

  private fun create(id: String, name: String): Path = engine.create(id(id), name, compose = false)

  // ---- contract files ----

  private class Exchange(val path: String, val body: JsonObject, val repeatWhileRunning: Boolean, val status: Int, val answer: JsonElement)

  private class ContractFile(val name: String, val exchanges: List<Exchange>)

  private fun contractDir(): Path = Path(requireNotNull(System.getProperty("monet.contractDir")) { "monet.contractDir is not set" })

  /** `tools/<tool>.json` for each tool, then [NAMED_FILES]. */
  private fun contractFiles(): List<ContractFile> {
    val dir = contractDir()
    val tools = dir.resolve("tools").listDirectoryEntries("*.json").sortedBy { it.name }
    val named = NAMED_FILES.map { dir.resolve(it) }
    named.forEach { assertTrue("missing $it", it.exists()) }
    // Every other file at the top is one of ours or a known non-replay file: a new contract file must be listed.
    val others = dir.listDirectoryEntries("*.json").map { it.name }.toSet() - NAMED_FILES.toSet() - setOf("signing.json", "placeholders.json")
    assertTrue("contract files not replayed: $others", others.isEmpty())
    return (tools + named).map { read(dir, it) }
  }

  private fun read(dir: Path, file: Path): ContractFile {
    val root = Json.parseToJsonElement(file.readText()).jsonObject
    assertTrue("${file.name} has no given", root["given"] is JsonPrimitive)
    val exchanges = (root["exchanges"] as JsonArray).map { e ->
      val request = e.jsonObject["request"]!!.jsonObject
      val answer = e.jsonObject["answer"]!!.jsonObject
      assertEquals("POST", request["method"]!!.jsonPrimitive.content)
      Exchange(
        request["path"]!!.jsonPrimitive.content,
        request["body"]!!.jsonObject,
        e.jsonObject["repeatWhileRunning"]?.jsonPrimitive?.boolean ?: false,
        answer["status"]!!.jsonPrimitive.int,
        answer["body"]!!,
      )
    }
    return ContractFile(file.relativeTo(dir).toString().replace('\\', '/'), exchanges)
  }

  // ---- normalizing, by the rules of placeholders.json ----

  private class Rule(val placeholder: String, val keys: List<String>, val under: String?, val inStrings: String?, val inRequestPath: Boolean)

  private fun placeholderRules(): List<Rule> {
    val root = Json.parseToJsonElement(contractDir().resolve("placeholders.json").readText()).jsonObject
    return root["placeholders"]!!.jsonArray.map { it.jsonObject }.map { r ->
      Rule(
        placeholder = r["placeholder"]!!.jsonPrimitive.content,
        keys = (r["keys"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
        under = r["under"]?.jsonPrimitive?.content,
        inStrings = r["inStrings"]?.jsonPrimitive?.content,
        inRequestPath = r["inRequestPath"]?.jsonPrimitive?.boolean ?: false,
      ).also { rule ->
        assertTrue("${rule.placeholder}: a rule needs keys or inStrings", rule.keys.isNotEmpty() || rule.inStrings != null)
        assertTrue("${rule.placeholder}: inRequestPath needs keys", !rule.inRequestPath || rule.keys.isNotEmpty())
      }
    }
  }

  /** [element] with the values that change per run replaced (idempotent: a recorded answer has the placeholders already). */
  private fun normalized(element: JsonElement, rules: List<Rule>): JsonElement {
    val folders = rules.filter { it.inStrings != null }.map { it.placeholder to spellingsOf(it.inStrings!!) }
    fun walk(e: JsonElement, key: String?, parentKey: String?): JsonElement {
      val byKey = rules.firstOrNull { key != null && key in it.keys && (it.under == null || it.under == parentKey) }
      return when {
        byKey != null && e != JsonNull -> JsonPrimitive(byKey.placeholder)
        e is JsonObject -> JsonObject(e.mapValues { (k, v) -> walk(v, k, key) })
        e is JsonArray -> JsonArray(e.map { walk(it, null, null) })
        e is JsonPrimitive && e.isString ->
          JsonPrimitive(folders.fold(e.content) { text, (placeholder, spellings) -> spellings.fold(text) { t, s -> t.replace(s, placeholder) } })
        else -> e
      }
    }
    return walk(element, null, null)
  }

  /** The folder a rule's `inStrings` names, as given and with links resolved, longest first. */
  private fun spellingsOf(source: String): List<String> {
    val folder = when (source) {
      "workFolder" -> paths.work
      else -> throw AssertionError("placeholders.json names an unknown folder: $source")
    }
    val real = try {
      if (Files.exists(folder)) folder.toRealPath().toString() else null
    }
    catch (_: IOException) {
      null
    }
    return listOfNotNull(folder.toString(), real).distinct().sortedByDescending { it.length }
  }

  /** The last string value of [key] in [element], depth first. */
  private fun lastValueOf(element: JsonElement, key: String): String? = when (element) {
    is JsonObject -> element.entries.mapNotNull { (k, v) ->
      lastValueOf(v, key) ?: (v as? JsonPrimitive)?.takeIf { k == key && it.isString }?.content
    }.lastOrNull()
    is JsonArray -> element.mapNotNull { lastValueOf(it, key) }.lastOrNull()
    else -> null
  }

  private companion object {
    val NAMED_FILES = listOf(
      "apply-cutoff-then-list.json", "apply-attaches.json", "create-exists.json", "bad-input.json", "unknown-job.json",
      "version-mismatch.json", "not-allowed.json",
    )
  }
}
