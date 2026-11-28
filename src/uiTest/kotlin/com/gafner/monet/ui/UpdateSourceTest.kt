package com.gafner.monet.ui

import com.intellij.driver.client.utility
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.getRegistry
import com.intellij.driver.sdk.singleProject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.seconds

/**
 * Spec §6.5 in a real IDE: after an apply, the IDE's "Unable to identify where … was installed from" notice names neither Monet
 * nor the customization. The control: a plugin dropped into the plugins folder with no update source is named in it, so the check
 * does see the notice.
 *
 * In 263.8311.100 the notice is shown only when the update-source UI and filtering are on, and the IDE switches both off for an
 * internal user (`platform.disable.plugin.update.sources.ui.and.filtering.for.internal.users`, default true), which every
 * Monet UI-test IDE is (`-Didea.is.internal=true`). This test's IDE switches that one key off, so the notice behaves as for a
 * normal user.
 */
@Tag("ui")
class UpdateSourceTest {
  @Test
  fun updateSourceLeavesNoNotice() {
    val ide = MonetStarterSupport.newIde(
      "UpdateSourceTest",
      mapOf("platform.disable.plugin.update.sources.ui.and.filtering.for.internal.users" to "false"),
    )
    writeControlPlugin(ide)
    val id = "uitest-update-source"
    try {
      ide.run {
        assertTrue(getRegistry(FEATURE_FLAG).asBoolean(), "$FEATURE_FLAG is off: the 263.8311.100 default is on")
        println("UpdateSourceTest notifications at startup: ${notificationTexts().filter { MISSING_GROUP in it }}")

        bridge().createFromFixture(id, ide.fixture("tool-window").toString())
        // Behind the startup check in the one queue: when it answers, Monet's own update source is set too.
        val report = bridge().applyAndWait(id, 180_000)
        assertEquals("LOADED", outcomeOf(report), report)

        // The check the IDE runs at each project open, run again now.
        expireAllNotifications()
        withContext(OnDispatcher.EDT) { utility(MissingUpdateSourceNotifierRef::class).notify(singleProject()) }
        lateinit var notices: List<String>
        waitUntil("the missing-update-source check shows its notice", 30.seconds) {
          notices = notificationTexts().filter { MISSING_GROUP in it }
          notices.isNotEmpty()
        }
        println("UpdateSourceTest notices after the apply: $notices")
        assertEquals(1, notices.size, "$notices")
        val notice = notices.single()
        assertTrue(CONTROL_NAME in notice, "the control plugin is not named, so the check proves nothing: $notice")
        assertFalse("Monet" in notice, "the notice names Monet: $notice")
        assertFalse("Customization" in notice, "the notice names the customization: $notice")
      }
    }
    finally {
      ide.projectDir.toFile().deleteRecursively()
    }
  }

  /** A plugin with no update source, as if copied in by hand: a jar with only its descriptor. */
  private fun writeControlPlugin(ide: MonetIde) {
    val jar = ide.context.paths.pluginsDir.resolve("uitest-update-source-control.jar")
    ZipOutputStream(Files.newOutputStream(jar)).use { zip ->
      zip.putNextEntry(ZipEntry("META-INF/plugin.xml"))
      zip.write(
        """
        <idea-plugin>
          <id>uitest.update.source.control</id>
          <name>$CONTROL_NAME</name>
          <version>1.0</version>
          <vendor>UI test</vendor>
          <idea-version since-build="263"/>
          <depends>com.intellij.modules.platform</depends>
        </idea-plugin>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()
    }
  }

  private companion object {
    const val FEATURE_FLAG = "platform.enable.plugin.update.source.feature"
    const val MISSING_GROUP = "Missing Plugin Update Source"
    const val CONTROL_NAME = "UI-test Control Plugin"
  }
}
