package com.gafner.monet.tools

import com.gafner.monet.link.LinkServer
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.MonetPathsService
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.Path
import kotlin.io.path.readText
import kotlin.test.assertContains
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The core tools over the real link, on the real engine (temp paths, real compiler, real loads). */
class ToolHandlersTest : ToolsTestCase() {
  fun testServedToolsEqualToolsJson() {
    val definition = ToolsDefinition.load()
    assertEquals(definition.names.toSet(), ToolHandlers(engine).names.toSet())
    assertEquals(LinkServer.PROTOCOL, definition.protocol)
    // Every served tool answers on the link (none is a 404).
    for (name in definition.names) assertTrue(name, toolRaw(name, "{}").status != 404)
  }

  /** Each tool's schema in the shipped tools.json matches what its handler takes and refuses. */
  fun testToolsJsonSchemasMatchTheHandlers() {
    val text = ToolsDefinition::class.java.classLoader.getResourceAsStream(ToolsDefinition.RESOURCE)!!.use { it.readBytes().toString(Charsets.UTF_8) }
    val fields = ToolHandlers(engine).inputFields
    for (tool in Json.parseToJsonElement(text).jsonObject["tools"]!!.jsonArray.map { it.jsonObject }) {
      val name = tool["name"]!!.jsonPrimitive.content
      val schema = tool["inputSchema"]!!.jsonObject
      val properties = schema["properties"]!!.jsonObject
      assertEquals(name, "object", schema["type"]!!.jsonPrimitive.content)
      assertEquals(name, false, schema["additionalProperties"]!!.jsonPrimitive.content.toBooleanStrict())
      assertEquals(name, properties.keys, fields.getValue(name))
      properties["id"]?.let { assertEquals(name, CustomizationId.PATTERN_SOURCE, it.jsonObject["pattern"]!!.jsonPrimitive.content) }
      properties["name"]?.let { assertEquals(name, "\\S", it.jsonObject["pattern"]!!.jsonPrimitive.content) }

      // A missing required field is a 400 that names it; a field the schema does not list is a 400 too.
      val required = (schema["required"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
      for (missing in required) {
        val body = buildJsonObject {
          for (field in required - missing) {
            when (properties[field]!!.jsonObject["type"]!!.jsonPrimitive.content) {
              "string" -> put(field, if (field == "id") "schema-check" else "N")
              "boolean" -> put(field, true)
              else -> fail("$name.$field: no sample value for its type")
            }
          }
        }
        val r = toolRaw(name, body.toString())
        assertEquals("$name without $missing: ${r.text}", 400, r.status)
        assertContains(r.text, "$missing is required")
      }
      assertEquals(name, 400, toolRaw(name, """{"notInTheSchema":1}""").status)
    }
  }

  fun testApplyReturnsJobThenWaitReturnsReport() {
    runWithin(180.seconds) {
      val id = id("tools-apply")
      val created = tool("customization_create", """{"id":"tools-apply","name":"Tools apply"}""")
      writeAction(Path(created.str("path")), "Tools apply", "monet.tools.apply")
      holdQueue()
      val a = tool("customization_apply", """{"id":"${id.value}"}""")
      assertEquals("running", a.str("state"))
      assertNull(a["report"])
      releaseQueue()
      val w = waitDone(a.str("job"))
      assertEquals(a.str("job"), w.str("job"))
      assertEquals(w.toString(), "done", w.str("state"))
      assertEquals(w.toString(), "LOADED", w.obj("report").str("outcome"))
    }
  }

  fun testWaitIsCappedAtTheLimit() {
    run {
      ToolHandlers(engine, waitCap = 200.milliseconds).register(server)
      id("tools-cap")
      val created = tool("customization_create", """{"id":"tools-cap","name":"Tools cap"}""")
      writeAction(Path(created.str("path")), "Tools cap", "monet.tools.cap")
      holdQueue()
      val job = tool("customization_apply", """{"id":"tools-cap"}""").str("job")
      val t0 = TimeSource.Monotonic.markNow()
      val w = wait(job, 60_000)
      assertTrue("answered after ${t0.elapsedNow()}", t0.elapsedNow() < 2.seconds)
      assertEquals(w.toString(), "running", w.str("state"))
      // A job the engine does not know is a plain 404 that points at the list.
      val unknown = post("${ToolHandlers.JOBS_PREFIX}job-00000000-0000-0000-0000-000000000000/wait", "{}")
      assertEquals(404, unknown.status)
      assertContains(unknown.text, "customization_list")
      assertEquals(400, post("${ToolHandlers.JOBS_PREFIX}$job/wait", """{"maxMs":-1}""").status)
      assertEquals(404, post("${ToolHandlers.JOBS_PREFIX}$job/other", "{}").status)
      releaseQueue()
    }
  }

  fun testListShowsLastJobResult() {
    runWithin(180.seconds) {
      id("tools-list")
      val created = tool("customization_create", """{"id":"tools-list","name":"Tools list"}""")
      writeAction(Path(created.str("path")), "Tools list", "monet.tools.list")
      holdQueue()
      val job = tool("customization_apply", """{"id":"tools-list"}""").str("job")
      // The connector's wait is cut off; the job goes on, and the list shows its result once it ended.
      assertEquals("running", wait(job, 0).str("state"))
      releaseQueue()
      waitUntil(WAIT_BUDGET) { list().single { it.id == "tools-list" }.lastReport != null }
      val view = list().single { it.id == "tools-list" }
      assertEquals(job, view.lastJob)
      assertEquals("LOADED", view.lastReport!!.outcome.name)
      assertEquals("loaded", view.state)
    }
  }

  fun testSetEnabledFalseDisables() {
    runWithin(300.seconds) {
      id("tools-toggle")
      val created = tool("customization_create", """{"id":"tools-toggle","name":"Tools toggle"}""")
      writeAction(Path(created.str("path")), "Tools toggle", "monet.tools.toggle")
      assertEquals("LOADED", waitDone(tool("customization_apply", """{"id":"tools-toggle"}""").str("job")).obj("report").str("outcome"))
      val off = tool("customization_set_enabled", """{"id":"tools-toggle","enabled":false}""")
      val w = waitDone(off.str("job"))
      assertEquals(w.toString(), "DISABLED", w.obj("report").str("outcome"))
      assertEquals("disabled", list().single { it.id == "tools-toggle" }.state)
      assertEquals(400, toolRaw("customization_set_enabled", """{"id":"tools-toggle"}""").status)
      assertEquals(400, toolRaw("customization_set_enabled", """{"id":"tools-toggle","enabled":"no"}""").status)
    }
  }

  fun testCreateTakesName() {
    run {
      val created = tool("customization_create", """{"id":"tools-create","name":"X"}""")
      assertEquals("tools-create", created.str("id"))
      assertContains(Path(created.str("path")).resolve("plugin.xml").readText(), "<name>X</name>")
      // The list shows the name at once, before any apply.
      assertEquals("X", list().single { it.id == "tools-create" }.name)
      val again = toolRaw("customization_create", """{"id":"tools-create","name":"Y"}""")
      assertEquals(409, again.status)
      assertEquals(400, toolRaw("customization_create", """{"id":"tools-other"}""").status)
      assertEquals(400, toolRaw("customization_create", """{"id":"tools-other","name":"  "}""").status)
      assertEquals(400, toolRaw("customization_create", """{"id":"tools-other","name":"Z","colour":true}""").status)
    }
  }

  /** Final review I4: an unsafe ~/.monet is a 409 with the chmod advice, never a bare 500; nothing is created. */
  fun testCreateInAnInsecureWorkFolderSaysHowToFixIt() {
    run {
      val work = service<MonetPathsService>().paths.work
      Files.createDirectories(work)
      Files.setPosixFilePermissions(work, PosixFilePermissions.fromString("rwxr-x---"))
      try {
        val r = toolRaw("customization_create", """{"id":"tools-insecure","name":"X"}""")
        assertEquals(r.text, 409, r.status)
        assertContains(r.text, "~/.monet must be mode 700: run chmod 700 ~/.monet")
        assertFalse(Files.exists(work.resolve("customizations/tools-insecure")))
      }
      finally {
        Files.setPosixFilePermissions(work, PosixFilePermissions.fromString("rwx------"))
      }
    }
  }

  fun testInvalidIdIsRefusedPlainly() {
    run {
      val r = toolRaw("customization_apply", """{"id":"A/b"}""")
      assertEquals(400, r.status)
      assertContains(r.text, "lowercase letters, digits and hyphens")
      // The refusal names the rule, never the value.
      assertFalse(r.text, r.text.contains("A/b"))
      assertEquals(400, toolRaw("customization_apply", """{"id":7}""").status)
      assertEquals(400, toolRaw("customization_apply", "{}").status)
      assertEquals(400, toolRaw("customization_remove", """{"id":"-x"}""").status)
      assertEquals(400, toolRaw("customization_errors", """{"id":"${"a".repeat(41)}"}""").status)
      assertEquals(400, toolRaw("customization_list", """{"id":"x"}""").status)
    }
  }

  fun testAnswerPathsStayInWorkFolder() {
    run {
      val created = listOf("tools-path-a", "tools-path-b").map { tool("customization_create", """{"id":"$it","name":"P"}""").str("path") }
      // Resolved after the create made it (the temp root itself may be behind a link, as /var is on macOS).
      val work = paths.work.toRealPath()
      created.forEach { assertTrue(it, Path(it).toRealPath().startsWith(work)) }
      val views = list()
      assertEquals(2, views.size)
      views.forEach { assertTrue(it.sourcePath.toString(), Path(it.sourcePath!!).toRealPath().startsWith(work)) }
    }
  }

  fun testCompileErrorsPointIntoTheWorkFolder() {
    runWithin(180.seconds) {
      id("tools-broken")
      val created = tool("customization_create", """{"id":"tools-broken","name":"Tools broken"}""")
      writeBrokenSource(Path(created.str("path")))
      val report = waitDone(tool("customization_apply", """{"id":"tools-broken"}""").str("job")).obj("report")
      assertEquals(report.toString(), "COMPILE_FAILED", report.str("outcome"))
      val files = report["errors"]!!.jsonArray.map { it.jsonObject.str("file") }
      assertFalse(report.toString(), files.isEmpty())
      val work = paths.work.toRealPath()
      // Each names the file Claude edited, in the source folder, never the engine's snapshot copy.
      files.forEach { assertTrue(it, Path(it).toRealPath().startsWith(work.resolve("customizations").resolve("tools-broken"))) }
    }
  }

  fun testErrorsToolReturnsOnlyTheCustomizationsRecords() {
    runWithin(180.seconds) {
      val id = id("tools-errors")
      val created = tool("customization_create", """{"id":"tools-errors","name":"Tools errors"}""")
      writeAction(Path(created.str("path")), "Tools errors", "monet.tools.errors", mapOf("t/Logs.kt" to LOGS_KT))
      assertEquals("LOADED", waitDone(tool("customization_apply", """{"id":"tools-errors"}""").str("job")).obj("report").str("outcome"))

      // The other plugin's warning is logged first: once ours arrived (the log thread keeps the order), it was seen too.
      Logger.getInstance("#com.intellij.openapi.actionSystem.ActionManager").warn(OTHER_MARKER)
      gw.classLoaderOf(id.pluginId)!!.loadClass("t.Logs").getMethod("warn").invoke(null)
      fun messages(): List<String> =
        tool("customization_errors", """{"id":"tools-errors"}""")["errors"]!!.jsonArray.map { it.jsonObject["message"]!!.jsonPrimitive.content }
      waitUntil(5.seconds) { messages().any { OUR_MARKER in it } }
      val answered = messages()
      assertTrue(answered.toString(), answered.none { OTHER_MARKER in it })
      assertEquals(engine.errors(id).map { it.message }, answered)
      assertEquals("tools-errors", tool("customization_errors", """{"id":"tools-errors"}""").str("id"))
    }
  }

  fun testStateReportsVersionMismatch() {
    run {
      val s = state(protocol = 2)
      assertEquals("version mismatch", s.str("link"))
      assertEquals("IDE plugin", s.str("olderHalf"))
      assertEquals(LinkServer.PROTOCOL.toString(), s.str("protocol"))
      assertEquals(ownVersion(), s.str("pluginVersion"))
      assertEquals("Claude plugin", state(protocol = 0).str("olderHalf"))
      val fits = state(protocol = LinkServer.PROTOCOL)
      assertEquals("allowed", fits.str("link"))
      assertNull(fits["olderHalf"])
      assertEquals(setOf("name", "version", "build"), fits.obj("ide").keys)
      assertFalse(fits.obj("ide").str("name").isBlank())
    }
  }

  private companion object {
    const val OUR_MARKER = "marker from the tools customization"
    const val OTHER_MARKER = "warning from another plugin (tools test)"

    val LOGS_KT = """
      package t

      import com.intellij.openapi.diagnostic.Logger

      class Logs {
        companion object {
          @JvmStatic
          fun warn() {
            Logger.getInstance(Logs::class.java).warn("$OUR_MARKER")
          }
        }
      }
    """.trimIndent()
  }
}
