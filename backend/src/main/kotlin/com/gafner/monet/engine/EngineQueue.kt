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

enum class JobKind { APPLY, DISABLE, ENABLE, REMOVE, RECONCILE }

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
 * - An apply of the same id and hash as the newest job of that id attaches to it (returns its [JobId]) while it waits, runs
 *   or has finished ("just finished": the last job of that id is that apply). It does not attach to a finished job that
 *   ended [Outcome.BLOCKED] or [Outcome.RESTART_NEEDED], or that failed inside the engine: those depend on the IDE's state
 *   at that moment, not on the code, so applying again has to try again.
 * - An apply of the same id with another hash waits behind the running job. At most one apply waits per id: a newer one
 *   replaces the older waiting one, which ends [Outcome.REPLACED] ("replaced by a newer apply") and never runs.
 * - Disable, enable, remove and reconcile are jobs in the same queue; they never attach or replace.
 *
 * Because nothing else runs engine work, two steps of the same customization never overlap: in particular
 * `AppliedStore.prune` never runs while an `AppliedStore.commit` of the same id runs, which the store relies on.
 *
 * A waiter that is cut off or cancelled ([await]) never cancels the job: the job goes on and its result is kept for
 * [state] and [lastResult]. When [runner] throws, the job ends [Outcome.LOAD_FAILED] with the stack, and the queue goes on
 * with the next job. Only cancelling [scope] stops the queue.
 *
 * @param scope owns the one consumer coroutine (normally the engine service's scope)
 * @param runner does the work of one job; called for one job at a time
 */
class EngineQueue(scope: CoroutineScope, private val runner: suspend (JobKey) -> Report) {
  private class Entry(val job: JobId, val key: JobKey) {
    val result = CompletableDeferred<Report>()
    // All fields below are guarded by the queue's lock.
    var running = false
    var report: Report? = null
    /** True when [report] is a real result of the runner that a later apply may attach to. */
    var attachable = false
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
      if (last != null && last.key.kind == JobKind.APPLY && last.key.hash == key.hash && (last.report == null || last.attachable)) {
        return last.job
      }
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
  suspend fun await(job: JobId, max: Duration): JobState {
    val entry = synchronized(lock) { jobs[job] } ?: throw IllegalArgumentException("unknown job $job")
    withTimeoutOrNull(max) { entry.result.await() }
    return synchronized(lock) { stateOf(entry) }
  }

  /** The state of [job], or null when it is not known. */
  fun state(job: JobId): JobState? = synchronized(lock) { jobs[job]?.let(::stateOf) }

  /** The last job of [id] that ran to its end, and its report (replaced jobs never count). */
  fun lastResult(id: CustomizationId): Pair<JobId, Report>? = synchronized(lock) {
    lastDone[id]?.let { it.job to it.report!! }
  }

  private fun stateOf(entry: Entry): JobState = entry.report?.let(JobState::Done) ?: if (entry.running) JobState.Running else JobState.Queued

  private suspend fun runOne(job: JobId) {
    val entry = synchronized(lock) {
      jobs[job]?.takeIf { it.report == null }?.also { it.running = true }
    } ?: return // replaced while it waited
    var report: Report? = null
    var failed = false
    // The runner runs in a child: if it lets a CancellationException of its own escape, only the child ends, and the queue
    // goes on. When the queue itself is cancelled, coroutineScope rethrows that cancellation.
    coroutineScope {
      launch {
        report = try {
          runner(entry.key)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          failed = true
          failure(entry.key, e)
        }
      }
    }
    val final = report ?: failure(entry.key, CancellationException("the job was cancelled")).also { failed = true }
    synchronized(lock) {
      entry.running = false
      entry.report = final
      entry.attachable = !failed && final.outcome != Outcome.BLOCKED && final.outcome != Outcome.RESTART_NEEDED
      entry.key.id?.let { lastDone[it] = entry }
      entry.result.complete(final)
      forgetOldJobs()
    }
  }

  private fun failure(key: JobKey, e: Throwable): Report =
    Report(Outcome.LOAD_FAILED, key.id?.value ?: "", "internal error: ${e.message ?: e.javaClass.name}", stack = e.stackTraceToString())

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

  private companion object {
    const val KEPT_JOBS = 256
  }
}
