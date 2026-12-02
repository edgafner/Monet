package com.gafner.monet.ui

import com.intellij.driver.sdk.isPluginLoaded
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * Spec §6.7 in a real IDE (final review I2): a build whose listener throws while the IDE loads it is a failed load, and the last
 * good build is running again. In 263 the IDE catches what the listener throws, logs it and still loads the plugin; the error
 * reaches the engine's log tap asynchronously (the IDE's logger writes it at SEVERE on its log thread, which hands it to the root
 * JUL handlers), where `PluginUtil.findPluginId` attributes it to the customization (spec item #9). So the engine's read right
 * after the load has to wait for it. The listener keeps the log thread busy first (as a busy IDE does during a load), so the race
 * is not left to luck: without that wait the error is not in the tap yet when the engine reads it, and the broken build stays.
 *
 * This is the tier-b pin of spec item #9's "what counts as a load error": the IDE's own logger marks the error SEVERE (in light
 * tests `TestLogger` does not, so `EngineEndToEndTest.testThrowingLoadPutsLastGoodBack` logs the SEVERE record itself and stands
 * in for this path synchronously); this one runs it as the IDE does.
 */
@Tag("ui")
class ThrowingLoadTest {
  @Test
  fun listenerThatThrowsAtLoadPutsTheLastGoodVersionBack() {
    val ide = MonetStarterSupport.newIde("ThrowingLoadTest")
    val id = "uitest-throwing-load"
    try {
      ide.run {
        val bridge = bridge()
        bridge.createFromFixture(id, ide.fixture("throwing-listener").toString())
        val first = bridge.applyAndWait(id, 180_000)
        assertEquals("LOADED", outcomeOf(first), first)
        assertEquals("v1", bridge.callStatic(id, "uitest.tl.Marker", "text"))

        // v2: another marker, and an application listener whose constructor throws when the IDE creates it at load.
        val source = ide.sourceDir(id)
        val say = source.resolve("src/uitest/tl/Say.kt")
        Files.writeString(say, Files.readString(say).replace("\"v1\"", "\"v2\""))
        writePrivate(source.resolve("src/uitest/tl/Boom.kt"), BOOM_KT)
        val xml = source.resolve("plugin.xml")
        Files.writeString(xml, Files.readString(xml).replace("</idea-plugin>", LISTENER + "\n</idea-plugin>"))

        val second = bridge.applyAndWait(id, 180_000)
        println("ThrowingLoadTest report: $second")
        assertEquals("LOAD_FAILED", outcomeOf(second), second)
        assertTrue(""""oldVersionBack":true""" in second, second)
        assertTrue(BOOM in second, "the report does not carry what the listener threw: $second")
        assertTrue("threw while loading" in second, "the load error is not what failed the apply: $second")
        assertEquals("v1", bridge.callStatic(id, "uitest.tl.Marker", "text"), "the last good build is not the one running")
        assertTrue(isPluginLoaded(MonetStarterSupport.pluginIdOf(id)))
      }
    }
    finally {
      ide.cleanUp()
    }
  }

  private fun writePrivate(file: Path, text: String) {
    Files.writeString(file, text)
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
  }

  private companion object {
    const val BOOM = "boom from the throwing load"
    const val SLOW = "the log thread waits here"
    const val SLOW_MS = 600

    const val LISTENER =
      """<applicationListeners><listener class="uitest.tl.Boom" topic="com.intellij.ide.plugins.DynamicPluginListener"/></applicationListeners>"""

    val BOOM_KT = """
      package uitest.tl

      import com.intellij.ide.plugins.DynamicPluginListener
      import java.util.logging.Handler
      import java.util.logging.LogRecord

      /**
       * Throws when the IDE creates it, which it does while it loads the plugin (to send it `pluginLoaded`). First it keeps the
       * IDE's log thread busy for $SLOW_MS ms (a root handler that waits on one record of its own, then goes away), as a busy IDE
       * does during a load: the error it throws reaches the root log handlers (Monet's log tap) only that long after the load
       * returned.
       */
      class Boom : DynamicPluginListener {
        init {
          val root = java.util.logging.Logger.getLogger("")
          val slow = object : Handler() {
            override fun publish(record: LogRecord?) {
              if (record?.message == "$SLOW") {
                Thread.sleep($SLOW_MS)
                root.removeHandler(this)
              }
            }

            override fun flush() {}

            override fun close() {}
          }
          root.addHandler(slow)
          com.intellij.openapi.diagnostic.Logger.getInstance(Boom::class.java).info("$SLOW")
          if (System.nanoTime() != 0L) throw IllegalStateException("$BOOM")
        }
      }
    """.trimIndent()
  }
}
