package com.gafner.monet.link

import com.gafner.monet.store.RecordStore
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.text.StringUtil
import org.jetbrains.annotations.TestOnly
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

private val LOG = logger<LinkApproval>()

/**
 * The user's say on the link (spec §8.3), stored in [RecordStore.linkAllowed]: `true` allowed, `null` never asked or "Not now"
 * (serve `/v1/state` only, ask again at the next start or at a request 10 minutes later), `false` switched off (set only by part 2's tool window).
 *
 * The question is a notification with **Allow** / **Not now**, never a dialog. It is asked at startup ([askOnce]) and at the
 * moment of need (spec §7.3): an authenticated request while the user has not answered yes ([askWhenNeeded]), at most once per
 * [ASK_AGAIN_AFTER_MS], counted from the last time it was shown or answered "Not now". Every notification created here is
 * expired when this is disposed (its owner is the service; our plugin's unload must not leave our actions showing).
 */
@Service(Service.Level.APP)
class LinkApproval : Disposable {
  private val lock = Any()
  private val created = ArrayList<Notification>()
  private var question: Notification? = null
  private var disposed = false
  private val lastSeen = ConcurrentHashMap<String, Long>()

  /** When the question was last shown or answered "Not now" (epoch ms of [clock]); 0 when never. Guarded by [lock]. */
  private var lastAsked = 0L

  /** The time of [askWhenNeeded]'s rate limit; only a test moves it. */
  @Volatile
  @set:TestOnly
  var clock: () -> Long = System::currentTimeMillis

  /** Whether the user allowed the link. */
  val allowed: Boolean get() = records().linkAllowed == true

  /** The sessions that linked in this IDE session, with when each was last seen (epoch ms). For part 2's tool window. */
  val sessions: Map<String, Long> get() = HashMap(lastSeen)

  fun allow() {
    records().linkAllowed = true
    expireQuestion()
  }

  /** "Not now": back to never asked, so the next start asks again, and so does a request after [ASK_AGAIN_AFTER_MS]. */
  fun deny() {
    records().linkAllowed = null
    synchronized(lock) { lastAsked = clock() }
    expireQuestion()
  }

  /** Asks the question, only while the user has not answered (`null`) and the question is not showing already. */
  fun askOnce() {
    if (records().linkAllowed != null) return
    val notification = NotificationGroupManager.getInstance().getNotificationGroup(QUESTION_GROUP_ID)
      .createNotification(QUESTION_TITLE, QUESTION, NotificationType.INFORMATION)
    notification.addAction(NotificationAction.createSimpleExpiring(ALLOW) { allow() })
    notification.addAction(NotificationAction.createSimpleExpiring(NOT_NOW) { deny() })
    synchronized(lock) {
      if (disposed || question?.isExpired == false) return
      question = notification
      lastAsked = clock()
      show(notification)
    }
  }

  /**
   * An authenticated request came while the link is not allowed: asks again ([askOnce]) unless the user switched the link off,
   * the question is showing, or it was shown or answered "Not now" less than [ASK_AGAIN_AFTER_MS] ago. Never throws (it runs on a
   * link thread, in the middle of an answer).
   */
  fun askWhenNeeded() {
    try {
      if (records().linkAllowed != null) return
      synchronized(lock) {
        if (lastAsked != 0L && clock() - lastAsked < ASK_AGAIN_AFTER_MS) return
      }
      askOnce()
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ProcessCanceledException) throw e
      LOG.warn("cannot ask about the link", e)
    }
  }

  /** Remembers that [session] made a request now; shows "Claude Code session linked" the first time a session is seen. */
  fun noteSession(session: String) {
    val now = System.currentTimeMillis()
    val first = lastSeen.put(session, now) == null
    if (lastSeen.size > MAX_SESSIONS) lastSeen.entries.minByOrNull { it.value }?.let { lastSeen.remove(it.key, it.value) }
    if (!first) return
    val shown = StringUtil.escapeXmlEntities(StringUtil.shortenTextWithEllipsis(session, 40, 0))
    val notification = NotificationGroupManager.getInstance().getNotificationGroup(SESSION_GROUP_ID)
      .createNotification("$SESSION_LINKED ($shown)", NotificationType.INFORMATION)
    synchronized(lock) {
      if (disposed) return
      show(notification)
    }
  }

  override fun dispose() {
    val all = synchronized(lock) {
      disposed = true
      question = null
      created.toList().also { created.clear() }
    }
    all.forEach(Notification::expire)
  }

  /** Under [lock]. */
  private fun show(notification: Notification) {
    created.removeAll { it.isExpired }
    created += notification
    notification.notify(null)
  }

  private fun expireQuestion() {
    val shown = synchronized(lock) { question.also { question = null } }
    shown?.expire()
  }

  private fun records(): RecordStore = service<RecordStore>()

  companion object {
    /** A sticky group: the question stays until it is answered. Declared in `Monet.backend.xml`. */
    const val QUESTION_GROUP_ID: String = "Monet link"
    const val SESSION_GROUP_ID: String = "Monet"
    const val QUESTION_TITLE: String = "Claude Code"
    const val QUESTION: String = "Allow Claude Code to create customizations in this IDE? Code that Claude writes will run inside the IDE."
    const val ALLOW: String = "Allow"
    const val NOT_NOW: String = "Not now"
    const val SESSION_LINKED: String = "Claude Code session linked"
    private const val MAX_SESSIONS = 1_000

    /** How long after the question was shown (or "Not now") a request may ask it again: 10 minutes. */
    const val ASK_AGAIN_AFTER_MS: Long = 10 * 60 * 1000L

    fun getInstance(): LinkApproval = service()
  }
}
