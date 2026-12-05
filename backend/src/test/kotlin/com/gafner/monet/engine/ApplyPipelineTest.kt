package com.gafner.monet.engine

import com.gafner.monet.compiler.CompileError
import com.gafner.monet.compiler.CompileResult.Failed
import com.gafner.monet.gateway.AttributedError
import com.gafner.monet.gateway.ExtensionPointInfo
import com.gafner.monet.gateway.InstallResult
import com.gafner.monet.gateway.Preflight.RestartNeeded
import com.gafner.monet.gateway.UninstallResult
import com.gafner.monet.snapshot.SnapshotCopier
import com.gafner.monet.store.AppliedStore
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.IdeStateFile
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.RecordStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalPathApi::class, ExperimentalCoroutinesApi::class)
class ApplyPipelineTest {
  private class Xml(val text: String)

  private lateinit var tmp: Path
  private lateinit var paths: MonetPaths
  private lateinit var sourceDir: Path
  private lateinit var gw: FakePlatformGateway
  private lateinit var ui: FakeUiQuiescer
  private lateinit var compiler: FakeCompiler
  private lateinit var records: RecordStore
  private lateinit var applied: AppliedStore
  private lateinit var ideState: IdeStateFile
  private lateinit var pipeline: ApplyPipeline
  private val log = ArrayList<String>()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val id = CustomizationId.parse("health-panel")!!
  /** Snapshot tree hash by the tag [apply] wrote into the source. */
  private val hashes = HashMap<String, String>()

  @BeforeTest
  fun setUp() {
    tmp = Files.createTempDirectory("monet-pipeline-")
    paths = MonetPaths(tmp.resolve("home"), tmp.resolve("private"), tmp.resolve("config"))
    // Through MonetPaths, as the engine creates it: ~/.monet must be 0700.
    sourceDir = paths.ensureSecureDir(paths.customizations.resolve(id.value))
    gw = FakePlatformGateway(tmp.resolve("plugins"), log)
    ui = FakeUiQuiescer(log)
    compiler = FakeCompiler()
    records = RecordStore()
    applied = AppliedStore(paths)
    ideState = IdeStateFile(paths, "IntelliJIdea2026.3")
    pipeline = newPipeline()
  }

  @AfterTest
  fun tearDown() {
    scope.cancel()
    tmp.deleteRecursively()
  }

  private fun newPipeline(quietWait: Duration = 10.seconds, scope: CoroutineScope = this.scope) =
    ApplyPipeline(gw, compiler, PluginPackager(gw), SnapshotCopier(), records, applied, ui, paths, ideState, scope, quietWait)

  private fun writeSource(tag: String, xml: Xml) {
    sourceDir.resolve("plugin.xml").writeText(xml.text)
    sourceDir.resolve("src").createDirectories().resolve("A.kt").writeText("// $tag\nclass A\n")
    hashes[tag] = pipeline.currentSourceHash(id)!!
  }

  private fun apply(tag: String = "h1"): Report = apply(HEALTH, tag)

  private fun apply(xml: Xml, tag: String = "h1"): Report {
    writeSource(tag, xml)
    return runBlocking { pipeline.apply(id) }
  }

  private fun applyWithQuietWait(quietWait: Duration, tag: String = "h1"): Report {
    pipeline = newPipeline(quietWait)
    return apply(tag)
  }

  private fun interleaved(): List<String> = log.toList()

  private fun sha(p: Path): String = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)).joinToString("") { "%02x".format(it) }

  private val err = CompileError("/x/A.kt", 1, 1, "boom")
  private val loadErr = AttributedError(1L, "load boom", "java.lang.IllegalStateException: load boom\n\tat x.A")

  @Test fun firstApplyInstallsOnly() { assertEquals(Outcome.LOADED, apply().outcome); assertEquals(listOf("install"), gw.swapCalls) }

  @Test fun secondApplyUninstallsThenInstalls() { apply(); apply("h2"); assertEquals(listOf("install", "uninstall", "install"), gw.swapCalls) }

  @Test fun recordsAfterLoad() {
    apply()
    val r = records.get(id)!!
    assertTrue(r.wanted); assertEquals("Health Panel", r.name); assertEquals("263", r.builtForBranch); assertTrue(r.lastSeenInstalled)
    assertEquals(hashes["h1"], r.appliedHash)
  }

  @Test fun invalidStopsBeforeCompile() {
    val r = apply(Xml("<idea-plugin><name>X</name><content><module name=\"a\"/></content></idea-plugin>"))
    assertEquals(Outcome.INVALID, r.outcome); assertEquals(0, compiler.calls); assertTrue(gw.swapCalls.isEmpty())
  }

  // ---- icons (a new Apply checks them; a rebuild does not) ----

  private fun withIcon(icon: String) = Xml(HEALTH.text.replace("""anchor="right"""", """anchor="right" icon="$icon""""))

  private fun writeIconFile() {
    sourceDir.resolve("resources/icons").createDirectories().resolve("x.svg").writeText("""<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16"/>""")
  }

  private fun refusal(ref: String) =
    """refused: icon "$ref" on <toolWindow> Health is not an icon of this IDE; use an AllIcons reference from https://intellij-icons.jetbrains.design/"""

  private fun pathRefusal(ref: String) =
    """refused: icon "$ref" on <toolWindow> Health names no file of this customization's resources/ folder (resources/icons/x.svg is """ +
      """written icon="/icons/x.svg"); or use an AllIcons reference from https://intellij-icons.jetbrains.design/"""

  @Test fun unknownIconIsInvalidBeforeCompile() {
    val r = apply(withIcon("AllIcons.Nope.Nope"))
    assertEquals(Outcome.INVALID, r.outcome); assertEquals(listOf(refusal("AllIcons.Nope.Nope")), r.problems)
    assertEquals(0, compiler.calls); assertTrue(gw.swapCalls.isEmpty())
  }

  @Test fun placeholderIconLoads() { assertEquals(Outcome.LOADED, apply(withIcon("AllIcons.Toolwindows.ToolWindowPalette")).outcome) }

  @Test fun ownResourceIconLoads() {
    writeIconFile()
    assertEquals(Outcome.LOADED, apply(withIcon("/icons/x.svg")).outcome)
    assertEquals(Outcome.LOADED, apply(withIcon("icons/x.svg"), "h2").outcome)
  }

  @Test fun pathsThatNameNothingPackedAreInvalid() {
    writeIconFile()
    listOf("/icons/none.svg", "/../plugin.xml", "/icons/../icons/x.svg", "//icons/x.svg", "/icons/X.svg", "/x.svg", "resources/icons/x.svg")
      .forEachIndexed { i, path ->
        val r = apply(withIcon(path), "p$i")
        assertEquals(Outcome.INVALID, r.outcome, path); assertEquals(listOf(pathRefusal(path)), r.problems, path)
      }
    // A NUL cannot even be written in XML: the parser refuses it before any icon is looked at.
    assertEquals(Outcome.INVALID, apply(withIcon("/icons/x\u0000.svg"), "nul").outcome)
    assertEquals(0, compiler.calls)
  }

  /** The gateway finds the declared plugins' class loaders once per Apply, not once per icon (each find reads the IDE layout). */
  @Test fun iconsShareOneLookupPerApply() {
    val xml = Xml(
      withIcon("AllIcons.Nodes.Plugin").text.replace(
        "</idea-plugin>",
        """<actions><action id="h.a" class="health.A" icon="AllIcons.Toolwindows.ToolWindowPalette"/>""" +
          """<action id="h.b" class="health.B" icon="AllIcons.Nodes.Plugin"/></actions></idea-plugin>""",
      ),
    )
    assertEquals(Outcome.LOADED, apply(xml).outcome)
    assertEquals(1, gw.calls.count { it.startsWith("iconLookup:") })
  }

  @Test fun rebuildDoesNotCheckIcons() {
    assertEquals(Outcome.LOADED, apply(withIcon("AllIcons.Nodes.Plugin")).outcome)
    gw.knownIcons.clear()
    val hash = records.get(id)!!.appliedHash!!
    assertEquals(Outcome.LOADED, runBlocking { pipeline.rebuild(id, hash) }.outcome)
  }

  @Test fun unknownExtensionPointIsInvalid() { gw.extensionPoints -= "com.intellij.toolWindow"; assertContains(apply().problems.single(), "com.intellij.toolWindow") }

  @Test fun nonDynamicExtensionPointIsInvalidBeforeCompile() {
    gw.extensionPoints["com.intellij.x"] = ExtensionPointInfo("com.intellij.x", false)
    val r = apply(USES_X)
    assertEquals(Outcome.INVALID, r.outcome); assertEquals(0, compiler.calls)
  }

  @Test fun reasonCannotLoadAfterPackagingIsInvalid() { gw.reasonCannotLoad = "uses components"; assertEquals(Outcome.INVALID, apply().outcome); assertTrue(gw.swapCalls.isEmpty()) }

  @Test fun compileErrorLeavesRunningVersion() { apply(); compiler.next = Failed(listOf(err)); assertEquals(Outcome.COMPILE_FAILED, apply("h2").outcome); assertEquals(listOf("install"), gw.swapCalls) }

  @Test fun preflightRestartStagesAndMarksPending() {
    gw.preflight = RestartNeeded(listOf("x"), "…")
    val r = apply()
    assertEquals(Outcome.RESTART_NEEDED, r.outcome); assertEquals(listOf("x"), r.waitingPlugins); assertEquals(1, applied.pending().size)
    assertTrue(gw.swapCalls.none { it == "uninstall" })
  }

  @Test fun ownWindowsClosedBeforeQuietWait() { apply(); assertEquals(listOf("closeOwnedWindows", "waitForQuiet"), ui.calls.take(2)) }

  @Test fun quietWaitUsesTenSeconds() { apply(); assertEquals(10.seconds, ui.lastMax) }

  @Test fun blockedByDialogStagesNothingAndHidesNothing() {
    ui.quiet = QuietResult.Blocked("Settings")
    val r = apply()
    assertEquals(Outcome.BLOCKED, r.outcome); assertContains(r.message, "Settings"); assertTrue(applied.pending().isEmpty()); assertFalse("hideAndClose" in ui.calls)
  }

  @Test fun hidesAndRestoresAroundSwap() {
    apply(); apply("h2")
    assertEquals(listOf("hideAndClose", "uninstall", "afterUninstall", "install", "restore"), interleaved().takeLast(5))
  }

  @Test fun inFlightMarkedBeforeUninstall() {
    apply()
    var seen = -1
    gw.onUninstall = { seen = applied.inFlight().size }
    apply("h2")
    assertEquals(1, seen); assertTrue(applied.inFlight().isEmpty())
  }

  @Test fun unloadRefusedStagesForRestart() {
    apply(); gw.uninstallResult = UninstallResult.NEEDS_RESTART
    assertEquals(Outcome.RESTART_NEEDED, apply("h2").outcome); assertEquals(1, applied.pending().size)
  }

  @Test fun loadFailurePutsLastGoodBack() {
    apply(); gw.nextInstall = InstallResult.NeedsRestart("boom")
    val r = apply("h2")
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(true, r.oldVersionBack)
    // "last good" = the build loaded before this apply
    assertEquals(hashes["h1"], applied.currentHash(id)); assertEquals(sha(applied.currentJar(id)!!), sha(gw.lastInstalledJar!!))
  }

  @Test fun loadFailureWithoutLastGoodSaysSo() {
    gw.nextInstall = InstallResult.NeedsRestart("boom")
    val r = apply()
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(false, r.oldVersionBack); assertEquals(listOf("install"), gw.swapCalls)
  }

  @Test fun trueButNotLoadedIsReportedDisabled() {
    gw.nextInstall = InstallResult.Disabled
    val r = apply()
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertContains(r.message, "switched off in Plugins settings")
  }

  @Test fun reportListsEverythingAndMarksRunsOnItsOwn() {
    val r = apply(TOOL_WINDOW_AND_LISTENER)
    assertTrue(r.contributions.any { it.kind == "tool window" && !it.runsOnItsOwn })
    assertTrue(r.contributions.any { it.kind == "listener" && it.runsOnItsOwn })
  }

  @Test fun versionCounterGoesUpEachApply() { apply(); apply("h2"); assertEquals(2, records.get(id)!!.version) }

  @Test fun updateSourceAssignedAfterLoad() { apply(); assertTrue("assignUpdateSource:${id.pluginId}" in gw.calls) }

  @Test fun oldVersionNotFreedSetsNote() = runTest {
    // Built with this TestScope as `scope`, so the 20 s delay runs on virtual time.
    pipeline = newPipeline(scope = this)
    apply(); gw.oldLoaderStaysReachable = true; apply("h2")
    advanceTimeBy(21.seconds)
    assertEquals("old version still in memory; a restart frees it", records.get(id)!!.note)
  }

  @Test fun rebuildUsesSnapshotNotSource() {
    apply()
    sourceDir.resolve("src/A.kt").writeText("broken")
    val hash = records.get(id)!!.appliedHash!!
    assertEquals(Outcome.LOADED, runBlocking { pipeline.rebuild(id, hash) }.outcome)
    assertTrue(compiler.lastRequest!!.sources.startsWith(applied.snapshotDir(id, hash)!!))
  }

  /** A rebuild of `current` replaces its jar in place: when it fails to load, nothing earlier exists to put back, so none is. */
  @Test fun rebuildThatFailsToLoadIsNotPutBackAndStaysOff() {
    apply()
    val hash = records.get(id)!!.appliedHash!!
    gw.nextLoadMissesExtensions = true
    val r = runBlocking { pipeline.rebuild(id, hash) }
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(false, r.oldVersionBack); assertContains(r.message, "stays off")
    assertEquals(listOf("install", "uninstall", "install", "uninstall"), gw.swapCalls)
    assertFalse(records.get(id)!!.wanted); assertTrue(applied.inFlight().isEmpty()); assertTrue(applied.snapshotDir(id, hash) != null)
  }

  @Test fun gatewayCallThatHangsReturnsBlocked() {
    gw.preflightDelay = 1.hours
    val r = applyWithQuietWait(100.milliseconds)
    assertEquals(Outcome.BLOCKED, r.outcome); assertContains(r.message, "the IDE is busy"); assertTrue(gw.swapCalls.isEmpty())
  }

  @Test fun installAfterUninstallIsNotTimedOut() {
    apply(); gw.installDelay = 300.milliseconds
    assertEquals(Outcome.LOADED, applyWithQuietWait(100.milliseconds, "h2").outcome)
    assertEquals(listOf("install", "uninstall", "install"), gw.swapCalls)
  }

  @Test fun packMismatchIsInvalid() {
    gw.readBackIdOverride = "com.gafner.monet.c.000000000000"
    val r = apply()
    assertEquals(Outcome.INVALID, r.outcome); assertContains(r.problems.single(), "id"); assertTrue(gw.swapCalls.isEmpty())
  }

  @Test fun installAppliedSwapsWithoutCompiling() {
    apply(); compiler.calls = 0
    assertEquals(Outcome.LOADED, runBlocking { pipeline.installApplied(id) }.outcome)
    assertEquals(0, compiler.calls); assertEquals(listOf("install", "uninstall", "install"), gw.swapCalls); assertTrue(applied.inFlight().isEmpty())
  }

  @Test fun collidingIdIsInvalidBeforeCompile() {
    gw.collidingIds = listOf("x.say")
    val r = apply()
    assertEquals(Outcome.INVALID, r.outcome); assertTrue(r.problems.single().startsWith("refused: ")); assertContains(r.problems.single(), "x.say")
    assertEquals(0, compiler.calls); assertTrue(gw.swapCalls.isEmpty())
  }

  @Test fun passesOwnIdAsReplacing() {
    // also on a first apply (Task 9 contract)
    apply(); assertEquals(id.pluginId, gw.lastPreflightReplacing); assertTrue("collidingIds:${id.pluginId}" in gw.calls)
  }

  @Test fun compileErrorNamesTheSourceFileClaudeEdited() {
    compiler.respond = { req -> Failed(listOf(CompileError(req.sources.resolve("A.kt").toString(), 2, 18, "Type mismatch"))) }
    val e = apply().errors.single()
    assertEquals(paths.customizations.resolve("health-panel/src/A.kt").toString(), e.file); assertEquals(2, e.line)
  }

  @Test fun compilerThatCannotStartIsCompileFailed() {
    compiler.throwNext = IOException("cannot run java")
    val r = apply()
    assertEquals(Outcome.COMPILE_FAILED, r.outcome); assertContains(r.errors.single().message, "cannot run java")
    assertEquals("", r.errors.single().file); assertTrue(gw.swapCalls.isEmpty())
  }

  @Test fun loadErrorsReadBeforeRollback() {
    apply(); gw.nextInstall = InstallResult.NeedsRestart("boom"); gw.nextInstallErrors = listOf(loadErr)
    val r = apply("h2")
    // the rollback's install hides them from a later query
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(true, r.oldVersionBack); assertEquals(listOf(loadErr), r.loadErrors)
  }

  // Spec 6.7: an exception while loading puts the last good version back. 263 catches and logs what a plugin throws while it
  // loads (its listeners, its extensions' instances), so the install still answers "loaded": the attributed error decides.
  @Test fun errorAttributedDuringTheLoadIsALoadFailure() {
    apply(); gw.nextInstallErrors = listOf(loadErr)
    val r = apply("h2")
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(true, r.oldVersionBack); assertEquals(listOf(loadErr), r.loadErrors)
    assertContains(r.message, "load boom"); assertEquals(loadErr.stack, r.stack)
    assertEquals(hashes["h1"], records.get(id)!!.appliedHash)
  }

  @Test fun idDisabledAtIdeStartupIsNotInstalledLive() {
    gw.inPluginSetNotLoaded += id.pluginId
    val r = apply()
    assertEquals(Outcome.RESTART_NEEDED, r.outcome); assertEquals(1, applied.pending().size); assertTrue(gw.swapCalls.isEmpty())
  }

  // ---- fix round 1 ----

  @Test fun freedCheckKeepsADisableWrittenMeanwhile() = runTest {
    pipeline = newPipeline(scope = this)
    apply(); gw.oldLoaderStaysReachable = true; apply("h2")
    // A Disable (Task 15) runs within the 20 s: same applied hash, wanted off.
    records.put(records.get(id)!!.copy(wanted = false))
    advanceTimeBy(21.seconds)
    val r = records.get(id)!!
    assertFalse(r.wanted); assertEquals("old version still in memory; a restart frees it", r.note)
  }

  @Test fun freedCheckNeverWritesOverALaterLoadOfTheSameHash() = runTest {
    pipeline = newPipeline(scope = this)
    apply(); gw.oldLoaderStaysReachable = true; apply("h2")
    // A later job loaded the same build again within the 20 s (an Enable, a rebuild): another load time.
    val later = records.get(id)!!.copy(lastLoadedAt = records.get(id)!!.lastLoadedAt + 1)
    records.put(later)
    advanceTimeBy(21.seconds)
    assertEquals(later, records.get(id))
  }

  @Test fun startupDisabledAndStillDisabledIsSwitchedOff() {
    gw.inPluginSetNotLoaded += id.pluginId; gw.disabledIds += id.pluginId
    val r = apply()
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertContains(r.message, "switched off in Plugins settings")
    assertTrue(gw.swapCalls.isEmpty()); assertTrue(applied.pending().isEmpty()); assertTrue(gw.calls.none { it.startsWith("stageForRestart:") })
  }

  @Test fun disabledIdNotInPluginSetGoesThroughTheDisabledInstall() {
    gw.disabledIds += id.pluginId
    val r = apply()
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertContains(r.message, "switched off in Plugins settings"); assertEquals(false, r.oldVersionBack)
    assertEquals(listOf("install"), gw.swapCalls)
    assertTrue(gw.installedJar(id.pluginId) != null)
    // The IDE's state wins; current names the installed build, so startup does not "repair" it to another one.
    val rec = records.get(id)!!
    assertFalse(rec.wanted); assertTrue(rec.lastSeenInstalled); assertEquals(hashes["h1"], applied.currentHash(id)); assertTrue(applied.inFlight().isEmpty())
  }

  @Test fun compileErrorUnderTheRealSnapshotPathIsMapped() {
    // On macOS the temp folder is /var/..., a link to /private/var/...: the compiler may print either.
    compiler.respond = { req -> Failed(listOf(CompileError(req.sources.toRealPath().resolve("A.kt").toString(), 3, 1, "x"))) }
    assertEquals(paths.customizations.resolve("health-panel/src/A.kt").toString(), apply().errors.single().file)
  }

  @Test fun rollbackMovesTheInFlightMarkToTheLastGoodBuild() {
    apply()
    val marks = ArrayList<String?>()
    gw.onInstall = { marks += applied.inFlight().singleOrNull()?.second?.parent?.fileName?.toString() }
    gw.nextInstall = InstallResult.NeedsRestart("boom")
    apply("h2")
    assertEquals(listOf(hashes["h2"], hashes["h1"]), marks); assertTrue(applied.inFlight().isEmpty())
  }

  @Test fun rollbackUninstallRunsUnderTheLastGoodMark() {
    apply()
    val marks = ArrayList<String?>()
    gw.onUninstall = { marks += applied.inFlight().singleOrNull()?.second?.parent?.fileName?.toString() }
    // The watch the pipeline opens around the load reports the tool window point as never changed.
    gw.neverRegistered += "com.intellij.toolWindow"
    val r = apply("h2")
    assertEquals(Outcome.LOAD_FAILED, r.outcome); assertEquals(true, r.oldVersionBack)
    assertContains(r.message, "its extensions are not registered: com.intellij.toolWindow")
    // The swap's uninstall of h1 under h2's mark; the rollback's uninstall of the failed h2 already under h1's.
    assertEquals(listOf(hashes["h2"], hashes["h1"]), marks); assertTrue(applied.inFlight().isEmpty())
    assertEquals(listOf("install", "uninstall", "install", "uninstall", "install"), gw.swapCalls)
  }

  @Test fun unloadRefusedLeavesThePendingMarkAndNoInFlightMark() {
    apply(); gw.uninstallResult = UninstallResult.NEEDS_RESTART
    apply("h2")
    assertEquals(hashes["h2"], applied.pending().single().second.parent.fileName.toString()); assertTrue(applied.inFlight().isEmpty())
  }

  /**
   * Final review I1: the IDE only appends to its startup script, so a second "restart needed" apply used to leave the first
   * build's copy command, whose source prune then deleted ("Source file missing" at the next start, the whole script lost). The
   * fake keeps the script as 263 does (append on stage, remove on unstage).
   */
  @Test fun twoRestartNeededAppliesLeaveOneCopyWhoseSourceExists() {
    gw.preflight = RestartNeeded(emptyList(), "a restart is pending")
    assertEquals(Outcome.RESTART_NEEDED, apply("h1").outcome)
    assertEquals(Outcome.RESTART_NEEDED, apply("h2").outcome)
    // The second apply's finish already pruned; a third build and a prune with keep = 1 make sure the first build is gone.
    assertEquals(Outcome.RESTART_NEEDED, apply("h3").outcome)
    applied.prune(id, keep = 1)
    val copies = gw.scriptCopies.filter { it.fileName.toString() == id.jarName }
    assertEquals(1, copies.size, "$copies")
    assertTrue(Files.isRegularFile(copies.single()), "the staged copy's source ${copies.single()} must exist")
    assertEquals(hashes["h3"], copies.single().parent.fileName.toString())
    assertTrue(gw.calls.indexOf("unstage:${id.pluginId}") < gw.calls.indexOf("stageForRestart:${id.pluginId}"))
  }

  /** Spec item 12: the extension watch opened around the load is closed even when the install itself throws. */
  @Test fun testWatchIsClosedWhenTheInstallThrows() {
    gw.onInstall = { throw IOException("disk full") }
    val r = apply()
    assertEquals(Outcome.LOAD_FAILED, r.outcome, r.toString()); assertContains(r.message, "the install failed: disk full")
    assertEquals(listOf(listOf("com.intellij.toolWindow")), gw.watches.map { it.names })
    assertTrue(gw.watches.single().closed)
  }

  /** The watch is closed when the load is cancelled: `install` rethrows the cancellation, so the `try` is left abnormally. */
  @Test fun watchIsClosedWhenTheLoadIsCancelled() {
    gw.onInstall = { throw CancellationException("cancelled during the load") }
    kotlin.test.assertFailsWith<CancellationException> { apply() }
    assertTrue(gw.watches.single().closed)
  }

  /** The watch is closed when the settled error read throws after the load. */
  @Test fun watchIsClosedWhenTheErrorReadThrows() {
    gw.onSettledErrors = { throw IllegalStateException("log tap broken") }
    val e = kotlin.test.assertFailsWith<IllegalStateException> { apply() }
    assertEquals("log tap broken", e.message)
    assertTrue(gw.watches.single().closed)
  }

  /** Final review I1: a failed unstage stages nothing new, so the build an earlier copy names keeps its pending mark. */
  @Test fun unstageFailureStagesNothingNew() {
    gw.preflight = RestartNeeded(emptyList(), "a restart is pending")
    assertEquals(Outcome.RESTART_NEEDED, apply("h1").outcome)
    gw.unstageFailure = IOException("disk full")
    assertFailsWithIo { apply("h2") }
    assertEquals(hashes["h1"], applied.pending().single().second.parent.fileName.toString())
    assertEquals(1, gw.scriptCopies.size)
  }

  private fun assertFailsWithIo(block: () -> Unit) {
    kotlin.test.assertFailsWith<IOException> { block() }
  }

  /** Final review I4: an unsafe ~/.monet stops the job before the snapshot; nothing in the IDE or the stores changes. */
  @Test fun insecureWorkFolderBlocksBeforeTheSnapshot() {
    apply("h1")
    val swapsBefore = gw.swapCalls.toList()
    Files.setPosixFilePermissions(paths.work, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
    try {
      sourceDir.resolve("plugin.xml").writeText(HEALTH.text.replace("Health Panel", "Health Panel 2"))
      val r = runBlocking { pipeline.apply(id) }
      assertEquals(Outcome.BLOCKED, r.outcome, r.toString())
      assertContains(r.message, "~/.monet must be mode 700: run chmod 700 ~/.monet")
      assertContains(r.message, "nothing was changed")
      assertEquals(swapsBefore, gw.swapCalls)
      assertEquals(1, compiler.calls)
      assertEquals(hashes["h1"], records.get(id)!!.appliedHash)
      val staging = paths.applied.resolve(id.hash12).resolve("staging")
      assertTrue(!Files.isDirectory(staging) || Files.list(staging).use { it.count() } == 0L, "no snapshot was copied")
    }
    finally {
      Files.setPosixFilePermissions(paths.work, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
    }
  }

  /** Final review minor: an update-source failure after a confirmed load is logged; the job still ends LOADED. */
  @Test fun updateSourceFailureAfterLoadStillLoaded() {
    gw.assignUpdateSourceFailure = IllegalStateException("update sources broken")
    val r = apply()
    assertEquals(Outcome.LOADED, r.outcome, r.toString())
    assertEquals(hashes["h1"], applied.currentHash(id))
  }

  /** Final review minor: a customization with only resources (no Kotlin source) is not sent to the compiler. */
  @Test fun resourcesOnlyCustomizationSkipsTheCompiler() {
    sourceDir.resolve("plugin.xml").writeText(NOTIFICATION_GROUP_ONLY.text)
    sourceDir.resolve("resources").createDirectories().resolve("note.txt").writeText("hello")
    compiler.next = Failed(listOf(CompileError("", 0, 0, "error: no source files")))
    val r = runBlocking { pipeline.apply(id) }
    assertEquals(Outcome.LOADED, r.outcome, r.toString())
    assertEquals(0, compiler.calls)
  }

  /** The pipeline reads the load errors through the settling read, never the plain one (final review I2). */
  @Test fun loadErrorsAreReadSettled() {
    apply()
    assertTrue("settledErrorsOf:${id.pluginId}" in gw.calls)
  }

  private companion object {
    val NOTIFICATION_GROUP_ONLY = Xml(
      """
      <idea-plugin>
        <name>Notes</name>
        <extensions defaultExtensionNs="com.intellij">
          <notificationGroup id="monet.test.notes" displayType="BALLOON"/>
        </extensions>
      </idea-plugin>
      """.trimIndent(),
    )
    val HEALTH = Xml(
      """
      <idea-plugin>
        <name>Health Panel</name>
        <extensions defaultExtensionNs="com.intellij">
          <toolWindow id="Health" factoryClass="health.Factory" anchor="right"/>
        </extensions>
      </idea-plugin>
      """.trimIndent(),
    )
    val USES_X = Xml(
      """
      <idea-plugin>
        <name>Health Panel</name>
        <extensions defaultExtensionNs="com.intellij">
          <x implementation="health.X"/>
        </extensions>
      </idea-plugin>
      """.trimIndent(),
    )
    val TOOL_WINDOW_AND_LISTENER = Xml(
      """
      <idea-plugin>
        <name>Health Panel</name>
        <extensions defaultExtensionNs="com.intellij">
          <toolWindow id="Health" factoryClass="health.Factory" anchor="right"/>
        </extensions>
        <applicationListeners>
          <listener class="health.Listener" topic="com.intellij.ide.AppLifecycleListener"/>
        </applicationListeners>
      </idea-plugin>
      """.trimIndent(),
    )
  }
}
