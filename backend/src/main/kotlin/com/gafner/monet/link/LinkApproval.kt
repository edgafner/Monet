package com.gafner.monet.link

import com.gafner.monet.store.RecordStore
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.util.text.StringUtil
import java.util.concurrent.ConcurrentHashMap

/**
 * The user's say on the link (spec §8.3), stored in [RecordStore.linkAllowed]: `true` allowed, `null` never asked or "Not now"
 * (serve `/v1/state` only, ask again at the next start), `false` switched off (set only by part 2's tool window).
 *
 * The question is a notification with **Allow** / **Not now**, never a dialog. Every notification created here is expired when
 * this is disposed (its owner is the service; our plugin's unload must not leave our actions showing).
 */
@Service(Service.Level.APP)
class LinkApproval : Disposable {
  private val lock = Any()
  private val created = ArrayList<Notification>()
  private var question: Notification? = null
  private var disposed = false
  private val lastSeen = ConcurrentHashMap<String, Long>()

  /** Whether the user allowed the link. */
  val allowed: Boolean get() = records().linkAllowed == true

  /** The sessions that linked in this IDE session, with when each was last seen (epoch ms). For part 2's tool window. */
  val sessions: Map<String, Long> get() = HashMap(lastSeen)

  fun allow() {
    records().linkAllowed = true
    expireQuestion()
  }

  /** "Not now": back to never asked, so the next start asks again. */
  fun deny() {
    records().linkAllowed = null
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
      show(notification)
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

    fun getInstance(): LinkApproval = service()
  }
}
