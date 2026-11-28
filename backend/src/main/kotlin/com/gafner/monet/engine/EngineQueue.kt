package com.gafner.monet.engine

import com.gafner.monet.store.CustomizationId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** [HOLD] exists for the light tests only: it waits for a gate the test owns (see `CustomizationEngine.holdQueueForTests`). */
enum class JobKind { APPLY, DISABLE, ENABLE, REMOVE, RECONCILE, HOLD }

/**
 * What one job does. [id] is null only for [JobKind.RECONCILE]; [hash] is the snapshot tree hash of an [JobKind.APPLY]
 * (null for the other kinds); [everywhere] is the "remove from every IDE" choice of a [JobKind.REMOVE].
 */
data class JobKey(val id: CustomizationId?, val kind: JobKind, val hash: String?, val everywhere: Boolean = false)

sealed interface JobState {
  data object Queued : JobState
  data object Running : JobState
  data class Done(val report: Report) : JobState
}

/**
 * The one engine queue (spec 6.3): one job runs at a time, for all customizations and all sessions, in submit order.
 *
 * - An apply of the same id and hash as the newest job of that id attaches to it (returns its [JobId]) while it waits or
 *   runs, or when it "just finished": it ended at most [ATTACH_WINDOW] ago with an outcome that the same hash would give
 *   again ([Outcome.LOADED], [Outcome.INVALID], [Outcome.COMPILE_FAILED]). [Outcome.BLOCKED], [Outcome.RESTART_NEEDED],
 *   [Outcome.LOAD_FAILED] and [Outcome.INTERNAL_ERROR] depend on the IDE's state at that moment, so applying again runs
 *   again. Any later job of the same id (disable, remove, another apply) ends the window, since it is then the newest.
 * - An apply of the same id with another hash waits behind the running job. At most one apply waits per id: a newer one
 *   replaces the older waiting one, which ends [Outcome.REPLACED] ("replaced by a newer apply") and never runs.
 * - Disable, enable, remove and reconcile are jobs in the same queue; they never attach or replace.
 *
 * Because nothing else runs engine work, two steps of the same customization never overlap: in particular
 * `AppliedStore.prune` never runs while an `AppliedStore.commit` of the same id runs, which the store relies on.
 *
 * A waiter that is cut off or cancelled ([await]) never cancels the job: the job goes on and its result is kept for
 * [state] and [lastResult]. When [runner] throws, the job ends [Outcome.INTERNAL_ERROR] with the message and the stack, and
 * the queue goes on with the next job. A CancellationException is never turned into a result: it is rethrown, and only
 * cancelling [scope] stops the queue.
 *
 * @param scope owns the one consumer coroutine (normally the engine service's scope)
 * @param nowMillis a monotonic clock in milliseconds, for the attach window
 * @param runner does the work of one job; called for one job at a time
 */
class EngineQueue(
  scope: CoroutineScope,
  private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
  private val runner: suspend (JobKey) -> Report,
) {
  private class Entry(val job: JobId, val key: JobKey) {
    val result = CompletableDeferred<Report>()
    // All fields below are guarded by the queue's lock.
    var running = false
    var report: Report? = null
    /** When the runner ended, by [nowMillis]; null while the job has not run to its end. */
    var finishedAt: Long? = null
  }

  private val lock = Any()
  private val jobs = LinkedHashMap<JobId, Entry>()
  /** The newest job submitted for each id, unless it was replaced. */
  private val newest = HashMap<CustomizationId, Entry>()
  /** The last job that ran to its end for each id. */
  private val lastDone = HashMap<CustomizationId, Entry>()
  private val pending = Channel<JobId>(Channel.UNLIMITED)

  init {
    scope.launch(CoroutineName("monet-engine-queue")) {
      for (job in pending) runOne(job)
    }
  }

  /** Queues [key], or returns the job it attaches to (see the class comment). Never blocks and never suspends. */
  fun submit(key: JobKey): JobId = synchronized(lock) {
    val id = key.id
    if (id != null && key.kind == JobKind.APPLY) {
      val last = newest[id]
      if (last != null && last.key.kind == JobKind.APPLY && last.key.hash == key.hash && canAttach(last)) return last.job
    }
    val entry = Entry(JobId("job-${UUID.randomUUID()}"), key)
    if (id != null && key.kind == JobKind.APPLY) {
      jobs.values.firstOrNull { it.key.id == id && it.key.kind == JobKind.APPLY && !it.running && it.report == null }
        ?.let { replaced ->
          val report = Report(Outcome.REPLACED, id.value, "replaced by a newer apply", note = "newer job: ${entry.job}")
          replaced.report = report
          replaced.result.complete(report)
        }
    }
    jobs[entry.job] = entry
    if (id != null) newest[id] = entry
    pending.trySend(entry.job)
    entry.job
  }

  /**
   * Waits up to [max] for [job] to end and returns its state then: [JobState.Done], or [JobState.Queued] / [JobState.Running]
   * when [max] ran out. Cancelling the caller only stops the wait.
   *
   * @throws IllegalArgumentException when [job] is not known (never submitted, or from before the IDE started)
   */
  suspend fun await(job: JobId, max: Duration): JobState = awaitOrNull(job, max) ?: throw IllegalArgumentException("unknown job $job")

  /** Like [await], but null when [job] is not known (never submitted, from before the IDE started, or forgotten long after its end). */
  suspend fun awaitOrNull(job: JobId, max: Duration): JobState? {
    val entry = synchronized(lock) { jobs[job] } ?: return null
    withTimeoutOrNull(max) { entry.result.await() }
    return synchronized(lock) { stateOf(entry) }
  }

  /** The state of [job], or null when it is not known. */
  fun state(job: JobId): JobState? = synchronized(lock) { jobs[job]?.let(::stateOf) }

  /** The last job of [id] that ran to its end, and its report (replaced jobs never count). */
  fun lastResult(id: CustomizationId): Pair<JobId, Report>? = synchronized(lock) {
    lastDone[id]?.let { it.job to it.report!! }
  }

  /** Called under the lock. Queued and running jobs always; a finished one only within the window (class comment). */
  private fun canAttach(entry: Entry): Boolean {
    val report = entry.report ?: return true
    val finishedAt = entry.finishedAt ?: return false // replaced
    return report.outcome in REPEATABLE && nowMillis() - finishedAt <= ATTACH_WINDOW.inWholeMilliseconds
  }

  private fun stateOf(entry: Entry): JobState = entry.report?.let(JobState::Done) ?: if (entry.running) JobState.Running else JobState.Queued

  private suspend fun runOne(job: JobId) {
    val entry = synchronized(lock) {
      jobs[job]?.takeIf { it.report == null }?.also { it.running = true }
    } ?: return // replaced while it waited
    var report: Report? = null
    // The runner runs in a child: if it lets a CancellationException of its own escape (a leaked withTimeout), that
    // exception is rethrown and ends only the child, and the queue goes on. When the queue itself is cancelled,
    // coroutineScope rethrows that cancellation.
    coroutineScope {
      launch {
        report = try {
          runner(entry.key)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          internalError(entry.key, e.message ?: e.javaClass.name, e.stackTraceToString())
        }
      }
    }
    // Only reached when the queue is still active: the runner's own cancellation ended the child without a report.
    val final = report ?: internalError(entry.key, "the job was cancelled before it finished", null)
    synchronized(lock) {
      entry.running = false
      entry.report = final
      entry.finishedAt = nowMillis()
      entry.key.id?.let { lastDone[it] = entry }
      entry.result.complete(final)
      forgetOldJobs()
    }
  }

  private fun internalError(key: JobKey, message: String, stack: String?): Report =
    Report(Outcome.INTERNAL_ERROR, key.id?.value ?: "", "internal error: $message", stack = stack)

  /** Keeps at most [KEPT_JOBS] jobs, dropping the oldest finished ones that no id still points at. Called under the lock. */
  private fun forgetOldJobs() {
    if (jobs.size <= KEPT_JOBS) return
    val referenced = HashSet<JobId>()
    newest.values.forEach { referenced += it.job }
    lastDone.values.forEach { referenced += it.job }
    val it = jobs.values.iterator()
    while (jobs.size > KEPT_JOBS && it.hasNext()) {
      val e = it.next()
      if (e.report != null && e.job !in referenced) it.remove()
    }
  }

  companion object {
    /** How long after its end a finished apply still takes an apply of the same id and hash. */
    val ATTACH_WINDOW: Duration = 60.seconds

    /** Outcomes the same snapshot hash would give again. */
    private val REPEATABLE = setOf(Outcome.LOADED, Outcome.INVALID, Outcome.COMPILE_FAILED)
    private const val KEPT_JOBS = 256
  }
}
