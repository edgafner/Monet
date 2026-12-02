package com.gafner.monet.engine

import com.gafner.monet.gateway.AttributedError
import com.gafner.monet.store.CustomizationId
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The size cap of `customization_errors` and the log tap's unowned buffer (final review minors), and the tap's load errors (spec
 * item #9): error-level records with a throwable that the IDE attributes to a customization.
 */
class ErrorsAndLogTapTest {
  private val id = CustomizationId.parse("tap-test")!!

  @Test fun errorsAreCutToTwentyNewestAndEightKilobytesEach() {
    val many = (1..50).map { AttributedError(it.toLong(), "m$it" + "x".repeat(20_000), "s$it" + "y".repeat(20_000)) }.shuffled()
    val cut = capErrors(many)
    assertEquals(MAX_ERRORS, cut.size)
    assertEquals((31L..50L).toList(), cut.map { it.timeMillis })
    assertTrue(cut.all { it.message.length <= MAX_ERROR_TEXT && it.stack.length <= MAX_ERROR_TEXT })
    val bytes = cut.sumOf { it.message.toByteArray().size + it.stack.toByteArray().size }
    assertTrue(bytes <= MAX_ERRORS_BYTES, "$bytes bytes")
  }

  @Test fun wideCharactersAreCutToTheByteBudget() {
    // Three UTF-8 bytes each: 20 errors of 2 x 8 K such characters would be about 960 KB.
    val wide = (1..20).map { AttributedError(it.toLong(), "中".repeat(9_000), "文".repeat(9_000)) }
    val cut = capErrors(wide)
    assertTrue(cut.sumOf { it.message.toByteArray().size + it.stack.toByteArray().size } <= MAX_ERRORS_BYTES)
    assertEquals(20L, cut.last().timeMillis)
  }

  @Test fun aLongStackKeepsItsStartAndItsRootCause() {
    val stack = "java.lang.RuntimeException: outer\n" + "\tat a.B.c(B.kt:1)\n".repeat(2_000) + "Caused by: java.lang.IllegalStateException: the root\n\tat x.Y.z(Y.kt:9)"
    val cut = capErrors(listOf(AttributedError(1, "m", stack))).single().stack
    assertTrue(cut.length <= MAX_ERROR_TEXT, "${cut.length}")
    assertTrue(cut.startsWith("java.lang.RuntimeException: outer"))
    assertTrue(cut.endsWith("Caused by: java.lang.IllegalStateException: the root\n\tat x.Y.z(Y.kt:9)"))
    assertTrue("characters cut" in cut)
  }

  @Test fun smallErrorsAreKeptAsTheyAre() {
    val few = listOf(AttributedError(2, "b", "B"), AttributedError(1, "a", "A"))
    assertEquals(listOf(few[1], few[0]), capErrors(few))
  }

  @Test fun unownedRecordsAreKeptOnlyWhileAJobRuns() {
    val loader = javaClass.classLoader
    val name = "#" + javaClass.name

    val idle = CustomizationLogTap()
    idle.publish(record(name, "logged with no job running"))
    idle.addOwner(id, loader)
    assertTrue(idle.recordsOf(id).isEmpty(), "${idle.recordsOf(id)}")

    val busy = CustomizationLogTap()
    busy.startJob()
    busy.publish(record(name, "logged while a build loads"))
    busy.endJob()
    busy.addOwner(id, loader)
    assertEquals(listOf("logged while a build loads"), busy.recordsOf(id).map { it.message })

    // Once the loader is known, its records are kept with or without a job.
    busy.publish(record(name, "later"))
    assertEquals("later", busy.recordsOf(id).last().message)
  }

  @Test fun testSevereRecordWithThrowableIsALoadErrorOfItsPlugin() {
    val thrown = IllegalStateException("thrown by the customization")
    val tap = CustomizationLogTap(findPluginId = { if (it === thrown) PLUGIN else null })
    // No owners and no job: a load error is kept all the same.
    val record = LogRecord(Level.SEVERE, "boom").also { it.thrown = thrown }
    tap.publish(record)
    val errors = tap.loadErrorsOf(PLUGIN, 0)
    assertEquals(1, errors.size, "$errors")
    assertEquals("boom", errors.single().message)
    assertEquals(record.instant.toEpochMilli(), errors.single().timeMillis)
    assertTrue(IllegalStateException::class.java.name in errors.single().stack, errors.single().stack)
  }

  /** A load error's stack is cut keeping its end: the root cause, which the pipeline's report and the light tests look for. */
  @Test fun testLongLoadErrorStackKeepsItsRootCause() {
    val root = IllegalStateException("the root cause")
    val thrown = RuntimeException("outer", root).also { it.stackTrace = Array(2_000) { i -> StackTraceElement("a.B", "c$i", "B.kt", i) } }
    val tap = CustomizationLogTap(findPluginId = { PLUGIN })
    tap.publish(LogRecord(Level.SEVERE, "boom").also { it.thrown = thrown })
    val stack = tap.loadErrorsOf(PLUGIN, 0).single().stack
    assertTrue(stack.length <= MAX_ERROR_TEXT, "${stack.length}")
    assertTrue(stack.startsWith("java.lang.RuntimeException: outer"), stack.take(100))
    assertTrue("the root cause" in stack, stack.takeLast(500))
  }

  @Test fun testWarningIsNotALoadError() {
    val tap = CustomizationLogTap(findPluginId = { PLUGIN })
    tap.publish(LogRecord(Level.WARNING, "only a warning").also { it.thrown = IllegalStateException("w") })
    assertTrue(tap.loadErrorsOf(PLUGIN, 0).isEmpty())
  }

  @Test fun testNonCustomizationOrUnknownPluginIsIgnored() {
    for (found in listOf("com.intellij", null)) {
      val tap = CustomizationLogTap(findPluginId = { found })
      tap.publish(severe("not ours"))
      assertTrue(tap.loadErrorsOf(PLUGIN, 0).isEmpty(), "found: $found")
      if (found != null) assertTrue(tap.loadErrorsOf(found, 0).isEmpty(), "found: $found")
    }
  }

  @Test fun testFinderThatThrowsIsANo() {
    val tap = CustomizationLogTap(findPluginId = { throw IllegalStateException("no application") })
    tap.publish(severe("boom"))
    assertTrue(tap.loadErrorsOf(PLUGIN, 0).isEmpty())
  }

  /** Review fix 1: a throwable whose own text fails (a customization's override) never makes the handler throw. */
  @Test fun testThrowableWhoseMessageThrowsIsKeptByItsClassName() {
    val thrown = object : RuntimeException() {
      override val message: String get() = throw IllegalStateException("getMessage fails")
    }
    val tap = CustomizationLogTap(findPluginId = { PLUGIN })
    tap.publish(LogRecord(Level.SEVERE, null).also { it.thrown = thrown })
    tap.publish(LogRecord(Level.SEVERE, "with a message").also { it.thrown = thrown })
    val errors = tap.loadErrorsOf(PLUGIN, 0)
    assertEquals(listOf(thrown.javaClass.name, thrown.javaClass.name), errors.map { it.message }, "$errors")
    assertTrue(errors.all { IllegalStateException::class.java.name in it.stack }, "$errors")
  }

  /**
   * Final review T7: a record under an owned logger name whose throwable's `toString` and parameter's `toString` throw (a
   * customization's code) never makes the handler throw: the raw message and the throwable's class name are kept.
   */
  @Test fun testOwnedRecordWhoseTextThrowsIsKeptByItsRawMessageAndClassName() {
    val thrown = object : RuntimeException("x") {
      override fun toString(): String = throw IllegalStateException("toString fails")
    }
    val parameter = object {
      override fun toString(): String = throw IllegalStateException("parameter toString fails")
    }
    val tap = CustomizationLogTap(findPluginId = { null })
    tap.addOwner(id, javaClass.classLoader)
    tap.publish(
      LogRecord(Level.WARNING, "value {0}").also {
        it.loggerName = "#" + javaClass.name
        it.parameters = arrayOf(parameter)
        it.thrown = thrown
      },
    )
    val kept = tap.recordsOf(id).single()
    assertEquals("value {0}", kept.message)
    assertTrue(thrown.javaClass.name in kept.stack, kept.stack)
  }

  /** Review fix 2: a finder that fails to link (a class missing on the log thread) is a "no", as in `definedBy`. */
  @Test fun testFinderThatFailsToLinkIsANo() {
    val tap = CustomizationLogTap(findPluginId = { throw NoClassDefFoundError("com/example/Missing") })
    tap.publish(severe("boom"))
    assertTrue(tap.loadErrorsOf(PLUGIN, 0).isEmpty())
  }

  @Test fun testSinceFiltersLoadErrors() {
    val tap = CustomizationLogTap(findPluginId = { PLUGIN })
    val record = severe("boom")
    tap.publish(record)
    assertEquals(1, tap.loadErrorsOf(PLUGIN, record.instant.toEpochMilli()).size)
    assertTrue(tap.loadErrorsOf(PLUGIN, record.instant.toEpochMilli() + 1).isEmpty())
  }

  @Test fun testLoadErrorsStayApartFromLoggerNameRecords() {
    val attributed = IllegalStateException("attributed")
    val tap = CustomizationLogTap(findPluginId = { if (it === attributed) id.pluginId else null })
    tap.addOwner(id, javaClass.classLoader)
    val name = "#" + javaClass.name

    tap.publish(LogRecord(Level.SEVERE, "by logger name").also { it.loggerName = name; it.thrown = IllegalStateException("x") })
    assertEquals(listOf("by logger name"), tap.recordsOf(id).map { it.message })
    assertTrue(tap.loadErrorsOf(id.pluginId, 0).isEmpty(), "${tap.loadErrorsOf(id.pluginId, 0)}")

    // Its thrown attributed to the customization: a load error too, and still a logger-name record.
    tap.publish(LogRecord(Level.SEVERE, "attributed").also { it.loggerName = name; it.thrown = attributed })
    assertEquals(listOf("attributed"), tap.loadErrorsOf(id.pluginId, 0).map { it.message })
    assertEquals(listOf("by logger name", "attributed"), tap.recordsOf(id).map { it.message })
  }

  /** Spec trade-off "Errors at IDE startup are no longer reported": what was logged before the tap was installed is not kept. */
  @Test fun testRecordsLoggedBeforeInstallAreNotReported() {
    val root = Logger.getLogger("")
    root.log(severe("before install"))
    val tap = CustomizationLogTap(findPluginId = { PLUGIN })
    tap.install()
    try {
      assertTrue(tap.loadErrorsOf(PLUGIN, 0).isEmpty(), "${tap.loadErrorsOf(PLUGIN, 0)}")
      // Control: the same finder attributes what comes after the install.
      root.log(severe("after install"))
      assertEquals(listOf("after install"), tap.loadErrorsOf(PLUGIN, 0).map { it.message })
    }
    finally {
      tap.uninstall()
    }
  }

  private fun record(loggerName: String, message: String) = LogRecord(Level.WARNING, message).also { it.loggerName = loggerName }

  private fun severe(message: String) = LogRecord(Level.SEVERE, message).also { it.thrown = IllegalStateException(message) }

  private companion object {
    const val PLUGIN = "com.gafner.monet.c.aaaaaaaaaaaa"
  }
}
