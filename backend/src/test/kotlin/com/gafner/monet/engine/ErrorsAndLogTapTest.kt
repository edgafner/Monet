package com.gafner.monet.engine

import com.gafner.monet.gateway.AttributedError
import com.gafner.monet.store.CustomizationId
import java.util.logging.Level
import java.util.logging.LogRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The size cap of `customization_errors` and the log tap's unowned buffer (final review minors). */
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

  private fun record(loggerName: String, message: String) = LogRecord(Level.WARNING, message).also { it.loggerName = loggerName }
}
