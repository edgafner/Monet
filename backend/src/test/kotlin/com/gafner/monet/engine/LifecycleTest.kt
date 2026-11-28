package com.gafner.monet.engine

import com.gafner.monet.gateway.Preflight
import com.gafner.monet.gateway.UninstallResult
import com.gafner.monet.snapshot.SnapshotCopier
import com.gafner.monet.store.AppliedStore
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.IdeStateFile
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.RecordStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class LifecycleTest {
  private lateinit var tmp: Path
  private lateinit var paths: MonetPaths
  private lateinit var sourceDir: Path
  private lateinit var gw: FakePlatformGateway
  private lateinit var ui: FakeUiQuiescer
  private lateinit var compiler: FakeCompiler
  private lateinit var records: RecordStore
  private lateinit var applied: AppliedStore
  private lateinit var ideState: IdeStateFile
  private lateinit var otherIde: IdeStateFile
  private lateinit var pipeline: ApplyPipeline
  private lateinit var lc: Lifecycle
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val id = CustomizationId.parse("health-panel")!!
  private var now: Instant = Instant.parse("2026-11-28T10:15:30Z")

  @BeforeTest
  fun setUp() {
    tmp = Files.createTempDirectory("monet-lifecycle-")
    paths = MonetPaths(tmp.resolve("home"), tmp.resolve("private"), tmp.resolve("config"))
    gw = FakePlatformGateway(tmp.resolve("plugins"))
    ui = FakeUiQuiescer()
    compiler = FakeCompiler()
    records = RecordStore()
    applied = AppliedStore(paths)
    ideState = IdeStateFile(paths, OWN_IDE)
    otherIde = IdeStateFile(paths, "RustRover2026.3")
    pipeline = ApplyPipeline(gw, compiler, PluginPackager(gw), SnapshotCopier(), records, applied, ui, paths, ideState, scope)
    lc = Lifecycle(gw, records, applied, ui, paths, ideState, pipeline, clock = { now })
    create()
  }

  @AfterTest
  fun tearDown() {
    scope.cancel()
    tmp.deleteRecursively()
  }

  /** Writes the source folder, as the engine's create does (through MonetPaths: ~/.monet must be 0700). */
  private fun create() {
    sourceDir = paths.ensureSecureDir(paths.customizations.resolve(id.value))
    sourceDir.resolve("plugin.xml").writeText(HEALTH)
    sourceDir.resolve("src").createDirectories().resolve("A.kt").writeText("class A\n")
  }

  private suspend fun apply(): Report = pipeline.apply(id).also { assertEquals(Outcome.LOADED, it.outcome) }

  private val hash: String get() = records.get(id)!!.appliedHash!!

  /** A test body; the Lifecycle calls are suspend functions. */
  private fun t(body: suspend () -> Unit) {
    runBlocking { body() }
  }

  private fun ownStateFileIds(): Set<String> {
    val root = Json.parseToJsonElement(Files.readString(paths.state.resolve("$OWN_IDE.json"))) as JsonObject
    return (root["ids"] as JsonArray).map { (it as JsonPrimitive).content }.toSet()
  }

  private fun sha(p: Path): String = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)).joinToString("") { "%02x".format(it) }

  @Test fun disableUninstallsAndKeepsSnapshot() = t {
    apply()
    val applyHash = hash
    val r = lc.disable(id)
    assertEquals(Outcome.DISABLED, r.outcome); assertEquals("uninstall", gw.swapCalls.last()); assertEquals("afterUninstall", ui.calls.last())
    assertFalse(records.get(id)!!.wanted); assertNotNull(applied.snapshotDir(id, applyHash))
    assertNull(gw.installedJar(id.pluginId)); assertTrue(applied.inFlight().isEmpty())
  }

  @Test fun disableOfNotInstalledIsStillOff() = t {
    apply()
    gw.uninstallResult = UninstallResult.NOT_INSTALLED
    val r = lc.disable(id)
    assertEquals(Outcome.DISABLED, r.outcome); assertFalse(records.get(id)!!.wanted)
  }

  @Test fun enableReinstallsAppliedBuildWithoutCompiling() = t {
    apply(); lc.disable(id); compiler.calls = 0
    assertEquals(Outcome.ENABLED, lc.enable(id).outcome)
    assertEquals(0, compiler.calls); assertEquals(sha(applied.currentJar(id)!!), sha(gw.lastInstalledJar!!))
    assertTrue(records.get(id)!!.wanted); assertTrue(applied.inFlight().isEmpty())
  }

  @Test fun enableAfterSourceChangeSaysSo() = t {
    apply(); lc.disable(id)
    sourceDir.resolve("src/A.kt").appendText("//x")
    assertEquals("Changed since the last apply", lc.enable(id).note)
  }

  @Test fun removeMovesSourceToTimestampedTrash() = t {
    apply()
    assertEquals(Outcome.REMOVED, lc.remove(id, false).outcome)
    assertTrue(paths.trash.listDirectoryEntries().single().name.matches(Regex("health-panel-\\d{8}T\\d{6}")))
    assertNull(records.get(id)); assertNull(applied.currentJar(id)); assertFalse(sourceDir.exists()); assertNull(gw.installedJar(id.pluginId))
  }

  @Test fun removeKeepsSourceWhenAnotherIdeHasItOn() = t {
    apply(); otherIde.writeOnIds(setOf("health-panel"))
    val r = lc.remove(id, everywhere = false)
    assertTrue(sourceDir.exists()); assertContains(r.message, "RustRover2026.3")
    // This IDE's part is done all the same.
    assertNull(records.get(id)); assertNull(applied.currentJar(id))
  }

  @Test fun removeEverywhereTrashesAnyway() = t {
    apply(); otherIde.writeOnIds(setOf("health-panel"))
    lc.remove(id, true)
    assertFalse(sourceDir.exists()); assertEquals(1, paths.trash.listDirectoryEntries().size)
  }

  @Test fun removeTwiceDoesNotCollide() = t {
    apply(); lc.remove(id, false)
    create(); apply()
    now = now.plusSeconds(1)
    lc.remove(id, false)
    assertEquals(2, paths.trash.listDirectoryEntries().size); assertFalse(sourceDir.exists())
  }

  @Test fun ideStateFileTracksOnIds() = t {
    apply(); assertEquals(setOf("health-panel"), ownStateFileIds())
    lc.disable(id); assertEquals(emptySet(), ownStateFileIds())
  }

  @Test fun disableTakesBackStagedInstall() = t {
    apply()
    // A later apply that needed a restart: our pending mark and the IDE's staged install.
    gw.preflight = Preflight.RestartNeeded(emptyList(), "x")
    sourceDir.resolve("src/A.kt").appendText("//v2")
    assertEquals(Outcome.RESTART_NEEDED, pipeline.apply(id).outcome)
    assertEquals(listOf(id.pluginId), gw.stagedByUs()); assertEquals(1, applied.pending().size)
    gw.preflight = Preflight.Clear
    lc.disable(id)
    assertTrue("unstage:${id.pluginId}" in gw.calls); assertTrue(gw.stagedByUs().isEmpty()); assertTrue(applied.pending().isEmpty())
    // Taken back before the uninstall: an exit after it leaves nothing to install.
    assertTrue(gw.calls.indexOf("unstage:${id.pluginId}") < gw.calls.indexOf("uninstall:${id.pluginId}"))
  }

  @Test fun removeTakesBackStagedInstall() = t {
    apply()
    gw.stageForRestart(applied.currentJar(id)!!, id.pluginId)
    lc.remove(id, false)
    assertTrue("unstage:${id.pluginId}" in gw.calls); assertTrue(gw.stagedByUs().isEmpty())
  }

  /**
   * Final review I1b: when the IDE's staged install cannot be taken back, its copy command still names a build of the applied
   * store: Remove keeps that build (and the record, off, with a note) instead of dropping it, and says so.
   */
  @Test fun removeKeepsTheAppliedBuildWhenUnstageFails() = t {
    apply()
    gw.preflight = Preflight.RestartNeeded(emptyList(), "x")
    sourceDir.resolve("src/A.kt").appendText("//v2")
    assertEquals(Outcome.RESTART_NEEDED, pipeline.apply(id).outcome)
    val staged = gw.scriptCopies.single()
    gw.preflight = Preflight.Clear
    gw.unstageFailure = java.io.IOException("the action script cannot be written")
    val r = lc.remove(id, everywhere = true)
    assertEquals(Outcome.DISABLED, r.outcome, r.toString())
    assertContains(r.message, "not removed")
    assertContains(r.message, "the action script cannot be written")
    assertTrue(Files.isRegularFile(staged), "the staged copy's source $staged must stay")
    assertNotNull(records.get(id)); assertFalse(records.get(id)!!.wanted)
    assertTrue(Files.isDirectory(sourceDir), "the source stays where it is")
  }

  /** Final review I4: an unsafe ~/.monet stops Disable before anything is taken out. */
  @Test fun insecureWorkFolderBlocksDisable() = t {
    apply()
    Files.setPosixFilePermissions(paths.work, java.nio.file.attribute.PosixFilePermissions.fromString("rwx---r-x"))
    try {
      val r = lc.disable(id)
      assertEquals(Outcome.BLOCKED, r.outcome, r.toString())
      assertContains(r.message, "chmod 700 ~/.monet")
      assertNotNull(gw.loaded(id.pluginId)); assertTrue(records.get(id)!!.wanted)
    }
    finally {
      Files.setPosixFilePermissions(paths.work, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
    }
  }

  @Test fun removeDeletesJarTheIdeFoundDisabledAtStartup() = t {
    apply()
    // As after a restart with the id switched off: its jar is in the plugins folder, nothing is loaded.
    gw.uninstall(id.pluginId); gw.disabledIds += id.pluginId
    gw.installAndLoad(applied.currentJar(id)!!); gw.inPluginSetNotLoaded += id.pluginId
    assertNotNull(gw.installedJar(id.pluginId))
    val swapsBefore = gw.swapCalls.size
    val r = lc.remove(id, false)
    assertEquals(Outcome.REMOVED, r.outcome); assertNull(gw.installedJar(id.pluginId)); assertContains(r.message, "its jar is deleted")
    assertEquals(swapsBefore, gw.swapCalls.size) // never uninstalled live
  }

  @Test fun removeDeletesLeftoverJarWhenUninstallFoundNothing() = t {
    apply(); gw.uninstallResult = UninstallResult.NOT_INSTALLED
    lc.remove(id, false)
    assertTrue("deleteUnloadedJar:${id.pluginId}" in gw.calls); assertNull(gw.installedJar(id.pluginId))
  }

  @Test fun disableWhileBlockedChangesNothing() = t {
    apply()
    ui.quiet = QuietResult.Blocked("Settings")
    val r = lc.disable(id)
    assertEquals(Outcome.BLOCKED, r.outcome); assertContains(r.message, "Settings")
    assertTrue(records.get(id)!!.wanted); assertNotNull(gw.loaded(id.pluginId)); assertEquals(listOf("install"), gw.swapCalls)
    assertEquals(setOf("health-panel"), ownStateFileIds()); assertFalse("hideAndClose" in ui.calls) // the first apply hid nothing
  }

  @Test fun disableWhenUnloadNeedsRestart() = t {
    apply(); gw.uninstallResult = UninstallResult.NEEDS_RESTART
    val r = lc.disable(id)
    assertEquals(Outcome.RESTART_NEEDED, r.outcome); assertFalse(records.get(id)!!.wanted)
    // Still loaded until the restart: its windows come back; nothing is staged to install it again.
    assertEquals("uninstall", gw.swapCalls.last()); assertEquals(listOf("afterUninstall", "restore"), ui.calls.takeLast(2))
    assertTrue(applied.pending().isEmpty()); assertTrue(gw.stagedByUs().isEmpty())
  }

  @Test fun enableWhenAlreadyOnSwapsNothing() = t {
    apply()
    val r = lc.enable(id)
    assertEquals(Outcome.ENABLED, r.outcome); assertContains(r.message, "already on"); assertEquals(listOf("install"), gw.swapCalls)
  }

  @Test fun twoRemovesInTheSameSecondGetDistinctTrashFolders() = t {
    apply(); lc.remove(id, false)
    create(); apply(); lc.remove(id, false)
    val names = paths.trash.listDirectoryEntries().map { it.name }.sorted()
    assertEquals(listOf("health-panel-20261128T101530", "health-panel-20261128T101530-2"), names)
  }

  private companion object {
    const val OWN_IDE = "IntelliJIdea2026.3"
    val HEALTH =
      """
      <idea-plugin>
        <name>Health Panel</name>
        <extensions defaultExtensionNs="com.intellij">
          <toolWindow id="Health" factoryClass="health.Factory" anchor="right"/>
        </extensions>
      </idea-plugin>
      """.trimIndent()
  }
}
