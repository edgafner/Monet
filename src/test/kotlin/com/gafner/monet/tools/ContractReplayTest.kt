package com.gafner.monet.tools

import com.gafner.monet.engine.JobId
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
import kotlinx.serialization.json.int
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
import kotlin.time.Duration.Companion.seconds

/**
 * Replays every recorded request of `connector/contract/` (except Task 17's `signing.json` vectors) against the real link and
 * compares each answer, with job ids, times, stacks, the IDE and our version replaced by placeholders and the work folder by
 * `<work>`. The connector's tests (Task 20) replay the same answers, so both halves agree on the wire.
 *
 * Each file starts from a fresh work folder and empty records; what it needs first (its `given`) is set up here by file name.
 */
class ContractReplayTest : ToolsTestCase() {
  fun testReplaysEveryContractFile() {
    run {
      val files = contractFiles()
      assertEquals(files.map { it.name }.toString(), ToolsDefinition.load().names.size + 3, files.size)
      assertEquals(ToolsDefinition.load().names.map { "tools/$it.json" }.toSet(), files.map { it.name }.filter { it.startsWith("tools/") }.toSet())
      for ((index, file) in files.withIndex()) {
        // No job of an earlier file may still run: it would read this file's paths when it starts.
        for (job in startedJobs) engine.await(JobId(job), 50.seconds)
        service<MonetPathsService>().useForTests(MonetPaths(tmpHome.resolve("c$index"), tmpHome.resolve("c$index-private"), tmpHome.resolve("c$index-config")), testRootDisposable)
        records.loadState(RecordStore.State(linkAllowed = true))
        given(file.name)
        var lastJob: String? = null
        for ((step, exchange) in file.exchanges.withIndex()) {
          val path = exchange.path.replace(JOB, lastJob ?: JOB)
          val reply = post(path, exchange.body.toString())
          val actual = Json.parseToJsonElement(reply.text)
          (actual as? JsonObject)?.get("job")?.jsonPrimitive?.content?.let { lastJob = it }
          val where = "${file.name} exchange ${step + 1}"
          assertEquals("$where: status; answer ${reply.text}", exchange.status, reply.status)
          assertEquals("$where: answer", pretty(normalized(exchange.answer)), pretty(normalized(actual)))
        }
        LinkApproval.getInstance().allow()
      }
    }
  }

  // ---- what each file needs first ----

  private fun given(name: String) {
    when (name) {
      "tools/customization_list.json" -> create("contract-list", "Contract list")
      "tools/customization_create.json" -> Unit
      // Its compile runs for seconds, so the answer is "running"; it ends COMPILE_FAILED and loads nothing.
      "tools/customization_apply.json" -> writeBrokenSource(create("contract-apply", "Contract apply"))
      // The engine runs one job at a time: behind a running job, the new one is "running" (queued) when the tool answers.
      "tools/customization_set_enabled.json", "tools/customization_remove.json" -> {
        val blocker = id("contract-blocker")
        writeBrokenSource(create(blocker.value, "Blocker"))
        startedJobs += engine.submitApply(blocker).value
      }
      "tools/customization_errors.json" -> create("contract-errors", "Contract errors")
      "apply-cutoff-then-list.json" -> {
        id("contract-cutoff")
        writeAction(create("contract-cutoff", "Contract cutoff"), "Contract cutoff", "monet.contract.cutoff")
      }
      "version-mismatch.json" -> Unit
      "not-allowed.json" -> LinkApproval.getInstance().deny()
      else -> fail("no setup for contract file $name: add its `given` here")
    }
  }

  private fun create(id: String, name: String): Path = engine.create(id(id), name, compose = false)

  // ---- contract files ----

  private class Exchange(val path: String, val body: JsonObject, val status: Int, val answer: JsonElement)

  private class ContractFile(val name: String, val exchanges: List<Exchange>)

  /** `tools/<tool>.json` for each tool, then `apply-cutoff-then-list.json`, `version-mismatch.json`, `not-allowed.json`. */
  private fun contractFiles(): List<ContractFile> {
    val dir = Path(requireNotNull(System.getProperty("monet.contractDir")) { "monet.contractDir is not set" })
    val tools = dir.resolve("tools").listDirectoryEntries("*.json").sortedBy { it.name }
    val named = listOf("apply-cutoff-then-list.json", "version-mismatch.json", "not-allowed.json").map { dir.resolve(it) }
    named.forEach { assertTrue("missing $it", it.exists()) }
    return (tools + named).map { read(dir, it) }
  }

  private fun read(dir: Path, file: Path): ContractFile {
    val root = Json.parseToJsonElement(file.readText()).jsonObject
    assertTrue("${file.name} has no given", root["given"] is JsonPrimitive)
    val exchanges = (root["exchanges"] as JsonArray).map { e ->
      val request = e.jsonObject["request"]!!.jsonObject
      val answer = e.jsonObject["answer"]!!.jsonObject
      assertEquals("POST", request["method"]!!.jsonPrimitive.content)
      Exchange(request["path"]!!.jsonPrimitive.content, request["body"]!!.jsonObject, answer["status"]!!.jsonPrimitive.int, answer["body"]!!)
    }
    return ContractFile(file.relativeTo(dir).toString().replace('\\', '/'), exchanges)
  }

  // ---- normalizing ----

  /** [element] with the values that change per run replaced by placeholders (idempotent: a recorded answer has them already). */
  private fun normalized(element: JsonElement): JsonElement {
    val work = workSpellings()
    fun walk(e: JsonElement, key: String?): JsonElement = when {
      key in PLACEHOLDERS && e != JsonNull -> JsonPrimitive(PLACEHOLDERS.getValue(key!!))
      e is JsonObject -> JsonObject(e.mapValues { (k, v) -> walk(v, k) })
      e is JsonArray -> JsonArray(e.map { walk(it, null) })
      e is JsonPrimitive && e.isString -> JsonPrimitive(work.fold(e.content) { text, spelling -> text.replace(spelling, WORK) })
      else -> e
    }
    return walk(element, null)
  }

  /** The current work folder as given and with links resolved, longest first. */
  private fun workSpellings(): List<String> {
    val work = paths.work
    val real = try {
      if (Files.exists(work)) work.toRealPath().toString() else null
    }
    catch (_: IOException) {
      null
    }
    return listOfNotNull(work.toString(), real).distinct().sortedByDescending { it.length }
  }

  private companion object {
    const val JOB = "<job>"
    const val WORK = "<work>"

    val PLACEHOLDERS = mapOf(
      "job" to JOB,
      "lastJob" to JOB,
      "timeMillis" to "<time>",
      "stack" to "<stack>",
      "ide" to "<ide>",
      "pluginVersion" to "<pluginVersion>",
    )
  }
}
