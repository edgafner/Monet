package com.gafner.monet.startup

import com.gafner.monet.engine.CustomizationEngine
import com.gafner.monet.link.LinkApproval
import com.gafner.monet.link.LinkServer
import com.intellij.notification.Notification
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.jetbrains.annotations.TestOnly
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

private val LOG = logger<StartOnce>()

/**
 * The one-time startup work (global constraints): submit a `RECONCILE` job, start the link, and ask about it once. Triggered by
 * [StartOnceActivity] and [StartOnceAppListener]; runs once per load of our plugin ([AtomicBoolean]).
 *
 * In unit-test mode a trigger does nothing unless a test called [optInForTests]: the light-test project opens before a test can
 * swap in temporary paths. On Windows (spec §13: the secure folders are POSIX-only in this version) it starts nothing and, once,
 * logs and notifies "Monet does not run on Windows in this version". That notification is expired when this is disposed.
 */
@Service(Service.Level.APP)
class StartOnce(private val cs: CoroutineScope) : Disposable {
  private val started = AtomicBoolean(false)
  private val windowsNoted = AtomicBoolean(false)
  private val count = AtomicInteger()

  @Volatile
  private var optedIn = false

  /** Whether a trigger since the opt-in started the link itself (it was not running before). */
  @Volatile
  private var startedLink = false

  @Volatile
  private var windowsNotice: Notification? = null

  /** How many triggers did the work (at most 1 per load, or per opt-in). */
  val starts: Int get() = count.get()

  fun trigger(osName: String = System.getProperty("os.name")) {
    if (ApplicationManager.getApplication().isUnitTestMode && !optedIn) return
    if (osName.startsWith("windows", ignoreCase = true)) {
      if (windowsNoted.compareAndSet(false, true)) noteWindows()
      return
    }
    if (!started.compareAndSet(false, true)) return
    count.incrementAndGet()
    // First: the startup check is then the queue's first job, ahead of any apply that arrives once the link is up, so a pending
    // build is installed before anything else (spec 6.3 crash table).
    attempt("submit the startup reconcile") { CustomizationEngine.getInstance().submitReconcile() }
    val server = LinkServer.getInstance()
    val wasRunning = server.port != null
    attempt("start the link") { server.start() }
    startedLink = !wasRunning && server.port != null
    attempt("ask about the link") { LinkApproval.getInstance().askOnce() }
  }

  /** [trigger] off the calling thread (the app listener's callbacks come on the EDT; starting the link does file IO). */
  fun triggerInBackground() {
    cs.launch(Dispatchers.IO + CoroutineName("monet-start-once")) { trigger() }
  }

  /** Resets the guard and [starts] and lets triggers run until [parent] is disposed; then stops the link a trigger started. */
  @TestOnly
  fun optInForTests(parent: Disposable) {
    reset()
    optedIn = true
    Disposer.register(parent) {
      if (startedLink) LinkServer.getInstanceIfCreated()?.stop()
      optedIn = false
      reset()
    }
  }

  override fun dispose() {
    windowsNotice?.expire()
    windowsNotice = null
  }

  private fun reset() {
    started.set(false)
    windowsNoted.set(false)
    count.set(0)
    startedLink = false
    windowsNotice?.expire()
    windowsNotice = null
  }

  private fun noteWindows() {
    LOG.warn(WINDOWS_TEXT)
    val notification = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID).createNotification(WINDOWS_TEXT, NotificationType.WARNING)
    windowsNotice = notification
    notification.notify(null)
  }

  /** Runs [step]; a failure is logged and the next step still runs. Cancellation is rethrown. */
  private inline fun attempt(what: String, step: () -> Unit) {
    try {
      step()
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ProcessCanceledException) throw e
      LOG.warn("Monet could not $what", e)
    }
  }

  companion object {
    const val GROUP_ID: String = "Monet"
    const val WINDOWS_TEXT: String = "Monet does not run on Windows in this version"

    fun getInstance(): StartOnce = service()
  }
}
