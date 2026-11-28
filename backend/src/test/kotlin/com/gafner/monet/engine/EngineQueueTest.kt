package com.gafner.monet.engine

import com.gafner.monet.store.CustomizationId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class EngineQueueTest {
  /**
   * The queue runs in a foreground scope (not `backgroundScope`, whose work `advanceUntilIdle` skips) that every test
   * cancels at its end.
   */
  private val queueJob = Job()

  private fun TestScope.queueScope(): CoroutineScope = CoroutineScope(coroutineContext + queueJob)

  private fun queueTest(body: suspend TestScope.() -> Unit) = runTest {
    try {
      body()
    } finally {
      queueJob.cancel()
    }
  }

  private val a = CustomizationId.parse("a")!!
  private val b = CustomizationId.parse("b")!!
  private val c = CustomizationId.parse("c")!!
  private val slow = JobKey(a, JobKind.APPLY, "slow")

  private var runnerCalls = 0
  private val runnerHashes = mutableListOf<String?>()
  private val runnerKinds = mutableListOf<JobKind>()

  private fun k(id: String, hash: String) = JobKey(CustomizationId.parse(id)!!, JobKind.APPLY, hash)

  /**
   * A queue on virtual time whose runner records each call, waits [work] (60 s for [slow]) and then reports [outcome] (by
   * default LOADED).
   */
  private fun TestScope.queue(work: Duration = 1.seconds, outcome: (JobKey) -> Outcome = { Outcome.LOADED }): EngineQueue =
    EngineQueue(queueScope(), { currentTime }) { key ->
      runnerCalls++
      runnerHashes += key.hash
      runnerKinds += key.kind
      delay(if (key == slow) 60.seconds else work)
      Report(outcome(key), key.id?.value ?: "", "done")
    }

  @Test
  fun oneJobAtATime() = queueTest {
    var running = 0
    var maxRunning = 0
    val q = EngineQueue(queueScope()) { key ->
      running++
      maxRunning = maxOf(maxRunning, running)
      delay(3.seconds)
      running--
      Report(Outcome.LOADED, key.id!!.value, "done")
    }
    val jobs = listOf(k("a", "h1"), k("b", "h1"), k("c", "h1"), k("a", "h2"), k("b", "h2")).map { q.submit(it) }
    assertEquals(5, jobs.toSet().size)
    for (job in jobs) assertIs<JobState.Done>(q.await(job, 60.seconds))
    assertEquals(1, maxRunning)
    assertEquals(c, CustomizationId.parse(q.lastResult(c)!!.second.id))
  }

  @Test
  fun sameIdSameHashAttachesWhileRunning() = queueTest {
    val q = queue(work = 10.seconds)
    val first = q.submit(k("a", "h1"))
    runCurrent()
    assertEquals(JobState.Running, q.state(first))
    assertEquals(first, q.submit(k("a", "h1")))
    advanceUntilIdle()
    assertEquals(1, runnerCalls)
  }

  @Test
  fun attachesToJustFinishedJob() = queueTest {
    val q = queue()
    val first = q.submit(k("a", "h1"))
    advanceUntilIdle()
    assertIs<JobState.Done>(q.state(first))
    assertEquals(first, q.submit(k("a", "h1")))
    advanceUntilIdle()
    assertEquals(1, runnerCalls)
  }

  @Test
  fun sameIdNewHashWaitsAndReplacesOlderWaiter() = queueTest {
    val q = queue(work = 10.seconds)
    q.submit(k("a", "h1"))
    runCurrent()
    val w1 = q.submit(k("a", "h2"))
    val w2 = q.submit(k("a", "h3"))
    val replaced = (q.await(w1, 60.seconds) as JobState.Done).report
    assertEquals(Outcome.REPLACED, replaced.outcome)
    assertEquals("a", replaced.id)
    assertEquals(Outcome.LOADED, (q.await(w2, 60.seconds) as JobState.Done).report.outcome)
    assertEquals(listOf<String?>("h1", "h3"), runnerHashes)
  }

  @Test
  fun disableWaitsForRunningApply() = queueTest {
    val q = queue(work = 10.seconds)
    q.submit(k("a", "h1"))
    val disable = q.submit(JobKey(a, JobKind.DISABLE, null))
    runCurrent()
    assertEquals(JobState.Queued, q.state(disable))
    advanceUntilIdle()
    assertEquals(listOf(JobKind.APPLY, JobKind.DISABLE), runnerKinds)
    assertEquals(disable, q.lastResult(a)!!.first)
  }

  @Test
  fun awaitReturnsCurrentStateAfterMax() = queueTest {
    val q = queue()
    val job = q.submit(slow)
    runCurrent()
    val before = currentTime
    assertEquals(JobState.Running, q.await(job, 25.seconds))
    assertEquals(25_000, currentTime - before)
  }

  @Test
  fun awaitOrNullIsNullForAnUnknownJobAndAwaitThrows() = queueTest {
    val q = queue()
    val unknown = JobId("job-00000000-0000-0000-0000-000000000000")
    assertEquals(null, q.awaitOrNull(unknown, 1.seconds))
    assertFailsWith<IllegalArgumentException> { q.await(unknown, 1.seconds) }
    val job = q.submit(k("b", "h"))
    assertIs<JobState.Done>(q.awaitOrNull(job, 10.seconds))
  }

  @Test
  fun jobSurvivesCancelledWaiter() = queueTest {
    val q = queue()
    val job = q.submit(slow)
    val waiter = launch(start = CoroutineStart.UNDISPATCHED) { q.await(job, 25.seconds) }
    runCurrent()
    waiter.cancelAndJoin()
    assertEquals(JobState.Running, q.state(job))
    val done = q.await(job, 600.seconds)
    assertIs<JobState.Done>(done)
    assertEquals(Outcome.LOADED, done.report.outcome)
    assertEquals(1, runnerCalls)
  }

  @Test
  fun lastResultIsKeptPerId() = queueTest {
    val q = queue()
    val ja = q.submit(k("a", "h1"))
    val jb = q.submit(k("b", "h1"))
    advanceUntilIdle()
    assertEquals(ja, q.lastResult(a)!!.first)
    assertEquals(Outcome.LOADED, q.lastResult(a)!!.second.outcome)
    assertEquals(jb, q.lastResult(b)!!.first)
    assertEquals(null, q.lastResult(c))
  }

  @Test
  fun secondSessionQueuesBehindBlockedApply() = queueTest {
    val times = mutableMapOf<String, Pair<Long, Long>>()
    val q = EngineQueue(queueScope()) { key ->
      val id = key.id!!.value
      val start = currentTime
      val report = if (id == "a") {
        delay(10.seconds) // the quiet-IDE wait ran out: a dialog is open
        Report(Outcome.BLOCKED, "a", "blocked: a dialog is open in the IDE (Settings)")
      } else {
        delay(1.seconds)
        Report(Outcome.LOADED, id, "loaded")
      }
      times[id] = start to currentTime
      report
    }
    val ja = q.submit(k("a", "h1"))
    runCurrent()
    val jb = q.submit(k("b", "h1"))
    assertEquals(JobState.Queued, q.state(jb))
    assertEquals(Outcome.BLOCKED, (q.await(ja, 60.seconds) as JobState.Done).report.outcome)
    assertEquals(Outcome.LOADED, (q.await(jb, 60.seconds) as JobState.Done).report.outcome)
    assertTrue(times.getValue("b").first >= times.getValue("a").second, "b started at ${times["b"]}, a ran ${times["a"]}")
  }

  @Test
  fun attachesWithinSixtySecondsOfLoaded() = queueTest {
    val q = queue()
    val first = q.submit(k("a", "h1"))
    advanceUntilIdle()
    advanceTimeBy(59.seconds)
    assertEquals(first, q.submit(k("a", "h1")))
    advanceUntilIdle()
    assertEquals(1, runnerCalls)
  }

  @Test
  fun runsAgainSixtyOneSecondsAfterLoaded() = queueTest {
    val q = queue()
    val first = q.submit(k("a", "h1"))
    advanceUntilIdle()
    advanceTimeBy(61.seconds)
    val second = q.submit(k("a", "h1"))
    assertNotEquals(first, second)
    assertEquals(Outcome.LOADED, (q.await(second, 60.seconds) as JobState.Done).report.outcome)
    assertEquals(2, runnerCalls)
  }

  @Test
  fun interveningDisableEndsTheWindow() = queueTest {
    val q = queue()
    val first = q.submit(k("a", "h1"))
    advanceUntilIdle()
    q.submit(JobKey(a, JobKind.DISABLE, null))
    advanceUntilIdle()
    assertNotEquals(first, q.submit(k("a", "h1")))
    advanceUntilIdle()
    assertEquals(listOf(JobKind.APPLY, JobKind.DISABLE, JobKind.APPLY), runnerKinds)
  }

  @Test
  fun blockedNeverAttaches() = queueTest {
    val q = queue(outcome = { Outcome.BLOCKED })
    val first = q.submit(k("a", "h1"))
    advanceUntilIdle()
    val second = q.submit(k("a", "h1"))
    assertNotEquals(first, second)
    advanceUntilIdle()
    assertEquals(2, runnerCalls)
  }

  @Test
  fun crashingDisableIsInternalErrorAndQueueGoesOn() = queueTest {
    val q = EngineQueue(queueScope(), { currentTime }) { key ->
      if (key.kind == JobKind.DISABLE) error("disk gone")
      Report(Outcome.LOADED, key.id!!.value, "loaded")
    }
    val disable = q.submit(JobKey(a, JobKind.DISABLE, null))
    val apply = q.submit(k("b", "h1"))
    val crashed = (q.await(disable, 60.seconds) as JobState.Done).report
    assertEquals(Outcome.INTERNAL_ERROR, crashed.outcome)
    assertEquals("a", crashed.id)
    assertContains(crashed.message, "disk gone")
    assertContains(crashed.stack!!, "IllegalStateException")
    assertEquals(Outcome.LOADED, (q.await(apply, 60.seconds) as JobState.Done).report.outcome)
  }
}
