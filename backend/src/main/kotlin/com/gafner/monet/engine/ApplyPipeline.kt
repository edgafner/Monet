package com.gafner.monet.engine

import com.gafner.monet.compiler.CompileError
import com.gafner.monet.compiler.CompileRequest
import com.gafner.monet.compiler.CompileResult
import com.gafner.monet.compiler.Compiler
import com.gafner.monet.descriptor.DescriptorContext
import com.gafner.monet.descriptor.DescriptorResult
import com.gafner.monet.descriptor.DescriptorRules
import com.gafner.monet.descriptor.ExtensionUse
import com.gafner.monet.gateway.AttributedError
import com.gafner.monet.gateway.InstallResult
import com.gafner.monet.gateway.PlatformGateway
import com.gafner.monet.gateway.Preflight
import com.gafner.monet.gateway.UninstallResult
import com.gafner.monet.snapshot.Snapshot
import com.gafner.monet.snapshot.SnapshotCopier
import com.gafner.monet.snapshot.SnapshotResult
import com.gafner.monet.snapshot.TreeHash
import com.gafner.monet.store.AppliedStore
import com.gafner.monet.store.ContributionState
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.CustomizationRecord
import com.gafner.monet.store.IdeStateFile
import com.gafner.monet.store.InsecureFolderException
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.RecordStore
import com.intellij.execution.ExecutionException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant
import java.util.zip.ZipFile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val LOG = logger<ApplyPipeline>()

/**
 * The apply pipeline (spec 6.3 steps 1 to 9): snapshot, validate, compile, package, pre-flight, quiet wait, take the old version
 * out, install the new one, verify, roll back on failure, report.
 *
 * Runs only inside the single engine queue ([EngineQueue]): two jobs of the same customization never overlap, so
 * [AppliedStore.prune] (called at the end of every job here) never runs concurrently with an [AppliedStore.commit] of the same id.
 * The objects are cheap; the engine may build one per job.
 *
 * Time limits: the calls before the quiet check that wait for the IDE (the pre-flight, closing its own windows, the quiet check
 * itself) are bounded by [quietWait]; a timeout there is [Outcome.BLOCKED], "the IDE is busy", with the IDE's state re-read rather
 * than assumed. After the quiet check nothing is bounded: hiding its tool windows, the uninstall and the installs run to the end
 * (their platform work is not cancellable), and an exit in the middle is recovered at the next start through the in-flight mark
 * (spec 6.3 crash table).
 *
 * Only the exception types it handles are caught; [CancellationException] and [ProcessCanceledException] are always rethrown,
 * and an [Error] is never caught. Anything else that escapes becomes the queue's [Outcome.INTERNAL_ERROR].
 *
 * @param scope where the "was the old version freed" check runs, 20 s after a swap; the queue does not wait for it
 * @param quietWait how long the IDE may take to become quiet (spec: 10 s), and the bound of each pre-uninstall IDE call
 * @param beforeCommit awaited after a build is compiled and packed, before it is stored or swapped: a gate for Task 23's tests
 *   (`CustomizationEngine.holdSwapsForTests`), a no-op otherwise
 */
class ApplyPipeline(
  private val gw: PlatformGateway,
  private val compiler: Compiler,
  private val packager: PluginPackager,
  private val copier: SnapshotCopier,
  private val records: RecordStore,
  private val applied: AppliedStore,
  private val ui: UiQuiescer,
  private val paths: MonetPaths,
  private val ideState: IdeStateFile,
  private val scope: CoroutineScope,
  private val quietWait: Duration = 10.seconds,
  private val beforeCommit: suspend () -> Unit = {},
) {
  /** What the swap needs to know of the build it puts in. */
  private class Plan(
    val name: String,
    val version: Int,
    val contributions: List<Contribution>,
    val toolWindowIds: List<String>,
    val extensionNames: List<String>,
  )

  private sealed interface Compiled {
    class Classes(val dir: Path) : Compiled
    class Stop(val report: Report) : Compiled
  }

  private sealed interface Load {
    class Answered(val result: InstallResult) : Load
    class Threw(val message: String) : Load
  }

  /** What the IDE has of a plugin id at one moment, to tell whether a timed-out call changed anything. */
  private data class Observed(val loadedVersion: String?, val jarInstalled: Boolean)

  /** Applies the source folder of [id] (spec 6.3 steps 1 to 9). */
  suspend fun apply(id: CustomizationId): Report {
    insecureFolders(id)?.let { return it }
    val source = paths.sourceDirOf(id)
      ?: return Report(Outcome.NOT_FOUND, id.value, "not found: there is no folder ${paths.customizations.resolve(id.value)}")
    // Step 1: from here on everything works on the copy.
    val snapshot = when (val s = copier.copy(source, applied.newStagingDir(id), id)) {
      is SnapshotResult.Ok -> s.snapshot
      is SnapshotResult.Refused -> return finish(id, invalid(id, listOf(refusedSnapshot(s))))
    }
    return finish(id, buildAndSwap(id, snapshot, compileRoot = snapshot.dir))
  }

  /**
   * Rebuilds the stored snapshot [hash] of [id] against this IDE and swaps it in (spec 6.6). Never reads the source folder. The
   * sources are compiled where they are stored; a fresh copy of them is what gets committed (a failed commit deletes the
   * snapshot it was given, so it is never handed the stored one).
   */
  suspend fun rebuild(id: CustomizationId, hash: String): Report {
    insecureFolders(id)?.let { return it }
    val stored = applied.snapshotDir(id, hash)
      ?: return Report(Outcome.NOT_FOUND, id.value, "not found: the applied snapshot $hash is missing; needs Apply")
    val copy = when (val s = copier.copy(stored, applied.newStagingDir(id), id)) {
      is SnapshotResult.Ok -> s.snapshot
      is SnapshotResult.Refused -> return finish(id, invalid(id, listOf(refusedSnapshot(s))))
    }
    if (copy.hash != hash) {
      return finish(id, invalid(id, listOf("refused: the applied snapshot $hash no longer matches its hash (${copy.hash}); needs Apply")))
    }
    return finish(id, buildAndSwap(id, copy, compileRoot = stored, rebuilding = true))
  }

  /**
   * Spec 6.3 steps 3 to 9 for [jar], a build already in the applied store (its folder name is its tree hash): no snapshot, no
   * compile. The descriptor in the jar is checked against this IDE again. A confirmed load makes it current.
   */
  suspend fun installApplied(id: CustomizationId, jar: Path = applied.currentJar(id)!!): Report {
    insecureFolders(id)?.let { return it }
    val hash = requireNotNull(jar.parent?.fileName?.toString()) { "not a jar of the applied store: $jar" }
    val raw = readJarDescriptor(jar)
      ?: return finish(id, invalid(id, listOf("refused: the applied build $hash has no readable plugin descriptor; needs Apply")))
    val ok = when (val d = DescriptorRules.apply(raw, context(id, version = 0))) {
      is DescriptorResult.Invalid -> return finish(id, invalid(id, d.problems))
      is DescriptorResult.Ok -> d
    }
    checkInThisIde(id, ok)?.let { return finish(id, it) }
    gw.reasonCannotLoad(jar)?.let { return finish(id, invalid(id, listOf(cannotLoadLive(it)), ok.name)) }
    val version = gw.readDescriptor(jar)?.version?.toIntOrNull() ?: records.get(id)?.version ?: 0
    return finish(id, swap(id, jar, hash, plan(ok, version)))
  }

  /**
   * Makes [jar] (a build of the applied store) current and writes the record of [id] from it, as a successful swap does, without
   * touching the IDE: for a build the IDE already runs (spec 6.3 crash table, row 3: it loaded the copied jar at startup), or a
   * record that lags behind `current` (the record store is saved lazily, the applied store's marks are forced to disk). `wanted`
   * is [wanted]; `lastSeenInstalled` is true, as the swap that made it current wrote it (the startup check compares it with the
   * IDE afterwards, to tell an uninstall on the Plugins page); the branch is the one the jar was built for. When the jar's
   * descriptor no longer passes this IDE's rules, the name and contributions are kept from the record. Returns the record
   * written, or null, changing nothing, when the jar has no readable descriptor.
   */
  fun recordBuild(id: CustomizationId, jar: Path, wanted: Boolean): CustomizationRecord? {
    val hash = requireNotNull(jar.parent?.fileName?.toString()) { "not a jar of the applied store: $jar" }
    val raw = readJarDescriptor(jar) ?: return null
    val existing = records.get(id) ?: CustomizationRecord(id = id.value)
    val ok = DescriptorRules.apply(raw, context(id, version = 0)) as? DescriptorResult.Ok
    applied.setCurrent(id, hash)
    val record = existing.copy(
      name = ok?.name ?: DescriptorRules.nameOf(raw)?.removePrefix(NAME_PREFIX) ?: existing.name,
      wanted = wanted,
      appliedHash = hash,
      builtForBranch = branchOf(raw) ?: gw.ideBranch(),
      lastSeenInstalled = true,
      version = gw.readDescriptor(jar)?.version?.toIntOrNull() ?: existing.version,
      contributions = ok?.let { d -> contributions(d).map { ContributionState(it.kind, it.name, it.runsOnItsOwn) } } ?: existing.contributions,
    )
    records.put(record)
    writeOnIds()
    return record
  }

  /**
   * The folders every job writes to (the work folder, its `state/` and the applied store), checked before the job touches
   * anything: a folder found unsafe only after the swap (when the state file is written) would leave the IDE changed and the
   * record half written. Null when they are fine; otherwise a [Outcome.BLOCKED] report that says which folder and the `chmod`
   * that fixes it, and nothing was changed. Missing folders are created (0700), as every write does.
   */
  fun insecureFolders(id: CustomizationId): Report? =
    try {
      paths.ensureSecureDir(paths.work)
      paths.ensureSecureDir(paths.state)
      paths.ensureSecureDir(paths.applied)
      null
    }
    catch (e: InsecureFolderException) {
      LOG.warn("refusing to run a job of $id: ${e.message}")
      Report(Outcome.BLOCKED, id.value, "blocked: ${paths.adviceFor(e)}; nothing was changed", records.get(id)?.name)
    }

  /** The IDE branch [jar] (a build of the applied store) was built for: its descriptor's `since-build`; null when unreadable. */
  fun builtForBranch(jar: Path): String? = readJarDescriptor(jar)?.let(::branchOf)

  /** The tree hash of the source folder of [id] as it is now, or null when there is none (or it cannot be read). */
  fun currentSourceHash(id: CustomizationId): String? {
    val dir = paths.sourceDirOf(id) ?: return null
    return try {
      TreeHash.of(dir)
    }
    catch (e: IOException) {
      LOG.info("cannot hash ${dir}", e)
      null
    }
  }

  // ---- steps 2 and the start of 3: validate, compile, package ----

  /** [rebuilding]: [snapshot] is a stored build compiled again for this IDE ([rebuild]), not a new apply. */
  private suspend fun buildAndSwap(id: CustomizationId, snapshot: Snapshot, compileRoot: Path, rebuilding: Boolean = false): Report {
    val raw = try {
      Files.readString(snapshot.dir.resolve(PLUGIN_XML))
    }
    catch (_: NoSuchFileException) {
      return invalid(id, listOf("refused: the customization has no $PLUGIN_XML"))
    }
    catch (e: IOException) {
      return invalid(id, listOf("refused: $PLUGIN_XML cannot be read: ${e.message}"))
    }
    // The counter goes up on each apply; the record that gets written later carries the same number (nextVersion writes none).
    val version = records.nextVersion(id)
    // Only a new Apply checks icons: a stored build rebuilt for this IDE keeps loading when one of its icons is gone.
    val ok = when (val d = DescriptorRules.apply(raw, context(id, version, snapshot.takeUnless { rebuilding }))) {
      is DescriptorResult.Invalid -> return invalid(id, d.problems)
      is DescriptorResult.Ok -> d
    }
    checkInThisIde(id, ok)?.let { return it }
    val classpath = gw.compileClasspath(ok.declaredPlugins, ok.declaredModules)
    // The list also holds ids the descriptor did not declare (transitive modules, our own ids), so never "your declared X".
    if (classpath.unresolved.isNotEmpty()) return invalid(id, classpath.unresolved.map { "not available in this IDE: $it" }, ok.name)

    val work = paths.ensureSecureDir(applied.newStagingDir(id))
    val request = CompileRequest(
      sources = compileRoot.resolve("src"),
      classpath = classpath.jars,
      out = work.resolve("classes"),
      compose = ok.declaredModules.contains(COMPOSE_MODULE),
    )
    // A customization of resources only (a theme, a notification group, a bundle) has nothing to compile; the compiler would
    // stop at "no source files".
    val classes = if (!hasKotlinSources(request.sources)) {
      paths.ensureSecureDir(request.out)
    }
    else {
      when (val c = compile(id, request, compileRoot, ok.name)) {
        is Compiled.Classes -> c.dir
        is Compiled.Stop -> return c.report
      }
    }
    val packed = withContext(Dispatchers.IO) { packager.pack(id, ok, classes, snapshot, work.resolve("jar")) }
    val packedJar = when (packed) {
      is PackResult.Mismatch -> return invalid(id, listOf(packed.reason), ok.name)
      is PackResult.Ok -> packed.jar
    }
    gw.reasonCannotLoad(packedJar)?.let { return invalid(id, listOf(cannotLoadLive(it)), ok.name) }
    // A test gate (the engine's holdSwapsForTests, tier b only): the build is compiled and packed, nothing is stored or swapped.
    beforeCommit()
    // Stored before anything in the IDE changes: the in-flight and pending marks name a stored build, never a scratch file.
    val jar = applied.commit(snapshot, packedJar)
    return swap(id, jar, snapshot.hash, plan(ok, version), rebuilding)
  }

  /** Every extension point exists here and loads live, and no action or tool window id is already the IDE's (or another plugin's). */
  private fun checkInThisIde(id: CustomizationId, ok: DescriptorResult.Ok): Report? {
    val problems = ArrayList<String>()
    for (name in ok.extensions.map { it.qualifiedName }.distinct()) {
      val ep = gw.extensionPoint(name)
      when {
        ep == null -> problems += "refused: extension point $name does not exist in this IDE"
        !ep.dynamic -> problems += "refused: extension point $name cannot be loaded without a restart (the IDE does not allow live loading for it)"
      }
    }
    // The IDE unregisters actions by id on unload with no owner check (Task 7): a shared id would take the IDE's own away.
    for (colliding in gw.collidingIds(ok.actionIds, ok.toolWindowIds, replacing = id.pluginId)) {
      problems += "refused: id $colliding is already registered in this IDE"
    }
    return if (problems.isEmpty()) null else invalid(id, problems, ok.name)
  }

  private suspend fun compile(id: CustomizationId, request: CompileRequest, compileRoot: Path, name: String): Compiled {
    val result = try {
      compiler.compile(request)
    }
    catch (e: ExecutionException) {
      return Compiled.Stop(compileFailed(id, listOf(CompileError("", 0, 0, "the compiler could not start: ${e.message}")), name))
    }
    catch (e: IOException) {
      return Compiled.Stop(compileFailed(id, listOf(CompileError("", 0, 0, "the compiler could not start: ${e.message}")), name))
    }
    return when (result) {
      is CompileResult.Ok -> Compiled.Classes(result.classesDir)
      is CompileResult.Failed -> Compiled.Stop(compileFailed(id, result.errors.map { sourcePathOf(id, it, compileRoot) }, name))
      is CompileResult.TimedOut ->
        Compiled.Stop(compileFailed(id, listOf(CompileError("", 0, 0, "the compile took longer than ${result.after} and was stopped")), name))
    }
  }

  /**
   * [error] with its file, when it is under [compileRoot], moved to the same place under the source folder Claude edited. The
   * root is compared both as given and as its real path (on macOS `/var` is a link to `/private/var`), so no absolute snapshot
   * path reaches the report.
   */
  private fun sourcePathOf(id: CustomizationId, error: CompileError, compileRoot: Path): CompileError {
    if (error.file.isEmpty()) return error
    val file = try {
      Path.of(error.file).toAbsolutePath().normalize()
    }
    catch (_: InvalidPathException) {
      return error
    }
    val files = listOfNotNull(file, realPathOrNull(file))
    val roots = listOfNotNull(compileRoot.toAbsolutePath().normalize(), realPathOrNull(compileRoot))
    for (root in roots) {
      val match = files.firstOrNull { it.startsWith(root) } ?: continue
      return error.copy(file = paths.customizations.resolve(id.value).resolve(root.relativize(match).toString()).toString())
    }
    return error
  }

  // ---- steps 3 to 9: the swap ----

  private suspend fun swap(id: CustomizationId, jar: Path, hash: String, plan: Plan, rebuilding: Boolean = false): Report {
    val pluginId = id.pluginId
    if (gw.inPluginSetNotLoaded(pluginId)) {
      // The IDE found it disabled at startup and keeps that descriptor for the session (findings §18.20): installing or
      // uninstalling it live would collide with it. Still disabled: the IDE's state wins (spec 6.4). Switched on since: only a
      // restart can load it.
      if (gw.isDisabled(pluginId)) {
        return Report(Outcome.LOAD_FAILED, id.value, "load failed: it is $SWITCHED_OFF; switch it on there first", plan.name, oldVersionBack = false)
      }
      return stageForRestart(id, jar, hash, plan, "restart needed: a restart finishes switching it on", emptyList())
    }

    // Step 3. The customization's own id is always passed as `replacing` (Task 9 contract), also on a first apply.
    val before = observe(pluginId)
    val preflight = bounded { gw.preflight(jar, pluginId) } ?: return busy(id, plan, before, "the pre-flight check")
    if (preflight is Preflight.RestartNeeded) return stageForRestart(id, jar, hash, plan, "restart needed: ${preflight.reason}", preflight.otherPlugins)

    // Step 4.
    bounded { ui.closeOwnedWindows(pluginId) } ?: return busy(id, plan, before, "closing its windows")
    val quiet = withTimeoutOrNull(quietWait + QUIET_GRACE) { ui.waitForQuiet(quietWait) } ?: return busy(id, plan, before, "the quiet-IDE check")
    if (quiet is QuietResult.Blocked) {
      return Report(Outcome.BLOCKED, id.value, "blocked: a dialog is open in the IDE (${quiet.title})", plan.name)
    }

    // Step 5. From here on nothing is time-bounded: the quiet check has just passed, and the platform work is not cancellable.
    val old = gw.loaded(pluginId)
    val oldJarInstalled = gw.installedJar(pluginId) != null
    var token: RestoreToken? = null
    var oldLoader: WeakReference<ClassLoader>? = null
    try {
      if (old != null) {
        oldLoader = gw.classLoaderOf(pluginId)?.let { WeakReference(it) }
        token = ui.hideAndClose(pluginId, (plan.toolWindowIds + recordedToolWindows(id)).distinct())
      }
      // Step 6's mark, written before the uninstall: an exit from here on leaves the NEW build for startup to install.
      applied.markInFlight(id, jar)
      if (old != null || oldJarInstalled) {
        val result = gw.uninstall(pluginId)
        ui.afterUninstall(pluginId)
        if (result == UninstallResult.NEEDS_RESTART) {
          // The old version is still there. The pending mark is written first, so there is never a moment with neither mark.
          val report = stageForRestart(id, jar, hash, plan, "restart needed: the IDE cannot unload the running version", emptyList())
          applied.clearInFlight(id)
          token?.let { ui.restore(it) }
          return report
        }
      }

      // Step 6: install and load. Step 7: verify. The load errors are read right after the load, from the engine's log tap (spec
      // item 9), which attributes each error to the plugin id at the moment it is logged. They reach the tap asynchronously (the
      // platform's log thread), so the read waits for that path first. Listeners on the extension points the build declares
      // span the load (spec item 12): verify needs each of them changed.
      val loadStart = Instant.now()
      val load: Load
      val loadErrors: List<AttributedError>
      val unchanged: List<String>
      val watch = gw.watchExtensionPoints(plan.extensionNames)
      try {
        load = install(jar)
        loadErrors = gw.settledErrorsOf(pluginId, loadStart)
        unchanged = watch.unchanged()
      }
      finally {
        watch.close()
      }
      val failure = when (load) {
        is Load.Threw -> "the install failed: ${load.message}"
        is Load.Answered -> when (val r = load.result) {
          // 263 catches and logs what a plugin throws while it loads (its listeners, its extensions' instances) and still loads
          // it: an error attributed to it during the load is a failed load too (spec 6.7), and the last good build goes back.
          InstallResult.Loaded -> verify(pluginId, unchanged) ?: loadErrors.firstOrNull()?.let { "it threw while loading: ${it.message}" }
          InstallResult.Disabled -> return switchedOffAfterInstall(id, hash, plan, token, oldLoader, loadErrors)
          // The pre-flight said Clear and any old jar is already gone: this is a load failure, not "restart needed".
          is InstallResult.NeedsRestart -> "the IDE did not load it (${r.reason})"
        }
      }
      if (failure == null) {
        // current, then the record, then the in-flight mark: an exit in between leaves an in-flight mark for the current build,
        // which startup clears, and never a record that lags behind what is installed.
        applied.setCurrent(id, hash)
        val record = CustomizationRecord(
          id = id.value,
          name = plan.name,
          wanted = true,
          appliedHash = hash,
          builtForBranch = gw.ideBranch(),
          lastSeenInstalled = true,
          version = plan.version,
          contributions = plan.contributions.map { ContributionState(it.kind, it.name, it.runsOnItsOwn) },
          note = null,
          lastLoadedAt = loadStart.toEpochMilli(),
        )
        records.put(record)
        writeOnIds()
        applied.clearInFlight(id)
        oldLoader?.let { watchFreed(id, it, record) }
        assignUpdateSource(pluginId)
        token?.let { ui.restore(it) }
        return Report(Outcome.LOADED, id.value, loadedMessage(plan), plan.name, plan.contributions, loadErrors = loadErrors)
      }

      // Step 8: take the new build out and put the last good one (the build that was current before this apply) back. The
      // in-flight mark moves to the last good build first (or goes, when there is none): an exit during the rollback must not
      // leave the failed build for startup to install. When the build that failed IS current (a rebuild of it, or an apply of
      // the same tree hash), its jar was replaced in place by the one that just failed: there is nothing earlier to put back.
      val lastGood = applied.currentJar(id)?.takeIf { applied.currentHash(id) != hash }
      if (lastGood != null) applied.markInFlight(id, lastGood) else applied.clearInFlight(id)
      var removed = true
      if (gw.loaded(pluginId) != null || gw.installedJar(pluginId) != null) {
        removed = gw.uninstall(pluginId) != UninstallResult.NEEDS_RESTART
        ui.afterUninstall(pluginId)
      }
      var back = false
      if (lastGood != null && removed) {
        val again = install(lastGood)
        back = again is Load.Answered && again.result == InstallResult.Loaded && gw.loaded(pluginId) != null
      }
      // A refused uninstall deletes the failed build at the next start: it is not "seen installed" then, so the startup check
      // puts `current` back instead of taking the missing jar for an uninstall on the Plugins page.
      val installedNow = gw.installedJar(pluginId) != null && removed
      records.updateIf(id.value, { true }) { it.copy(lastSeenInstalled = installedNow) }
      // A rebuild for this IDE that does not load, with nothing to go back to, stays off with that note, so the next start does
      // not try it again. The applied build and its snapshot are kept (Enable tries it again, Apply builds the source).
      val offAfterRebuild = rebuilding && !back && lastGood == null
      if (offAfterRebuild) {
        records.updateIf(id.value, { true }) { it.copy(wanted = false, note = "load failed after rebuilding it for this IDE: $failure; Apply after a fix") }
        writeOnIds()
      }
      applied.clearInFlight(id)
      records.get(id)?.let { r -> oldLoader?.let { watchFreed(id, it, r) } }
      if (back) assignUpdateSource(pluginId)
      token?.let { ui.restore(it) }
      val after = when {
        back -> "the previous version is running again"
        offAfterRebuild -> "the rebuilt version was taken out and stays off; its applied snapshot is kept"
        lastGood == null -> "there was no earlier version to put back"
        else -> "the previous version could not be put back"
      }
      return Report(
        Outcome.LOAD_FAILED, id.value, "load failed: $failure; $after", plan.name,
        stack = loadErrors.firstOrNull()?.stack, oldVersionBack = back, loadErrors = loadErrors,
      )
    }
    catch (e: Exception) {
      if (e is ProcessCanceledException || e is CancellationException) throw e
      // An unexpected failure mid-swap: show the windows again, then let the queue report it.
      token?.let { t ->
        try {
          ui.restore(t)
        }
        catch (s: Exception) {
          if (s is ProcessCanceledException || s is CancellationException) throw s
          e.addSuppressed(s)
        }
      }
      throw e
    }
  }

  /**
   * The IDE copied the new build in, but the id is switched off in Plugins settings (the old version, if any, is already gone).
   * The IDE's state wins (spec 6.4): `wanted = false`, `lastSeenInstalled = true`. `current` moves to this build, because it is
   * the jar that is installed now: startup then finds installed == current and does not "repair" it back to an older build, and a
   * later Enable installs what was applied last. No rollback: any build of this id would be off as well.
   */
  private suspend fun switchedOffAfterInstall(
    id: CustomizationId,
    hash: String,
    plan: Plan,
    token: RestoreToken?,
    oldLoader: WeakReference<ClassLoader>?,
    loadErrors: List<AttributedError>,
  ): Report {
    applied.setCurrent(id, hash)
    val existing = records.get(id) ?: CustomizationRecord(id = id.value)
    val record = existing.copy(
      name = plan.name,
      wanted = false,
      appliedHash = hash,
      builtForBranch = gw.ideBranch(),
      lastSeenInstalled = true,
      version = plan.version,
      contributions = plan.contributions.map { ContributionState(it.kind, it.name, it.runsOnItsOwn) },
    )
    records.put(record)
    writeOnIds()
    applied.clearInFlight(id)
    oldLoader?.let { watchFreed(id, it, record) }
    token?.let { ui.restore(it) }
    return Report(
      Outcome.LOAD_FAILED, id.value, "load failed: the IDE installed it, but it is $SWITCHED_OFF", plan.name,
      oldVersionBack = false, loadErrors = loadErrors, stack = loadErrors.firstOrNull()?.stack,
    )
  }

  /**
   * Keeps [jar] for the next restart (spec 6.3 step 3): pending mark, the IDE's own staging, and the record says it is wanted.
   * An earlier staged install of the same id is taken back first: the IDE only appends to its startup script, so a second
   * "restart needed" apply would leave the first build's copy command behind, and once [AppliedStore.prune] deletes that build
   * the IDE's whole startup script fails at the next start ("Source file missing"), other plugins' installs with it.
   */
  private fun stageForRestart(id: CustomizationId, jar: Path, hash: String, plan: Plan, message: String, others: List<String>): Report {
    gw.unstage(id.pluginId)
    applied.markPending(id, jar)
    gw.stageForRestart(jar, replacing = id.pluginId)
    val existing = records.get(id) ?: CustomizationRecord(id = id.value)
    records.put(
      existing.copy(
        name = plan.name,
        wanted = true,
        appliedHash = hash,
        builtForBranch = gw.ideBranch(),
        lastSeenInstalled = gw.installedJar(id.pluginId) != null,
        version = plan.version,
        contributions = plan.contributions.map { ContributionState(it.kind, it.name, it.runsOnItsOwn) },
      ),
    )
    writeOnIds()
    return Report(Outcome.RESTART_NEEDED, id.value, message, plan.name, plan.contributions, waitingPlugins = others)
  }

  /**
   * Null when the plugin is really loaded and every extension point its descriptor declares changed during the load; otherwise
   * why not. [unchanged] are the declared points the load's [PlatformGateway.watchExtensionPoints] saw no change on.
   */
  private fun verify(pluginId: String, unchanged: List<String>): String? {
    if (gw.loaded(pluginId) == null) return "the IDE said it loaded it, but it is not loaded"
    return if (unchanged.isEmpty()) null else "its extensions are not registered: ${unchanged.joinToString()}"
  }

  /**
   * Spec 6.5's update source, after a load the IDE confirmed: a failure is only logged, because the build is loaded and
   * current, and the IDE's notice about a plugin without an update source is the worst that follows.
   */
  private fun assignUpdateSource(pluginId: String) {
    try {
      gw.assignUpdateSource(pluginId)
    }
    catch (e: Exception) {
      if (e is ProcessCanceledException || e is CancellationException) throw e
      LOG.warn("cannot give $pluginId its update source", e)
    }
  }

  private suspend fun install(jar: Path): Load =
    try {
      Load.Answered(gw.installAndLoad(jar))
    }
    catch (e: ProcessCanceledException) {
      throw e
    }
    catch (e: CancellationException) {
      throw e
    }
    catch (e: Exception) {
      LOG.warn("installing $jar failed", e)
      Load.Threw(e.message ?: e.javaClass.name)
    }

  /**
   * Looks again 20 s later whether the old version's class loader was freed (spec 6.3 step 7), in [scope]: the queue does not
   * wait. Still reachable: only the record's note is set, atomically, and only while the record is still the one written for
   * this swap ([written]: same applied hash and load time). Anything a later job wrote (a Disable's `wanted = false`) is kept.
   */
  private fun watchFreed(id: CustomizationId, loader: WeakReference<ClassLoader>, written: CustomizationRecord) {
    val hashThen = written.appliedHash
    val loadedAtThen = written.lastLoadedAt
    scope.launch(CoroutineName("monet-freed-check-$id")) {
      delay(FREED_CHECK)
      System.gc()
      if (loader.get() != null) {
        LOG.info("the replaced version of $id is still in memory")
        records.updateIf(id.value, { it.appliedHash == hashThen && it.lastLoadedAt == loadedAtThen }) { it.copy(note = NOT_FREED) }
      }
    }
  }

  // ---- helpers ----

  /** [block] bounded by [quietWait]; null when it did not finish in time. */
  private suspend fun <T : Any> bounded(block: suspend () -> T): T? = withTimeoutOrNull(quietWait) { block() }

  private fun observe(pluginId: String) = Observed(gw.loaded(pluginId)?.version, gw.installedJar(pluginId) != null)

  /**
   * A pre-uninstall call that did not answer in time. Its platform work may still have run (it is not cancellable), so the IDE's
   * state is read again instead of assuming nothing changed.
   */
  private fun busy(id: CustomizationId, plan: Plan, before: Observed, what: String): Report {
    val now = observe(id.pluginId)
    val state = if (now == before) {
      "nothing was changed"
    }
    else {
      "the IDE's state changed meanwhile: ${now.loadedVersion?.let { "version $it is loaded" } ?: "no version is loaded"}, " +
      "its jar is ${if (now.jarInstalled) "installed" else "not installed"}"
    }
    return Report(Outcome.BLOCKED, id.value, "blocked: the IDE is busy ($what did not answer within $quietWait); $state", plan.name)
  }

  /**
   * With [snapshot] (a new Apply), icons are checked: a reflective reference by the gateway, a path against the jar names of the
   * snapshot's `resources/` files, exactly as packed (case-sensitive; no `..` or `//` is resolved). Without it, every icon passes.
   */
  private fun context(id: CustomizationId, version: Int, snapshot: Snapshot? = null): DescriptorContext {
    val base = DescriptorContext(id, version, gw.ideBranch(), gw.availablePluginIds(), gw.availableModuleNames(), gw.composeEnabled())
    if (snapshot == null) return base
    val packed = snapshot.files.mapNotNull(::packedResourceName).toSet()
    // One lookup per set of declarations (one descriptor has one): the gateway finds the class loaders once for all its icons.
    // A plain map: DescriptorRules.apply asks its icons one after another on the Apply's own thread.
    val lookups = HashMap<Pair<List<String>, List<String>>, (String) -> Boolean>()
    return base.copy(iconExists = { ref, plugins, modules ->
      if (DescriptorRules.isReflectiveIcon(ref)) lookups.getOrPut(plugins to modules) { gw.iconLookup(plugins, modules) }(ref)
      else ref.removePrefix("/") in packed
    })
  }

  private fun plan(ok: DescriptorResult.Ok, version: Int) = Plan(
    name = ok.name,
    version = version,
    contributions = contributions(ok),
    toolWindowIds = ok.toolWindowIds,
    extensionNames = ok.extensions.map { it.qualifiedName }.distinct(),
  )

  private fun recordedToolWindows(id: CustomizationId): List<String> =
    records.get(id)?.contributions.orEmpty().filter { it.kind == TOOL_WINDOW }.map { it.name }

  private fun writeOnIds() {
    ideState.writeOnIds(records.all().filter { it.wanted }.mapTo(HashSet()) { it.id })
  }

  private fun invalid(id: CustomizationId, problems: List<String>, name: String? = null) =
    Report(Outcome.INVALID, id.value, "invalid: ${problems.size} problem(s); nothing in the IDE changed", name, problems = problems)

  private fun compileFailed(id: CustomizationId, errors: List<CompileError>, name: String) =
    Report(Outcome.COMPILE_FAILED, id.value, "compile failed: ${errors.size} error(s); the running version stays as it is", name, errors = errors)

  private fun finish(id: CustomizationId, report: Report): Report {
    // Inside the queue, after this job's commit and setCurrent: never concurrent with a commit of the same id.
    try {
      applied.prune(id)
    }
    catch (e: IOException) {
      LOG.warn("pruning the applied store of $id failed", e)
    }
    return report
  }

  /** Whether [dir] (a snapshot's `src/`) holds any `.kt` file; false when it is missing. */
  private fun hasKotlinSources(dir: Path): Boolean {
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false
    return Files.walk(dir).use { files -> files.anyMatch { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) && it.fileName.toString().endsWith(".kt") } }
  }

  /** The `META-INF/plugin.xml` of [jar] as text, or null when it has none or cannot be read. */
  private fun readJarDescriptor(jar: Path): String? =
    try {
      ZipFile(jar.toFile()).use { zip ->
        zip.getEntry("META-INF/plugin.xml")?.let { e -> zip.getInputStream(e).use { String(it.readBytes(), Charsets.UTF_8) } }
      }
    }
    catch (e: IOException) {
      LOG.info("cannot read the descriptor in $jar", e)
      null
    }

  private fun realPathOrNull(p: Path): Path? =
    try {
      p.toRealPath()
    }
    catch (_: IOException) {
      null
    }

  private companion object {
    const val PLUGIN_XML = "plugin.xml"
    const val COMPOSE_MODULE = "intellij.platform.compose"
    const val TOOL_WINDOW = "tool window"
    const val SWITCHED_OFF = "switched off in Plugins settings"
    const val NAME_PREFIX = "Customization: "
    const val NOT_FREED = "old version still in memory; a restart frees it"
    val FREED_CHECK = 20.seconds

    /** Beyond the quiescer's own bound, in case it does not keep it. */
    val QUIET_GRACE = 5.seconds

    val STARTUP = setOf("com.intellij.postStartupActivity", "com.intellij.backgroundPostStartupActivity")
    val SETTINGS = setOf("com.intellij.applicationConfigurable", "com.intellij.projectConfigurable")

    fun refusedSnapshot(r: SnapshotResult.Refused) = "refused: ${r.path}: ${r.reason.removePrefix("refused: ")}"

    fun cannotLoadLive(reason: String) = "refused: the IDE cannot load it without a restart: $reason"

    /** The `since-build` the engine wrote into a packed descriptor (DescriptorRules: the branch it was built for). */
    val SINCE_BUILD = Regex("""<idea-version\b[^>]*\bsince-build="([^"]+)"""")

    fun branchOf(packedXml: String): String? = SINCE_BUILD.find(packedXml)?.groupValues?.get(1)

    /** Everything the descriptor registers, by kind (spec 6.3 step 9); listeners and startup activities run on their own. */
    fun contributions(ok: DescriptorResult.Ok): List<Contribution> = buildList {
      for (e in ok.extensions) add(contributionOf(e))
      for (action in ok.actionIds) add(Contribution("action", action, false))
      for (listener in ok.listeners) add(Contribution("listener", listener, true))
    }

    fun contributionOf(e: ExtensionUse): Contribution {
      val a = e.attributes
      return when (e.qualifiedName) {
        "com.intellij.toolWindow" -> Contribution(TOOL_WINDOW, a["id"] ?: e.implementation ?: "", e.runsOnItsOwn)
        in SETTINGS -> Contribution("settings page", a["displayName"] ?: a["key"] ?: a["id"] ?: e.implementation ?: "", e.runsOnItsOwn)
        in STARTUP -> Contribution("startup activity", e.implementation ?: "", true)
        else -> Contribution(e.qualifiedName.substringAfterLast('.'), a["id"] ?: e.implementation ?: e.qualifiedName, e.runsOnItsOwn)
      }
    }

    fun loadedMessage(plan: Plan): String {
      val own = plan.contributions.filter { it.runsOnItsOwn }
      val kinds = plan.contributions.map { it.kind }.distinct()
      return buildString {
        append("loaded: ").append(plan.name)
        if (kinds.isNotEmpty()) append(" (").append(kinds.joinToString()).append(")")
        if (own.isNotEmpty()) append("; runs on its own: ").append(own.joinToString { "${it.kind} ${it.name}" })
      }
    }
  }
}
