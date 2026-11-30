package com.gafner.monet.startup

import com.gafner.monet.compiler.CompileError
import com.gafner.monet.compiler.CompileResult
import com.gafner.monet.engine.ApplyPipeline
import com.gafner.monet.engine.FakeCompiler
import com.gafner.monet.engine.FakePlatformGateway
import com.gafner.monet.engine.FakeUiQuiescer
import com.gafner.monet.engine.Lifecycle
import com.gafner.monet.engine.Outcome
import com.gafner.monet.engine.PluginPackager
import com.gafner.monet.engine.Report
import com.gafner.monet.engine.pendingThisProcess
import com.gafner.monet.gateway.PluginInfo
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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Instant
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The IDE exiting in the middle of a job: an [Error], so the pipeline's handlers never swallow it and the real marks stay. */
class SimulatedExit : Error()

@OptIn(ExperimentalPathApi::class)
class StartupReconcilerTest {
  private lateinit var tmp: Path
  private lateinit var paths: MonetPaths
  private lateinit var gw: FakePlatformGateway
  private lateinit var ui: FakeUiQuiescer
  private lateinit var compiler: FakeCompiler
  private lateinit var records: RecordStore
  private lateinit var applied: AppliedStore
  private lateinit var ideState: IdeStateFile
  private lateinit var pipeline: ApplyPipeline
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val id = CustomizationId.parse("health-panel")!!
  /** Snapshot tree hash by the tag [apply] wrote into the source. */
  private val hashes = HashMap<String, String>()

  @BeforeTest
  fun setUp() {
    tmp = Files.createTempDirectory("monet-reconcile-")
    paths = MonetPaths(tmp.resolve("home"), tmp.resolve("private"), tmp.resolve("config"))
    gw = FakePlatformGateway(tmp.resolve("plugins"))
    ui = FakeUiQuiescer()
    compiler = FakeCompiler()
    records = RecordStore()
    applied = AppliedStore(paths)
    ideState = IdeStateFile(paths, "IntelliJIdea2026.3")
    pipeline = pipelineOn(gw)
  }

  @AfterTest
  fun tearDown() {
    scope.cancel()
    tmp.deleteRecursively()
  }

  private fun pipelineOn(g: FakePlatformGateway) =
    ApplyPipeline(g, compiler, PluginPackager(g), SnapshotCopier(), records, applied, ui, paths, ideState, scope)

  /** The reconciler of an IDE whose gateway is [g] (normally a [FakePlatformGateway.restartedGateway]). */
  private fun reconciler(g: FakePlatformGateway): StartupReconciler {
    val p = pipelineOn(g)
    return StartupReconciler(g, records, applied, p, Lifecycle(g, records, applied, ui, paths, ideState, p, clock = { Instant.EPOCH }), paths)
  }

  private fun reconcile(g: FakePlatformGateway): List<Report> = runBlocking { reconciler(g).reconcile() }

  private fun writeSource(of: CustomizationId, tag: String) {
    val dir = paths.ensureSecureDir(paths.customizations.resolve(of.value))
    dir.resolve("plugin.xml").writeText(HEALTH.replace("Health Panel", "Panel ${of.value}").replace("\"Health\"", "\"Health-${of.value}\""))
    dir.resolve("src").createDirectories().resolve("A.kt").writeText("// $tag\nclass A\n")
    hashes[tag] = pipeline.currentSourceHash(of)!!
  }

  private fun apply(tag: String = "h1", of: CustomizationId = id): Report {
    writeSource(of, tag)
    return runBlocking { pipeline.apply(of) }
  }

  /** Applies [tag] and lets the IDE exit at the install, after the old version was uninstalled (crash table row 1). */
  private fun applyAndExitAtInstall(tag: String, of: CustomizationId = id) {
    gw.onInstall = { throw SimulatedExit() }
    assertFailsWith<SimulatedExit> { apply(tag, of) }
    gw.onInstall = {}
  }

  private fun installed(of: CustomizationId = id): Path = gw.pluginsDir().resolve(of.jarName)

  private fun sha(p: Path): String = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)).joinToString("") { "%02x".format(it) }

  private fun FakePlatformGateway.installs(of: CustomizationId = id) = calls.filter { it == "installAndLoad:${of.pluginId}" }

  private fun List<Report>.of(of: CustomizationId = id): Report = single { it.id == of.value }

  // ---- the brief's tests ----

  @Test fun installsPendingBuildFirst() {
    // Named so that the in-flight one sorts first: the order must come from the phases, not the names.
    val a = CustomizationId.parse("zeta-pending")!!
    val b = CustomizationId.parse("alpha-in-flight")!!
    gw.preflight = Preflight.RestartNeeded(emptyList(), "the IDE has a restart pending")
    assertEquals(Outcome.RESTART_NEEDED, apply("a1", a).outcome)
    gw.preflight = Preflight.Clear
    assertEquals(Outcome.LOADED, apply("b1", b).outcome)
    applyAndExitAtInstall("b2", b)

    val fresh = gw.restartedGateway()
    val reports = reconcile(fresh)
    val installs = fresh.calls.filter { it.startsWith("installAndLoad:") }
    assertEquals(listOf("installAndLoad:${a.pluginId}", "installAndLoad:${b.pluginId}"), installs)
    assertTrue(applied.pending().isEmpty()); assertTrue(applied.inFlight().isEmpty())
    assertEquals(Outcome.LOADED, reports.of(a).outcome); assertTrue(records.get(a)!!.wanted)
    assertEquals(hashes["b2"], applied.currentHash(b))
  }

  @Test fun crashBetweenUninstallAndInstallRecoversAtStartup() {
    apply()
    applyAndExitAtInstall("h2")
    assertEquals(1, applied.inFlight().size)

    val fresh = gw.restartedGateway()
    reconcile(fresh)
    assertTrue(records.get(id)!!.wanted); assertEquals(hashes["h2"], applied.currentHash(id)); assertTrue(applied.inFlight().isEmpty())
    assertEquals(sha(applied.currentJar(id)!!), sha(installed()))
  }

  @Test fun truncatedJarIsReplaced() {
    apply()
    val bytes = Files.readAllBytes(installed())
    Files.write(installed(), bytes.copyOf(bytes.size / 2))

    val fresh = gw.restartedGateway()
    val r = reconcile(fresh).of()
    assertEquals(Outcome.LOADED, r.outcome); assertEquals(1, fresh.installs().size)
    assertEquals(sha(applied.currentJar(id)!!), sha(installed())); assertTrue(records.get(id)!!.wanted)
  }

  @Test fun rebuildsWhenBranchDiffers() {
    apply()
    val hash = applied.currentHash(id)!!
    records.put(records.get(id)!!.copy(builtForBranch = "253"))
    paths.customizations.resolve(id.value).resolve("src/A.kt").writeText("broken")
    compiler.calls = 0

    val fresh = gw.restartedGateway()
    val r = reconcile(fresh).of()
    assertEquals(Outcome.LOADED, r.outcome); assertEquals(1, compiler.calls)
    assertTrue(compiler.lastRequest!!.sources.startsWith(applied.snapshotDir(id, hash)!!))
    assertFalse(compiler.lastRequest!!.sources.startsWith(paths.customizations))
    assertEquals("263", records.get(id)!!.builtForBranch); assertEquals(hash, applied.currentHash(id))
  }

  @Test fun userUninstallSetsWantedOff() {
    apply()
    Files.delete(installed())

    val fresh = gw.restartedGateway()
    reconcile(fresh)
    assertFalse(records.get(id)!!.wanted); assertTrue(fresh.installs().isEmpty()); assertNull(fresh.installedJar(id.pluginId))
  }

  @Test fun pluginsPageDisabledSetsWantedOff() {
    apply()
    gw.disabledIds += id.pluginId

    val fresh = gw.restartedGateway()
    val r = reconcile(fresh).of()
    val record = records.get(id)!!
    assertFalse(record.wanted); assertEquals("switched off in Plugins settings", record.reconcileState)
    assertFalse("installAndLoad:${id.pluginId}" in fresh.calls); assertFalse("uninstall:${id.pluginId}" in fresh.calls)
    assertEquals(Outcome.DISABLED, r.outcome); assertNotNull(fresh.installedJar(id.pluginId))
  }

  @Test fun missingSnapshotSaysNeedsApply() {
    apply()
    applied.drop(id)
    compiler.calls = 0

    val fresh = gw.restartedGateway()
    reconcile(fresh)
    assertEquals("needs Apply", records.get(id)!!.reconcileState); assertEquals(0, compiler.calls); assertTrue(fresh.installs().isEmpty())
  }

  @Test fun changedSourceIsFlaggedNotCompiled() {
    apply()
    paths.customizations.resolve(id.value).resolve("src/A.kt").writeText("// changed\nclass A\n")
    compiler.calls = 0

    val fresh = gw.restartedGateway(loadInstalled = true)
    val r = reconcile(fresh).of()
    assertEquals(Outcome.LOADED, r.outcome); assertEquals("Changed since the last apply", r.note)
    assertEquals(0, compiler.calls); assertTrue(fresh.installs().isEmpty()); assertEquals("loaded", records.get(id)!!.reconcileState)
  }

  @Test fun unknownPrefixedPluginIsReportedNotLoaded() {
    val stray = "com.gafner.monet.c.0123456789ab"
    gw.extraInstalled += PluginInfo(stray, "1", "Customization: Stray", tmp.resolve("plugins/monet-0123456789ab.jar"))

    val fresh = gw.restartedGateway()
    val r = reconcile(fresh).single { it.id == stray }
    assertContains(r.message, "unknown customization"); assertNotEquals(Outcome.LOADED, r.outcome)
    assertTrue(fresh.calls.none { it.startsWith("installAndLoad:") || it.startsWith("uninstall:") })
  }

  @Test fun preflightRestartLeavesRestartToApply() {
    apply()
    Files.delete(installed())
    // Not seen installed last time (a rollback that could not put it back, ruling 4): the jar is to be put back, not taken off.
    records.put(records.get(id)!!.copy(lastSeenInstalled = false))

    val fresh = gw.restartedGateway()
    fresh.preflight = Preflight.RestartNeeded(emptyList(), "the IDE has a restart pending")
    val r = reconcile(fresh).of()
    assertEquals(Outcome.RESTART_NEEDED, r.outcome); assertEquals("restart to apply", records.get(id)!!.reconcileState)
    assertTrue(records.get(id)!!.wanted); assertEquals(1, applied.pending().size)
  }

  @Test fun assignsUpdateSourceToOurOwnPlugin() {
    reconcile(gw)
    assertTrue("assignUpdateSource:com.gafner.monet" in gw.calls)
  }

  @Test fun reconcileReportNamesEachIdNotLoaded() {
    val r = reconcileReport(listOf(Report(Outcome.LOADED, "a", "ok"), Report(Outcome.RESTART_NEEDED, "b", "x")))
    assertEquals(Outcome.LOADED, r.outcome); assertEquals("*", r.id); assertEquals(listOf("b: RESTART_NEEDED x"), r.problems)
    assertEquals("2 checked, 1 need attention", r.message)
  }

  // ---- the carried rulings ----

  /** Ruling 1: the durable marks win over a record that was lost (the record store is saved lazily). */
  @Test fun lostRecordIsRewrittenFromTheInFlightMark() {
    apply()
    applyAndExitAtInstall("h2")
    records.remove(id)

    val fresh = gw.restartedGateway()
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    val record = records.get(id)!!
    assertTrue(record.wanted); assertEquals(hashes["h2"], record.appliedHash); assertEquals(hashes["h2"], applied.currentHash(id))
    assertTrue(applied.inFlight().isEmpty())
  }

  /** Ruling 2 (crash table row 3): the IDE loaded the in-flight build itself; it becomes current, nothing is installed again. */
  @Test fun inFlightBuildTheIdeLoadedBecomesCurrent() {
    apply()
    applyAndExitAtInstall("h2")
    // The copy had finished: the new jar is in the plugins folder, and the IDE loads it at the next start.
    Files.copy(applied.inFlight().single().second, installed())

    val fresh = gw.restartedGateway(loadInstalled = true)
    val r = reconcile(fresh).of()
    assertEquals(Outcome.LOADED, r.outcome); assertTrue(fresh.installs().isEmpty())
    assertEquals(hashes["h2"], applied.currentHash(id)); assertEquals(hashes["h2"], records.get(id)!!.appliedHash)
    assertTrue(applied.inFlight().isEmpty()); assertTrue(records.get(id)!!.wanted)
  }

  /** Ruling 3: a record one step behind `current` (an exit before the lazy record save) is rewritten from `current`. */
  @Test fun recordOneStepBehindCurrentIsRewritten() {
    apply()
    val behind = records.get(id)!!
    apply("h2")
    records.put(behind)

    val fresh = gw.restartedGateway(loadInstalled = true)
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    assertEquals(hashes["h2"], records.get(id)!!.appliedHash); assertEquals(2, records.get(id)!!.version)
    assertTrue(fresh.installs().isEmpty()); assertEquals(hashes["h2"], applied.currentHash(id))
  }

  /** Ruling 4: a rollback whose last-good reinstall failed leaves no jar; startup puts `current` back. */
  @Test fun failedRollbackIsRepairedFromCurrent() {
    apply()
    gw.onInstall = { throw IllegalStateException("disk full") }
    val failed = apply("h2")
    gw.onInstall = {}
    assertEquals(Outcome.LOAD_FAILED, failed.outcome); assertEquals(false, failed.oldVersionBack)
    assertNull(gw.installedJar(id.pluginId)); assertFalse(records.get(id)!!.lastSeenInstalled)
    assertTrue(applied.inFlight().isEmpty()); assertEquals(hashes["h1"], applied.currentHash(id))

    val fresh = gw.restartedGateway()
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    assertEquals(sha(applied.currentJar(id)!!), sha(installed())); assertTrue(records.get(id)!!.wanted)
    assertEquals(hashes["h1"], applied.currentHash(id))
  }

  /** Ruling 5: a failed build left installed (its uninstall needed a restart) is replaced with `current`. */
  @Test fun installedJarOtherThanCurrentIsReplaced() {
    apply()
    var uninstalls = 0
    gw.onUninstall = { if (++uninstalls == 2) gw.uninstallResult = UninstallResult.NEEDS_RESTART }
    gw.nextLoadMissesExtensions = true
    val failed = apply("h2")
    assertEquals(Outcome.LOAD_FAILED, failed.outcome)
    assertEquals(hashes["h1"], applied.currentHash(id))
    assertTrue(sha(installed()) != sha(applied.currentJar(id)!!))

    val fresh = gw.restartedGateway(loadInstalled = true)
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    assertEquals(sha(applied.currentJar(id)!!), sha(installed())); assertEquals(1, fresh.installs().size)
    assertEquals(hashes["h1"], applied.currentHash(id))
  }

  /**
   * Ruling 5 as the real IDE ends it: the refused uninstall deleted the failed build at the restart. No jar, but not seen installed
   * by the rollback: `current` goes back, it is not taken for an uninstall on the Plugins page.
   */
  @Test fun failedBuildTheIdeDeletedAtRestartIsNotTakenForAnUninstall() {
    apply()
    var uninstalls = 0
    gw.onUninstall = { if (++uninstalls == 2) gw.uninstallResult = UninstallResult.NEEDS_RESTART }
    gw.nextLoadMissesExtensions = true
    assertEquals(Outcome.LOAD_FAILED, apply("h2").outcome)
    Files.delete(installed())

    val fresh = gw.restartedGateway()
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    assertTrue(records.get(id)!!.wanted); assertEquals(sha(applied.currentJar(id)!!), sha(installed()))
  }

  /** Ruling 7: what the user switched off stays off; the reconciler installs nothing for it. */
  @Test fun disabledCustomizationIsNeverSwitchedBackOn() {
    apply()
    val p = pipelineOn(gw)
    runBlocking { Lifecycle(gw, records, applied, ui, paths, ideState, p, clock = { Instant.EPOCH }).disable(id) }
    assertFalse(records.get(id)!!.wanted)

    val fresh = gw.restartedGateway()
    val r = reconcile(fresh).of()
    assertEquals(Outcome.DISABLED, r.outcome); assertFalse(records.get(id)!!.wanted)
    assertTrue(fresh.installs().isEmpty()); assertNull(fresh.installedJar(id.pluginId))
    // A second start changes nothing either.
    reconcile(fresh.restartedGateway())
    assertFalse(records.get(id)!!.wanted)
  }

  /**
   * Ruling 1: an in-flight build that cannot run here loses its mark, and the record is checked as after an interrupted swap:
   * the missing jar (the swap uninstalled it) is not taken for an uninstall on the Plugins page, `current` goes back.
   */
  @Test fun inFlightBuildThatCannotRunFallsBackToCurrent() {
    apply()
    applyAndExitAtInstall("h2")
    val inFlightJar = applied.inFlight().single().second
    Files.write(inFlightJar, byteArrayOf(1, 2, 3))

    val fresh = gw.restartedGateway()
    val r = reconcile(fresh).of()
    assertEquals(Outcome.INVALID, r.outcome); assertContains(r.message, "the build before it: loaded")
    assertTrue(records.get(id)!!.wanted); assertEquals("loaded", records.get(id)!!.reconcileState)
    assertEquals(hashes["h1"], applied.currentHash(id)); assertEquals(sha(applied.currentJar(id)!!), sha(installed()))
    assertTrue(applied.inFlight().isEmpty())
  }

  private fun lifecycleOn(g: FakePlatformGateway) = Lifecycle(g, records, applied, ui, paths, ideState, pipelineOn(g), clock = { Instant.EPOCH })

  // ---- fix round 1 ----

  /** I1: the first apply's record never reached the disk; `current` and the installed jar did. Rewritten, not "unknown". */
  @Test fun lostFirstRecordIsRecreatedFromTheAppliedStore() {
    apply()
    records.remove(id)

    val fresh = gw.restartedGateway(loadInstalled = true)
    val reports = reconcile(fresh)
    assertEquals(Outcome.LOADED, reports.of().outcome); assertTrue(reports.none { it.id == id.pluginId })
    val record = records.get(id)!!
    assertTrue(record.wanted); assertEquals(hashes["h1"], record.appliedHash); assertEquals("Panel ${id.value}", record.name)
    assertTrue(fresh.installs().isEmpty())
  }

  /** I1: the same with the source folder gone as well: the applied store alone names the id. */
  @Test fun lostRecordWithoutSourceFolderIsRecreatedFromTheAppliedStore() {
    apply()
    records.remove(id)
    paths.customizations.resolve(id.value).deleteRecursively()

    val reports = reconcile(gw.restartedGateway(loadInstalled = true))
    assertEquals(Outcome.LOADED, reports.of().outcome); assertTrue(reports.none { it.id == id.pluginId })
    assertTrue(records.get(id)!!.wanted)
  }

  /** I2: a rebuild for this IDE that does not compile changes nothing in the IDE and says so. */
  @Test fun compileFailureAfterABranchChangeIsReported() {
    apply()
    records.put(records.get(id)!!.copy(builtForBranch = "253"))
    compiler.next = CompileResult.Failed(listOf(CompileError("/x/A.kt", 1, 1, "unresolved reference: gone")))

    val fresh = gw.restartedGateway()
    val r = reconcile(fresh).of()
    assertEquals(Outcome.COMPILE_FAILED, r.outcome); assertEquals("unresolved reference: gone", r.errors.single().message)
    assertEquals("compile failed", records.get(id)!!.reconcileState); assertTrue(fresh.installs().isEmpty())
  }

  /** I2: a rebuild that does not load is taken out and stays off; it is never "put back" (it is `current` itself). */
  @Test fun loadFailureAfterABranchChangeStaysOffAndKeepsTheSnapshot() {
    apply()
    val hash = applied.currentHash(id)!!
    records.put(records.get(id)!!.copy(builtForBranch = "253"))

    val fresh = gw.restartedGateway()
    fresh.nextLoadMissesExtensions = true
    val r = reconcile(fresh).of()
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(false, r.oldVersionBack); assertContains(r.message, "stays off")
    assertEquals(1, fresh.installs().size); assertNull(fresh.installedJar(id.pluginId)); assertNull(fresh.loaded(id.pluginId))
    val record = records.get(id)!!
    assertFalse(record.wanted); assertContains(record.note!!, "load failed"); assertEquals("load failed", record.reconcileState)
    assertNotNull(applied.snapshotDir(id, hash)); assertEquals(hash, applied.currentHash(id))
    // The next start leaves it off.
    reconcile(fresh.restartedGateway())
    assertFalse(records.get(id)!!.wanted)
  }

  /** Minor 1: adopting a build the IDE already runs gives it its update source. */
  @Test fun adoptedBuildGetsItsUpdateSource() {
    apply()
    applyAndExitAtInstall("h2")
    Files.copy(applied.inFlight().single().second, installed())
    val fresh = gw.restartedGateway(loadInstalled = true)
    reconcile(fresh)
    assertTrue("assignUpdateSource:${id.pluginId}" in fresh.calls)
  }

  /** Minor 2: a mark of an id switched off, with no record and nothing in the IDE, is cleared, not reported at every start. */
  @Test fun markOfASwitchedOffIdWithoutRecordIsCleared() {
    apply()
    applyAndExitAtInstall("h2")
    records.remove(id)
    gw.disabledIds += id.pluginId

    reconcile(gw.restartedGateway())
    assertTrue(applied.inFlight().isEmpty()); assertTrue(applied.pending().isEmpty())
  }

  /** Minor 3: crash table row 2, a cut-off copy and the in-flight mark: the jar is replaced by the in-flight build. */
  @Test fun cutOffCopyWithTheInFlightMarkIsReplaced() {
    apply()
    applyAndExitAtInstall("h2")
    val bytes = Files.readAllBytes(applied.inFlight().single().second)
    Files.write(installed(), bytes.copyOf(bytes.size / 2))

    val fresh = gw.restartedGateway()
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    assertEquals(hashes["h2"], applied.currentHash(id)); assertEquals(sha(applied.currentJar(id)!!), sha(installed()))
    assertTrue(applied.inFlight().isEmpty())
  }

  /** Minor 3: the right jar is installed but the IDE did not load it at startup: installed again from `current`. */
  @Test fun rightJarNotLoadedIsInstalledAgain() {
    apply()
    val fresh = gw.restartedGateway()
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    assertEquals(1, fresh.installs().size); assertNotNull(fresh.loaded(id.pluginId)); assertEquals("loaded", records.get(id)!!.reconcileState)
  }

  /** Minor 3: pending and in-flight marks for the same build (a refused uninstall cut off): installed once, both cleared. */
  @Test fun pendingAndInFlightMarksForTheSameBuildInstallOnce() {
    apply()
    applyAndExitAtInstall("h2")
    applied.markPending(id, applied.inFlight().single().second)

    val fresh = gw.restartedGateway()
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    assertEquals(1, fresh.installs().size); assertTrue(applied.pending().isEmpty()); assertTrue(applied.inFlight().isEmpty())
    assertEquals(hashes["h2"], applied.currentHash(id))
  }

  /** Minor 3: an Enable cut off mid-swap after a Disable: the mark is newer than `wanted = off`, and wins. */
  @Test fun markWinsOverWantedOff() {
    apply()
    runBlocking { lifecycleOn(gw).disable(id) }
    gw.onInstall = { throw SimulatedExit() }
    assertFailsWith<SimulatedExit> { runBlocking { lifecycleOn(gw).enable(id) } }
    assertFalse(records.get(id)!!.wanted); assertEquals(1, applied.inFlight().size)

    val fresh = gw.restartedGateway()
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    assertTrue(records.get(id)!!.wanted); assertNotNull(fresh.loaded(id.pluginId)); assertTrue(applied.inFlight().isEmpty())
  }

  /** Minor 3: a failure while checking one id is its INTERNAL_ERROR; its marks stay, so the next start tries again. */
  @Test fun internalErrorKeepsTheMarks() {
    apply()
    applyAndExitAtInstall("h2")
    val fresh = gw.restartedGateway()
    fresh.onPreflight = { throw IllegalStateException("gateway broke") }
    val r = reconcile(fresh).of()
    assertEquals(Outcome.INTERNAL_ERROR, r.outcome); assertContains(r.message, "gateway broke")
    assertEquals(1, applied.inFlight().size); assertEquals("internal error", records.get(id)!!.reconcileState)

    val next = fresh.restartedGateway()
    assertEquals(Outcome.LOADED, reconcile(next).of().outcome); assertEquals(hashes["h2"], applied.currentHash(id))
  }

  /** Minor 7: a mark's build that cannot run and is `current` too is tried once, not again for the record. */
  @Test fun markBuildThatIsCurrentIsNotTriedTwice() {
    apply()
    applied.markPending(id, applied.currentJar(id)!!)

    val fresh = gw.restartedGateway()
    fresh.extensionPoints.remove("com.intellij.toolWindow")
    val r = reconcile(fresh).of()
    assertEquals(Outcome.INVALID, r.outcome); assertFalse("the build before it" in r.message)
    assertEquals(1, fresh.calls.count { it == "extensionPoint:com.intellij.toolWindow" }); assertTrue(applied.pending().isEmpty())
  }

  /** The IDE ran the staged install of a pending build itself: it is adopted, not installed again. */
  @Test fun pendingBuildTheIdeAlreadyInstalledIsAdopted() {
    gw.preflight = Preflight.RestartNeeded(emptyList(), "the IDE has a restart pending")
    apply()
    // The IDE's startup script copied the staged jar in.
    Files.createDirectories(gw.pluginsDir())
    Files.copy(applied.pending().single().second, installed())

    val fresh = gw.restartedGateway(loadInstalled = true)
    assertEquals(Outcome.LOADED, reconcile(fresh).of().outcome)
    assertTrue(fresh.installs().isEmpty()); assertTrue(applied.pending().isEmpty())
    assertEquals(hashes["h1"], applied.currentHash(id)); assertTrue(records.get(id)!!.wanted); assertEquals("loaded", records.get(id)!!.reconcileState)
  }

  /**
   * Final review I1 (spec item #7): a pending build of the previous IDE session. The IDE ran (and deleted) its startup script at
   * the restart, so that mark has no pending command left and must not make its own install wait: it loads live at startup, and
   * nothing makes the rest of the session wait either.
   */
  @Test fun pendingBuildOfAnEarlierSessionInstallsLiveAtStartup() {
    gw.preflight = Preflight.RestartNeeded(emptyList(), "the IDE has a restart pending")
    assertEquals(Outcome.RESTART_NEEDED, apply("h1").outcome)
    gw.preflight = Preflight.Clear
    // This IDE process started an hour after the earlier session wrote the mark.
    val start = Instant.now()
    Files.setLastModifiedTime(paths.applied.resolve(id.hash12).resolve("pending"), FileTime.from(start.minusSeconds(3600)))

    val fresh = gw.restartedGateway()
    fresh.pendingRestart = { pendingThisProcess(applied, start) }
    val r = reconcile(fresh).of()
    assertEquals(Outcome.LOADED, r.outcome, r.message)
    assertTrue(fresh.stagedByUs().isEmpty()); assertTrue(applied.pending().isEmpty())
    assertEquals(hashes["h1"], applied.currentHash(id)); assertNotNull(fresh.loaded(id.pluginId))
    // The next apply of this session loads live too.
    writeSource(id, "h2")
    assertEquals(Outcome.LOADED, runBlocking { pipelineOn(fresh).apply(id) }.outcome)
  }

  /**
   * The control of the test above: a mark written in this IDE process (Monet reloaded itself, the JVM stayed) still waits, since
   * the IDE's startup script still holds its copy command.
   */
  @Test fun pendingBuildOfThisProcessStillWaits() {
    val start = Instant.now().minusSeconds(60)
    gw.preflight = Preflight.RestartNeeded(emptyList(), "the IDE has a restart pending")
    assertEquals(Outcome.RESTART_NEEDED, apply("h1").outcome)
    gw.preflight = Preflight.Clear

    val reloaded = gw.restartedGateway()
    reloaded.pendingRestart = { pendingThisProcess(applied, start) }
    val r = reconcile(reloaded).of()
    assertEquals(Outcome.RESTART_NEEDED, r.outcome, r.message)
    assertTrue(reloaded.installs().isEmpty()); assertEquals(1, applied.pending().size)
  }

  private companion object {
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
