package com.gafner.monet.ui

import com.intellij.driver.sdk.isPluginLoaded
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

/**
 * Spec §6.6 in a real IDE: what the startup check does after a restart. Every case restarts the same Starter context, so the
 * second run sees the config, plugins and system folders the first one left (and the same temporary `user.home`).
 */
@Tag("ui")
class RestartTest {
  @Test
  fun customizationsSurviveRestart() = withIde("RestartTest-survive") { ide ->
    val ids = listOf("uitest-survive-tw" to "tool-window", "uitest-survive-sw" to "status-widget")
    val before = HashMap<String, Map<String, String>>()
    ide.run {
      for ((id, fixture) in ids) {
        bridge().createFromFixture(id, ide.fixture(fixture).toString())
        val report = bridge().applyAndWait(id, APPLY_WAIT_MS)
        assertEquals("LOADED", outcomeOf(report), report)
        before[id] = row(id)
      }
    }
    ide.run {
      for ((id, _) in ids) {
        waitForStartupCheck(id)
        val after = row(id)
        println("RestartTest-survive $id after the restart: $after")
        assertEquals("LOADED", after["reportOutcome"], "$id: ${after["reportMessage"]}")
        assertEquals("loaded", after["state"], id)
        assertTrue(isPluginLoaded(MonetStarterSupport.pluginIdOf(id)), "$id is not loaded after the restart")
        // Nothing rebuilt or installed again: the same build, loaded by the IDE itself at startup.
        assertEquals(before.getValue(id)["appliedHash"], after["appliedHash"], id)
        assertEquals(before.getValue(id)["lastLoadedAt"], after["lastLoadedAt"], "$id was installed again at startup")
      }
      assertEquals("", bridge().modalDialogTitles(), "a dialog is open after the restart")
    }
  }

  @Test
  fun editedSourceAfterRestartStillRunsSnapshot() = withIde("RestartTest-edited") { ide ->
    val id = "uitest-edited"
    lateinit var before: Map<String, String>
    ide.run {
      bridge().createFromFixture(id, ide.fixture("tool-window").toString())
      val report = bridge().applyAndWait(id, APPLY_WAIT_MS)
      assertEquals("LOADED", outcomeOf(report), report)
      before = row(id)
    }
    // Edited while the IDE is stopped.
    val source = ide.sourceDir(id).resolve("src/uitest/tw/Factory.kt")
    Files.writeString(source, Files.readString(source).replace("\"v1\"", "\"v2\""))
    ide.run {
      waitForStartupCheck(id)
      val after = row(id)
      println("RestartTest-edited after the restart: $after")
      assertEquals("loaded", after["state"])
      assertEquals("true", after["changedSinceApply"])
      assertTrue(after["reportNote"].orEmpty().contains("changed since the last apply", ignoreCase = true), "the startup report says nothing of the change: $after")
      assertEquals("v1", bridge().callStatic(id, "uitest.tw.Marker", "text"), "the running build is not the applied snapshot")
      assertEquals(before["lastLoadedAt"], after["lastLoadedAt"], "something was compiled or installed at startup")
    }
  }

  @Test
  fun oldBranchBuildIsRebuiltAtStartup() = withIde("RestartTest-old-branch") { ide ->
    val id = "uitest-old-branch"
    lateinit var before: Map<String, String>
    ide.run {
      bridge().createFromFixture(id, ide.fixture("status-widget").toString())
      val report = bridge().applyAndWait(id, APPLY_WAIT_MS)
      assertEquals("LOADED", outcomeOf(report), report)
      before = row(id)
      assertEquals("263", before["builtForBranch"])
    }
    // The IDE is stopped: make the installed build and the record say "built for 2025.3", as after an IDE upgrade.
    val pluginId = MonetStarterSupport.pluginIdOf(id)
    val jar = singleJarOf(ide.context.paths.pluginsDir, pluginId)
    rewriteDescriptor(jar) { xml ->
      val out = xml.replace("since-build=\"263\"", "since-build=\"253\"").replace("\"263.*\"", "\"253.*\"")
      check(out != xml && "263" !in Regex("""<idea-version[^>]*>""").find(out)!!.value) { "no idea-version to rewrite in $xml" }
      out
    }
    rewriteRecordBranch(ide.context.paths.configDir, from = "263", to = "253")

    ide.run {
      waitForStartupCheck(id)
      val after = row(id)
      println("RestartTest-old-branch after the restart: $after")
      assertEquals("LOADED", after["reportOutcome"], "the old-branch build was not rebuilt and loaded: ${after["reportMessage"]}")
      assertTrue(isPluginLoaded(pluginId), "$id is not loaded after the rebuild")
      assertEquals("263", after["builtForBranch"])
      assertNotEquals(before["lastLoadedAt"], after["lastLoadedAt"], "nothing was installed at startup")
      assertEquals(1, descriptorCount(pluginId), "the IDE lists more than one descriptor of $pluginId")
      assertEquals("v1", bridge().callStatic(id, "uitest.sw.Marker", "text"))

      // The incompatible descriptor the IDE refused at startup must not get in the way of the next live swap either.
      val source = ide.sourceDir(id).resolve("src/uitest/sw/Factory.kt")
      Files.writeString(source, Files.readString(source).replace("\"v1\"", "\"v2\""))
      val again = bridge().applyAndWait(id, APPLY_WAIT_MS)
      assertEquals("LOADED", outcomeOf(again), again)
      assertEquals("v2", bridge().callStatic(id, "uitest.sw.Marker", "text"))
      assertEquals(1, descriptorCount(pluginId))
    }
    // Each build is installed live under a name of its own (`monet-<hash12>-<sha12>.jar`): the rebuilt one replaced the old file.
    val rebuilt = readDescriptor(singleJarOf(ide.context.paths.pluginsDir, pluginId))
    assertTrue(Regex("""since-build="263"""").containsMatchIn(rebuilt), "the installed jar is not the rebuilt one: $rebuilt")
  }

  @Test
  fun switchedOffInPluginsStaysOff() = withIde("RestartTest-switched-off") { ide ->
    val id = "uitest-switched-off"
    val pluginId = MonetStarterSupport.pluginIdOf(id)
    ide.run {
      bridge().createFromFixture(id, ide.fixture("status-widget").toString())
      val report = bridge().applyAndWait(id, APPLY_WAIT_MS)
      assertEquals("LOADED", outcomeOf(report), report)
      // What the Plugins page writes when it is switched off there (it takes effect at the restart).
      assertTrue(new(DisabledPluginsStateRef::class).disable(listOf(pluginDescriptor(pluginId)!!)))
    }
    ide.run {
      waitForStartupCheck(id)
      val after = row(id)
      println("RestartTest-switched-off after the restart: $after")
      assertEquals("switched off in Plugins settings", after["state"])
      assertEquals("false", after["wanted"])
      assertFalse(isPluginLoaded(pluginId), "$id is loaded although it is off in Plugins settings")
      assertEquals(1, descriptorCount(pluginId))

      // Switched on again on the Plugins page, without a restart: the IDE still holds the descriptor it found disabled at
      // startup (findings §18.20), so only a restart can load it.
      assertTrue(new(DisabledPluginsStateRef::class).enable(listOf(pluginDescriptor(pluginId)!!)))
      val report = bridge().applyAndWait(id, APPLY_WAIT_MS)
      println("RestartTest-switched-off apply after switching it on: $report")
      assertEquals("RESTART_NEEDED", outcomeOf(report), report)
      assertEquals(1, descriptorCount(pluginId), "a second descriptor of $pluginId appeared")
      assertFalse(isPluginLoaded(pluginId))
    }
    ide.run {
      waitForStartupCheck(id)
      val after = row(id)
      println("RestartTest-switched-off after the second restart: $after")
      assertTrue(isPluginLoaded(pluginId), "the staged build was not loaded at the restart: $after")
      assertEquals("loaded", after["state"])
    }
  }

  private fun withIde(testName: String, block: (MonetIde) -> Unit) {
    val ide = MonetStarterSupport.newIde(testName)
    try {
      block(ide)
    }
    finally {
      ide.cleanUp()
    }
  }

  /**
   * The one jar of the customization [pluginId] in [pluginsDir]: `monet-<hash12>.jar` (a restart-staged install) or
   * `monet-<hash12>-<sha12>.jar` (a live install).
   */
  private fun singleJarOf(pluginsDir: Path, pluginId: String): Path {
    val hash12 = pluginId.substringAfterLast('.')
    val jars = Files.newDirectoryStream(pluginsDir, "monet-$hash12*.jar").use { it.toList() }
    return jars.singleOrNull() ?: error("expected one jar of $pluginId in $pluginsDir, found ${jars.map { it.fileName }}")
  }

  /** Rewrites `META-INF/plugin.xml` inside [jar] (a zip file system: the other entries stay as they are). */
  private fun rewriteDescriptor(jar: Path, transform: (String) -> String) {
    FileSystems.newFileSystem(URI.create("jar:" + jar.toUri()), emptyMap<String, Any>()).use { fs ->
      val xml = fs.getPath("META-INF/plugin.xml")
      Files.writeString(xml, transform(Files.readString(xml)))
    }
  }

  private fun readDescriptor(jar: Path): String =
    FileSystems.newFileSystem(URI.create("jar:" + jar.toUri()), emptyMap<String, Any>()).use { fs -> Files.readString(fs.getPath("META-INF/plugin.xml")) }

  /** The record store (`@State(name = "MonetRecords")`) in [configDir]`/options`: the one `builtForBranch` written there. */
  private fun rewriteRecordBranch(configDir: Path, from: String, to: String) {
    val file = Files.walk(configDir.resolve("options")).use { s -> s.filter { Files.isRegularFile(it) && "MonetRecords" in Files.readString(it) }.toList() }.single()
    val text = Files.readString(file)
    val old = "name=\"builtForBranch\" value=\"$from\""
    check(Regex(Regex.escape(old)).findAll(text).count() == 1) { "expected one record with builtForBranch $from in $file:\n$text" }
    Files.writeString(file, text.replace(old, "name=\"builtForBranch\" value=\"$to\""))
  }

  private companion object {
    const val APPLY_WAIT_MS = 180_000L
  }
}
