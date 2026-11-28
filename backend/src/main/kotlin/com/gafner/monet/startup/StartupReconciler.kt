package com.gafner.monet.startup

import com.gafner.monet.engine.ApplyPipeline
import com.gafner.monet.engine.Contribution
import com.gafner.monet.engine.Lifecycle
import com.gafner.monet.engine.Outcome
import com.gafner.monet.engine.Report
import com.gafner.monet.gateway.PlatformGateway
import com.gafner.monet.store.AppliedStore
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.CustomizationRecord
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.RecordStore
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.cancellation.CancellationException

private val LOG = logger<StartupReconciler>()

/**
 * The startup check (spec 6.6), the runner of the engine's `RECONCILE` job: it brings the records, the applied store and the
 * installed jars into line after a restart, a crash (spec 6.3 crash table) or an IDE upgrade. It runs in the engine queue like any
 * job, in the background, and never opens a dialog (no `Messages`, no `DialogWrapper`): everything the IDE does goes through
 * [ApplyPipeline] and [Lifecycle], with their quiet-IDE checks.
 *
 * **What is true.** The record store is saved lazily, so a record written just before an exit may be lost. The applied store's
 * marks (`pending`, `inflight`, `current`) are forced to disk, and the plugins folder is what it is: those are the truth, and a
 * record that disagrees with them is rewritten from them. Nothing is done on a record alone when the marks or the store say
 * otherwise.
 *
 * **Order** (spec 6.3: a pending build is installed "before anything else"):
 * 1. every pending build (a "restart needed" result), then
 * 2. every in-flight build (an exit in the middle of a swap), read again after step 1, then
 * 3. every other record: the applied store's `current` against the installed jar, the IDE branch, the Plugins page, the
 *    snapshot; and every id the applied store has a `current` of (or that has a source folder) whose record was lost (its first
 *    save never reached the disk): the record is written again from `current`, then checked like the others, then
 * 4. built plugins with our prefix that are none of these ids (as `customization_list` counts them: "unknown customization",
 *    reported, never loaded or uninstalled), then
 * 5. the update source of our own plugin (spec 6.5).
 *
 * **The IDE's state wins** (spec 6.4). A customization switched off in Plugins settings, or uninstalled there, gets `wanted = off`
 * and is never touched or put back; `wanted = off` is never turned on here. The one exception is a pending or in-flight mark: it
 * is written only by an Apply or Enable, and every writer of `wanted = off` clears both marks first (Disable, Remove, the switched-off
 * install), so a mark is always newer than any `wanted = off` and is the user's own last request.
 *
 * Each id ends with one [Report], and its row state goes to [CustomizationRecord.reconcileState]. A failure while checking one id
 * is that id's [Outcome.INTERNAL_ERROR]; the others are still checked.
 */
class StartupReconciler(
  private val gw: PlatformGateway,
  private val records: RecordStore,
  private val applied: AppliedStore,
  private val pipeline: ApplyPipeline,
  private val lifecycle: Lifecycle,
  private val paths: MonetPaths,
) {
  /** One id's result: the report, and the row state written to [CustomizationRecord.reconcileState]. */
  private class Checked(val report: Report, val state: String)

  private enum class Mark { PENDING, IN_FLIGHT }

  suspend fun reconcile(): List<Report> {
    val done = LinkedHashMap<CustomizationId, Checked>()
    for ((id, jar) in applied.pending()) guarded(id) { markedBuild(id, jar, Mark.PENDING) }?.let { done[id] = it }
    for ((id, jar) in applied.inFlight()) {
      val first = done[id]
      if (first == null) {
        guarded(id) { markedBuild(id, jar, Mark.IN_FLIGHT) }?.let { done[id] = it }
      }
      else if (first.report.outcome != Outcome.BLOCKED && first.report.outcome != Outcome.INTERNAL_ERROR) {
        // Both marks name the same build (a refused uninstall writes the pending mark, then clears the in-flight one): the
        // pending step settled it.
        applied.clearInFlight(id)
      }
    }
    for (record in records.all().sortedBy { it.id }) {
      val id = CustomizationId.parse(record.id) ?: continue
      if (id in done) continue
      guarded(id) { checkRecord(id, record, interrupted = false) }?.let { done[id] = it }
    }
    val sourceIds = paths.sourceIds()
    for (id in (applied.ids() + sourceIds).distinct().sortedBy { it.value }) {
      if (id in done || records.get(id) != null) continue
      guarded(id) { lostRecord(id) }?.let { done[id] = it }
    }
    for ((id, checked) in done) records.updateIf(id.value, { true }) { it.copy(reconcileState = checked.state) }

    val reports = done.values.mapTo(ArrayList()) { it.report }
    // Known as `customization_list` knows them: a source folder or a record (plus what this check settled).
    val known = (sourceIds + done.keys + records.all().mapNotNull { CustomizationId.parse(it.id) }).mapTo(HashSet()) { it.pluginId }
    reports += unknownCustomizations(known)
    attempt("give our own plugin its update source") { gw.assignUpdateSource(OWN_PLUGIN_ID) }
    return reports
  }

  // ---- steps 1 and 2: the marks ----

  /**
   * A build a mark names. Already running in the IDE (it ran the staged install, or the copy had finished: crash table row 3):
   * made current, the record rewritten from it, the mark cleared. Otherwise installed (rebuilt, when it was built for another
   * branch). A build that cannot run here (invalid, compile failed, missing) loses its mark, and the record is checked as after
   * an interrupted swap.
   */
  private suspend fun markedBuild(id: CustomizationId, jar: Path, mark: Mark): Checked {
    val pluginId = id.pluginId
    if (switchedOff(pluginId)) return switchOff(id, records.get(id))
    if (gw.loaded(pluginId) != null && sameBytes(gw.installedJar(pluginId), jar)) {
      val record = pipeline.recordBuild(id, jar, wanted = true)
      if (record != null) {
        clear(id, mark)
        // Spec 6.5: after each load (the IDE's own, here) the update source.
        attempt("give $id its update source") { gw.assignUpdateSource(pluginId) }
        return Checked(Report(Outcome.LOADED, id.value, "loaded: ${record.name}; the IDE loaded it at startup", record.name, contributionsOf(record)), LOADED)
      }
    }
    val hash = requireNotNull(jar.parent?.fileName?.toString()) { "not a jar of the applied store: $jar" }
    val report = if (otherBranch(pipeline.builtForBranch(jar))) pipeline.rebuild(id, hash) else pipeline.installApplied(id, jar)
    return when (report.outcome) {
      // Nothing changed: the marks stay, and the next start tries again.
      Outcome.BLOCKED -> Checked(report, stateOf(report))
      // The build now waits under a pending mark (always written before this returns): the in-flight one is not needed.
      Outcome.RESTART_NEEDED -> {
        if (mark == Mark.IN_FLIGHT) applied.clearInFlight(id)
        Checked(report, stateOf(report))
      }
      Outcome.INVALID, Outcome.NOT_FOUND, Outcome.COMPILE_FAILED -> {
        clear(id, mark)
        // The same build as `current`: checking the record would only build or install it again, with the same result.
        if (hash == applied.currentHash(id)) return Checked(report, stateOf(report))
        val after = records.get(id)?.let { checkRecord(id, it, interrupted = true) } ?: return Checked(report, stateOf(report))
        val r = after.report
        Checked(
          report.copy(message = "${report.message}; the build before it: ${r.message}", problems = report.problems + r.problems, note = report.note ?: r.note),
          after.state,
        )
      }
      else -> {
        clear(id, mark)
        Checked(report, stateOf(report))
      }
    }
  }

  private fun clear(id: CustomizationId, mark: Mark) {
    when (mark) {
      Mark.PENDING -> applied.clearPending(id)
      Mark.IN_FLIGHT -> applied.clearInFlight(id)
    }
  }

  // ---- step 3: the records ----

  /**
   * [id] has a `current` build but no record: its first apply set `current` (forced to disk) and wrote the record (saved lazily),
   * and the IDE exited before that save. The record is written again from `current` and checked like any other. Null for an id
   * with nothing applied (a source folder never applied): there is nothing to check.
   */
  private suspend fun lostRecord(id: CustomizationId): Checked? {
    val jar = applied.currentJar(id) ?: return null
    // Wanted: only a swap that loaded it (or the switched-off install, which the Plugins-page check below sees) sets `current`.
    val record = pipeline.recordBuild(id, jar, wanted = true) ?: return null
    val checked = checkRecord(id, record, interrupted = false)
    return Checked(checked.report.copy(message = "${checked.report.message} (its lost record was written again from the applied store)"), checked.state)
  }

  /**
   * One record without marks. [interrupted]: a swap of it was cut off (a mark named a build that could not run), so a missing jar
   * is the swap's doing, never an uninstall on the Plugins page.
   */
  private suspend fun checkRecord(id: CustomizationId, given: CustomizationRecord, interrupted: Boolean): Checked {
    val pluginId = id.pluginId
    if (switchedOff(pluginId)) return switchOff(id, given)
    val currentHash = applied.currentHash(id)
    val currentJar = applied.currentJar(id)
    var record = given
    // `current` is forced to disk before the record is written: a record behind it lost its last save, and is rewritten from it.
    if (currentHash != null && currentJar != null && record.appliedHash != currentHash) {
      record = pipeline.recordBuild(id, currentJar, wanted = record.wanted) ?: record
    }
    if (!record.wanted) return off(id, record)
    if (currentHash == null || currentJar == null || applied.snapshotDir(id, currentHash) == null) {
      return Checked(Report(Outcome.NOT_FOUND, id.value, "not found: the applied snapshot is missing; needs Apply (nothing is compiled from the source)", record.name), NEEDS_APPLY)
    }

    val installed = gw.installedJar(pluginId)
    val report = when {
      // Built for another IDE branch (an IDE upgrade): rebuilt from the applied snapshot, never from the source (spec 6.6).
      otherBranch(record.builtForBranch) || otherBranch(pipeline.builtForBranch(currentJar)) -> pipeline.rebuild(id, currentHash)
      installed == null && record.lastSeenInstalled && !interrupted -> return uninstalledOnPluginsPage(id, record)
      // Not installed and not seen installed: a rollback that could not put the last good build back.
      installed == null -> pipeline.installApplied(id, currentJar)
      // A cut-off copy, or a failed build left in because its uninstall needed a restart: `current` replaces it.
      !sameBytes(installed, currentJar) -> pipeline.installApplied(id, currentJar)
      // The right jar, but the IDE did not load it at startup.
      gw.loaded(pluginId) == null -> pipeline.installApplied(id, currentJar)
      else -> {
        records.updateIf(id.value, { !it.lastSeenInstalled }) { it.copy(lastSeenInstalled = true) }
        Report(Outcome.LOADED, id.value, "loaded: ${record.name}", record.name, contributionsOf(record))
      }
    }
    val note = changedNote(id, currentHash)
    val noted = if (note != null && report.note == null) report.copy(note = note) else report
    return Checked(noted, stateOf(noted))
  }

  /** `wanted = off`: nothing is installed or turned on. Only `lastSeenInstalled` follows the IDE. */
  private fun off(id: CustomizationId, record: CustomizationRecord): Checked {
    val pluginId = id.pluginId
    val installed = gw.installedJar(pluginId) != null
    records.updateIf(id.value, { it.lastSeenInstalled != installed }) { it.copy(lastSeenInstalled = installed) }
    val message = if (gw.loaded(pluginId) != null) {
      "disabled: it is off in Monet, but the IDE loaded it at startup; Disable takes it out, Enable keeps it on"
    }
    else {
      "disabled: it is off in this IDE; Enable puts the applied build back"
    }
    return Checked(Report(Outcome.DISABLED, id.value, message, record.name), DISABLED)
  }

  /**
   * Off on the Plugins page and not loaded (in 263 the IDE keeps the descriptor of a plugin it found disabled at startup, findings
   * §18.20, so [Lifecycle.disable] neither installs nor uninstalls it): `wanted = off`, its marks and staged install cleared.
   */
  private suspend fun switchOff(id: CustomizationId, record: CustomizationRecord?): Checked {
    // Cleared here too: without a record and with nothing in the IDE, Disable stops at "not found" before its own clearing, and
    // the marks would come back at every start.
    applied.clearPending(id)
    applied.clearInFlight(id)
    try {
      gw.unstage(id.pluginId)
    }
    catch (e: IOException) {
      LOG.warn("cannot take back the staged install of $id", e)
    }
    if (record != null) {
      val r = lifecycle.disable(id)
      if (r.outcome == Outcome.BLOCKED) return Checked(r, stateOf(r))
    }
    return Checked(Report(Outcome.DISABLED, id.value, "disabled: it is $SWITCHED_OFF; Monet does not switch it back on", record?.name), SWITCHED_OFF)
  }

  /** Wanted, installed last time, missing now, same branch, no marks: the user uninstalled it on the Plugins page (spec 6.6). */
  private suspend fun uninstalledOnPluginsPage(id: CustomizationId, record: CustomizationRecord): Checked {
    // Nothing of it is in the IDE: this only clears its marks and staged install and writes `wanted = off`.
    val r = lifecycle.disable(id)
    if (r.outcome == Outcome.BLOCKED) return Checked(r, stateOf(r))
    return Checked(
      Report(Outcome.DISABLED, id.value, "disabled: it was uninstalled on the Plugins page; Monet does not put it back (Enable does)", record.name),
      SWITCHED_OFF,
    )
  }

  // ---- step 4: unknown customizations ----

  private fun unknownCustomizations(known: Set<String>): List<Report> {
    // Any failure (a jar the IDE cannot read) ends only this step, never the job.
    val installed = try {
      gw.installedCustomizations()
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ProcessCanceledException) throw e
      LOG.warn("cannot list the installed customizations", e)
      return emptyList()
    }
    return installed.filter { it.id !in known }.map {
      val name = it.name.removePrefix(NAME_PREFIX)
      Report(
        Outcome.NOT_FOUND, it.id,
        "unknown customization: $name is a built plugin with Monet's prefix and no record in this IDE; Monet never loads it on its own",
        name,
      )
    }
  }

  // ---- helpers ----

  /** Off on the Plugins page: on the IDE's disabled list, and nothing of it is loaded. */
  private fun switchedOff(pluginId: String): Boolean = gw.isDisabled(pluginId) && gw.loaded(pluginId) == null

  private fun otherBranch(branch: String?): Boolean = branch != null && branch != gw.ideBranch()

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

  /** [block]'s result (null: nothing to report); a failure is the id's INTERNAL_ERROR, its marks kept for the next start. */
  private suspend fun guarded(id: CustomizationId, block: suspend () -> Checked?): Checked? =
    try {
      block()
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ProcessCanceledException) throw e
      LOG.warn("the startup check of $id failed", e)
      val report = Report(
        Outcome.INTERNAL_ERROR, id.value, "internal error: the startup check failed: ${e.message ?: e.javaClass.name}", stack = e.stackTraceToString(),
      )
      Checked(report, stateOf(report))
    }

  private inline fun attempt(what: String, step: () -> Unit) {
    try {
      step()
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ProcessCanceledException) throw e
      LOG.warn("the startup check could not $what", e)
    }
  }

  private companion object {
    const val OWN_PLUGIN_ID = "com.gafner.monet"
    const val NAME_PREFIX = "Customization: "
    const val SWITCHED_OFF = "switched off in Plugins settings"
    const val CHANGED = "Changed since the last apply"
    const val LOADED = "loaded"
    const val DISABLED = "disabled"
    const val NEEDS_APPLY = "needs Apply"

    fun contributionsOf(record: CustomizationRecord) = record.contributions.map { Contribution(it.kind, it.name, it.runsOnItsOwn) }

    /** The row state (the words of `CustomizationView.state`) for a report. */
    fun stateOf(report: Report): String = when (report.outcome) {
      Outcome.LOADED, Outcome.ENABLED -> LOADED
      Outcome.RESTART_NEEDED -> "restart to apply"
      Outcome.COMPILE_FAILED -> "compile failed"
      Outcome.LOAD_FAILED -> "load failed"
      Outcome.DISABLED -> DISABLED
      Outcome.NOT_FOUND -> NEEDS_APPLY
      Outcome.BLOCKED -> "blocked"
      Outcome.INVALID -> "invalid"
      Outcome.INTERNAL_ERROR -> "internal error"
      Outcome.REPLACED, Outcome.REMOVED -> report.outcome.name.lowercase()
    }
  }
}

/**
 * The one report of the `RECONCILE` job: [Outcome.LOADED] (the check ran), id `*`, `"<n> checked, <m> need attention"`, and one
 * `"<id>: <OUTCOME> <message>"` problem per report of [reports] whose outcome is not [Outcome.LOADED].
 */
fun reconcileReport(reports: List<Report>): Report {
  val problems = reports.filter { it.outcome != Outcome.LOADED }.map { "${it.id}: ${it.outcome} ${it.message}" }
  return Report(Outcome.LOADED, "*", "${reports.size} checked, ${problems.size} need attention", problems = problems)
}
