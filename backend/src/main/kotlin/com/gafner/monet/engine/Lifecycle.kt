package com.gafner.monet.engine

import com.gafner.monet.gateway.PlatformGateway
import com.gafner.monet.gateway.UninstallResult
import com.gafner.monet.store.AppliedStore
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.IdeStateFile
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.RecordStore
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val LOG = logger<Lifecycle>()

/**
 * Disable, enable and remove (spec 6.4). Runs only inside the single engine queue ([EngineQueue]), like [ApplyPipeline]: no two
 * jobs of the same customization overlap.
 *
 * - **Disable** hides the customization's tool windows and uninstalls the built plugin; `wanted` goes off. The applied build and
 *   its snapshot stay in the applied store, so Enable can put it back.
 * - **Enable** installs the applied build again through [ApplyPipeline.installApplied] (the same pre-flight, quiet wait, hide,
 *   in-flight mark, swap, verify and rollback as an apply). It never compiles the source; when the source changed since the
 *   last apply, the report's note says so.
 * - **Remove** is Disable, then this IDE's record and applied store are dropped. The source folder moves to
 *   `~/.monet/trash/<id>-<time>/` only when no other IDE has the customization on, or when [remove]'s `everywhere` is set;
 *   otherwise the report names the IDEs that still use it. The source is never deleted.
 *
 * Taking a customization out mirrors the pipeline's steps 4 and 5: its windows are closed and the IDE must be quiet (both
 * bounded by [quietWait]; after a timeout the IDE's state is read again and reported), its tool windows are hidden, then it is
 * uninstalled. As in the pipeline, the hide and the uninstall are not time-bounded: the quiet check has just passed, and the
 * platform's uninstall is not cancellable, so a timeout would only leave a state nobody knows. After a cancellation the IDE's
 * state is read again ([PlatformGateway.loaded], [PlatformGateway.installedJar]) and the record follows what is found.
 * A customization the IDE found disabled at startup ([PlatformGateway.inPluginSetNotLoaded]) is never uninstalled live.
 *
 * Crash marks: before the uninstall, the pending and in-flight marks of the id are cleared and the IDE's own staged install of
 * it is taken back ([PlatformGateway.unstage]), so an exit at any point after it never leaves a build for the next start to
 * install. `wanted` is written off only after the uninstall: an exit in between leaves a record that is wanted, was installed and
 * is now missing, which the startup check turns off (spec 6.6), the same end state.
 *
 * Remove also deletes a jar of the id that is installed but not loaded ([PlatformGateway.deleteUnloadedJar]): one the IDE found
 * disabled at startup, or one left when the uninstall found nothing to unload.
 *
 * @param clock the time in the trash folder's name (UTC, `yyyyMMdd'T'HHmmss`)
 * @param quietWait the bound of each IDE call before the hide and the uninstall (spec: the quiet-IDE wait, 10 s)
 */
class Lifecycle(
  private val gw: PlatformGateway,
  private val records: RecordStore,
  private val applied: AppliedStore,
  private val ui: UiQuiescer,
  private val paths: MonetPaths,
  private val ideState: IdeStateFile,
  private val pipeline: ApplyPipeline,
  private val clock: () -> Instant,
  private val quietWait: Duration = 10.seconds,
) {
  /** How taking the customization out of this IDE ended. */
  private sealed interface TakeOut {
    /** Why the IDE's staged install of it could not be taken back ([clearMarks]), or null when it was (or there was none). */
    val unstageFailure: String? get() = null

    /** Not in the IDE any more (or never was): [result] is the gateway's answer, null when nothing was there to uninstall. */
    class Gone(val result: UninstallResult?, override val unstageFailure: String? = null) : TakeOut

    /** The IDE found it disabled at startup and keeps its descriptor for the session: nothing is loaded, its jar stays. */
    class SwitchedOffAtStartup(override val unstageFailure: String? = null) : TakeOut

    /** The IDE cannot unload the running version; it deletes it at the next start. */
    class NeedsRestart(override val unstageFailure: String? = null) : TakeOut

    /** Nothing was taken out: [report] says why (a dialog, or the IDE did not answer). */
    class Stopped(val report: Report) : TakeOut
  }

  suspend fun disable(id: CustomizationId): Report {
    pipeline.insecureFolders(id)?.let { return it }
    val record = records.get(id)
    if (record == null && !isInIde(id)) return notFound(id)
    val name = record?.name
    return when (val t = takeOut(id, name)) {
      is TakeOut.Stopped -> t.report
      is TakeOut.SwitchedOffAtStartup -> {
        markOff(id)
        Report(Outcome.DISABLED, id.value, "disabled: it was already $SWITCHED_OFF; nothing of it is loaded", name)
      }
      is TakeOut.NeedsRestart -> {
        markOff(id)
        Report(Outcome.RESTART_NEEDED, id.value, "restart needed: the IDE cannot unload the running version; it is gone after the next start", name)
      }
      is TakeOut.Gone -> {
        markOff(id)
        val what = if (t.result == UninstallResult.UNINSTALLED) "uninstalled" else "it was not installed"
        Report(Outcome.DISABLED, id.value, "disabled: $what; the applied build is kept for Enable", name)
      }
    }
  }

  suspend fun enable(id: CustomizationId): Report {
    pipeline.insecureFolders(id)?.let { return it }
    val jar = applied.currentJar(id)
      ?: return Report(Outcome.NOT_FOUND, id.value, "not found: there is no applied build of it in this IDE; needs Apply", records.get(id)?.name)
    val hash = requireNotNull(jar.parent?.fileName?.toString())
    val note = changedNote(id, hash)
    val record = records.get(id)
    // Already on and running this very build: nothing to swap.
    if (record != null && record.wanted && gw.loaded(id.pluginId) != null && sameBytes(gw.installedJar(id.pluginId), jar)) {
      return Report(Outcome.ENABLED, id.value, "enabled: it is already on", record.name, note = note)
    }
    val report = pipeline.installApplied(id, jar)
    val mapped = if (report.outcome == Outcome.LOADED) {
      report.copy(outcome = Outcome.ENABLED, message = "enabled: " + report.message.removePrefix("loaded: "))
    }
    else {
      report
    }
    return if (note != null && mapped.note == null) mapped.copy(note = note) else mapped
  }

  suspend fun remove(id: CustomizationId, everywhere: Boolean): Report {
    pipeline.insecureFolders(id)?.let { return it }
    val record = records.get(id)
    val source = paths.sourceDirOf(id)
    if (record == null && source == null && applied.currentJar(id) == null && !isInIde(id)) return notFound(id)
    val name = record?.name
    val taken = takeOut(id, name)
    if (taken is TakeOut.Stopped) return taken.report
    // Nothing of it is loaded, but a jar may be there: one the IDE found disabled at startup, or one the uninstall did not know.
    val jarDeleted = (taken is TakeOut.SwitchedOffAtStartup || (taken is TakeOut.Gone && taken.result != UninstallResult.UNINSTALLED)) &&
                     gw.deleteUnloadedJar(id.pluginId)

    // The IDE's staged install of it could not be taken back: its copy command still names a build of the applied store, so
    // that build must stay (a copy whose source is missing makes the IDE drop its whole startup script, other plugins' installs
    // with it). It stays off, with its record and source; Remove again after a restart.
    taken.unstageFailure?.let { failure ->
      markOff(id)
      val note = "not removed: the IDE's staged install of it could not be taken back ($failure); it is off, and its applied build is " +
                 "kept for that install; remove it again after a restart"
      records.updateIf(id.value, { true }) { it.copy(note = note) }
      return Report(Outcome.DISABLED, id.value, "disabled, $note", name)
    }

    // Off first, then the store, then the record: an exit in between leaves a record that is off (shown as "needs Apply" once
    // its build is gone), never a build without a record that a later check could take for something to install.
    markOff(id)
    applied.drop(id)
    records.remove(id)
    writeOnIds()

    val ide = when (taken) {
      is TakeOut.NeedsRestart -> "the IDE removes the running version at the next start"
      is TakeOut.SwitchedOffAtStartup ->
        if (jarDeleted) "it was $SWITCHED_OFF; its jar is deleted" else "it was $SWITCHED_OFF; its jar stays until you uninstall it on the Plugins page"
      else -> "removed from this IDE"
    }
    val others = ideState.othersHaving(id.value)
    val sourcePart = when {
      source == null -> "there was no source folder"
      others.isNotEmpty() && !everywhere ->
        "the source stays in $source because ${others.joinToString()} still ${if (others.size == 1) "has" else "have"} it on; " +
        "remove it everywhere to move the source to the trash"
      else -> {
        val moved = toTrash(id, source)
        when {
          moved == null -> "the source could not be moved to the trash and stays in $source"
          others.isNotEmpty() -> "the source moved to $moved; ${others.joinToString()} still ${if (others.size == 1) "has" else "have"} it installed"
          else -> "the source moved to $moved"
        }
      }
    }
    val outcome = if (taken is TakeOut.NeedsRestart) Outcome.RESTART_NEEDED else Outcome.REMOVED
    val prefix = if (outcome == Outcome.RESTART_NEEDED) "restart needed" else "removed"
    return Report(outcome, id.value, "$prefix: $ide; $sourcePart", name)
  }

  // ---- taking it out of the IDE ----

  private suspend fun takeOut(id: CustomizationId, name: String?): TakeOut {
    val pluginId = id.pluginId
    if (gw.inPluginSetNotLoaded(pluginId)) {
      // Never uninstalled live (findings §18.20): the IDE's descriptor for it would collide. Nothing of it is loaded.
      return TakeOut.SwitchedOffAtStartup(clearMarks(id))
    }
    val before = observe(pluginId)
    if (before.loadedVersion == null && !before.jarInstalled) {
      return TakeOut.Gone(null, clearMarks(id))
    }

    bounded { ui.closeOwnedWindows(pluginId) } ?: return TakeOut.Stopped(busy(id, name, before, "closing its windows"))
    val quiet = withTimeoutOrNull(quietWait + QUIET_GRACE) { ui.waitForQuiet(quietWait) }
      ?: return TakeOut.Stopped(busy(id, name, before, "the quiet-IDE check"))
    if (quiet is QuietResult.Blocked) {
      return TakeOut.Stopped(Report(Outcome.BLOCKED, id.value, "blocked: a dialog is open in the IDE (${quiet.title})", name))
    }

    // Not bounded (the quiet check has just passed): losing the token would leave its windows hidden for good.
    val token = if (gw.loaded(pluginId) != null) ui.hideAndClose(pluginId, recordedToolWindows(id)) else null
    // Before the uninstall: an exit from here on must not leave a build for the next start to install.
    val unstageFailure = clearMarks(id)
    // Not bounded either: the platform's uninstall runs to the end once it started, so a timeout would only hide what it did.
    val result = try {
      gw.uninstall(pluginId)
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ProcessCanceledException) {
        // The platform work may still have run: the record follows what the IDE has now, then the cancellation goes on.
        withContext(NonCancellable) { noteWhatIsThere(id) }
      }
      else {
        tryRestore(token, e)
      }
      throw e
    }

    ui.afterUninstall(pluginId)
    if (result == UninstallResult.NEEDS_RESTART) {
      // Still loaded until the next start: its windows come back meanwhile.
      token?.let { ui.restore(it) }
      return TakeOut.NeedsRestart(unstageFailure)
    }
    return TakeOut.Gone(result, unstageFailure)
  }

  /** After an uninstall that may or may not have happened: `lastSeenInstalled` from the IDE; gone means off. */
  private fun noteWhatIsThere(id: CustomizationId) {
    val now = observe(id.pluginId)
    val gone = now.loadedVersion == null && !now.jarInstalled
    records.updateIf(id.value, { true }) { it.copy(wanted = it.wanted && !gone, lastSeenInstalled = now.jarInstalled) }
    writeOnIds()
  }

  private suspend fun tryRestore(token: RestoreToken?, cause: Exception) {
    if (token == null) return
    try {
      ui.restore(token)
    }
    catch (s: Exception) {
      if (s is ProcessCanceledException || s is CancellationException) throw s
      cause.addSuppressed(s)
    }
  }

  // ---- helpers ----

  private data class Observed(val loadedVersion: String?, val jarInstalled: Boolean)

  private fun observe(pluginId: String) = Observed(gw.loaded(pluginId)?.version, gw.installedJar(pluginId) != null)

  private fun isInIde(id: CustomizationId): Boolean = gw.inPluginSetNotLoaded(id.pluginId) || observe(id.pluginId).let { it.loadedVersion != null || it.jarInstalled }

  private suspend fun <T : Any> bounded(block: suspend () -> T): T? = withTimeoutOrNull(quietWait) { block() }

  private fun busy(id: CustomizationId, name: String?, before: Observed, what: String): Report {
    val now = observe(id.pluginId)
    val state = if (now == before) {
      "nothing was changed"
    }
    else {
      "the IDE's state changed meanwhile: ${now.loadedVersion?.let { "version $it is loaded" } ?: "no version is loaded"}, " +
      "its jar is ${if (now.jarInstalled) "installed" else "not installed"}"
    }
    return Report(Outcome.BLOCKED, id.value, "blocked: the IDE is busy ($what did not answer within $quietWait); $state", name)
  }

  /**
   * Our pending and in-flight marks, then the IDE's own staged install of it: nothing of it is installed at the next start.
   * Returns why the staged install could not be taken back, or null. A disable goes on regardless (at worst the next start
   * installs the staged build, and the startup check sees it); a remove then keeps the applied build that install needs.
   */
  private fun clearMarks(id: CustomizationId): String? {
    applied.clearPending(id)
    applied.clearInFlight(id)
    return try {
      gw.unstage(id.pluginId)
      null
    }
    catch (e: IOException) {
      LOG.warn("cannot take back the staged install of $id", e)
      e.message ?: e.javaClass.simpleName
    }
  }

  /** `wanted` off and `lastSeenInstalled` from the IDE, then this IDE's state file. */
  private fun markOff(id: CustomizationId) {
    val installed = gw.installedJar(id.pluginId) != null
    records.updateIf(id.value, { true }) { it.copy(wanted = false, lastSeenInstalled = installed) }
    writeOnIds()
  }

  private fun writeOnIds() {
    ideState.writeOnIds(records.all().filter { it.wanted }.mapTo(HashSet()) { it.id })
  }

  private fun recordedToolWindows(id: CustomizationId): List<String> =
    records.get(id)?.contributions.orEmpty().filter { it.kind == TOOL_WINDOW }.map { it.name }

  /** The note for a source folder that differs from build [hash]; null when it matches or there is no source folder. */
  private fun changedNote(id: CustomizationId, hash: String): String? {
    val source = pipeline.currentSourceHash(id) ?: return null
    return if (source != hash) CHANGED else null
  }

  private fun sameBytes(a: Path?, b: Path): Boolean {
    if (a == null) return false
    return try {
      Files.size(a) == Files.size(b) && Files.mismatch(a, b) == -1L
    }
    catch (e: IOException) {
      LOG.info("cannot compare $a with $b", e)
      false
    }
  }

  /**
   * Moves [source] to `trash/<id>-<time>` (with `-2`, `-3`, ... when that name is taken). Returns where it went, or null when it
   * could not be moved (it then stays where it is: the source is never deleted).
   */
  private fun toTrash(id: CustomizationId, source: Path): Path? {
    val trash = try {
      paths.ensureSecureDir(paths.trash)
    }
    catch (e: IOException) {
      LOG.warn("cannot use the trash folder ${paths.trash}", e)
      return null
    }
    val base = "${id.value}-${TRASH_TIME.format(clock())}"
    for (n in 1..MAX_TRASH_TRIES) {
      val target = trash.resolve(if (n == 1) base else "$base-$n")
      if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) continue
      try {
        // Same folder tree (~/.monet), so a rename: never a copy and delete.
        Files.move(source, target)
        return target
      }
      catch (_: FileAlreadyExistsException) {
        continue
      }
      catch (e: IOException) {
        LOG.warn("cannot move $source to $target", e)
        return null
      }
    }
    return null
  }

  private fun notFound(id: CustomizationId) =
    Report(Outcome.NOT_FOUND, id.value, "not found: this IDE has no record, build or source folder of ${id.value}")

  private companion object {
    const val TOOL_WINDOW = "tool window"
    const val SWITCHED_OFF = "switched off in Plugins settings"
    const val CHANGED = "Changed since the last apply"
    const val MAX_TRASH_TRIES = 100
    val QUIET_GRACE = 5.seconds
    val TRASH_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss").withZone(ZoneOffset.UTC)
  }
}
