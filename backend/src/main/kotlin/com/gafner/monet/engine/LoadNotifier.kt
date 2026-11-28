package com.gafner.monet.engine

import com.gafner.monet.store.CustomizationId
import com.intellij.ide.actions.RevealFileAction
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.text.StringUtil
import java.nio.file.Path

/**
 * The balloon after Claude loaded a customization: "Claude loaded '<name>' (<kinds>)", naming what runs on its own, with
 * **Show code** (opens the applied snapshot's folder) and **Disable**. Group `Monet` (declared in `Monet.backend.xml`).
 *
 * Every notification it created is expired when it is disposed (its owner is the engine service): a notification left showing
 * would hold our actions, and so our class loader, after our plugin is unloaded.
 *
 * @param disable submits a Disable of the customization (the engine's queue)
 * @param snapshotOf the folder of the customization's applied snapshot, or null when there is none any more
 */
class LoadNotifier(
  private val disable: (CustomizationId) -> Unit,
  private val snapshotOf: (CustomizationId) -> Path?,
) : Disposable {
  private val lock = Any()
  private val created = ArrayList<Notification>()
  private var disposed = false

  fun loaded(id: CustomizationId, report: Report) {
    val notification = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID)
      .createNotification(text(id, report), NotificationType.INFORMATION)
    notification.addAction(NotificationAction.createSimple(SHOW_CODE) { snapshotOf(id)?.let { RevealFileAction.openDirectory(it) } })
    notification.addAction(NotificationAction.createSimpleExpiring(DISABLE) { disable(id) })
    // Shown under the lock: a dispose either comes first (nothing is shown) or finds it in the list and expires it.
    synchronized(lock) {
      if (disposed) return
      created.removeAll { it.isExpired }
      created += notification
      notification.notify(null)
    }
  }

  override fun dispose() {
    val all = synchronized(lock) {
      disposed = true
      created.toList().also { created.clear() }
    }
    all.forEach(Notification::expire)
  }

  companion object {
    const val GROUP_ID: String = "Monet"
    const val SHOW_CODE: String = "Show code"
    const val DISABLE: String = "Disable"

    /** The balloon's HTML text. */
    fun text(id: CustomizationId, report: Report): String {
      val name = report.name ?: id.value
      val kinds = report.contributions.map { it.kind }.distinct()
      val own = report.contributions.filter { it.runsOnItsOwn }
      return buildString {
        append("Claude loaded '").append(StringUtil.escapeXmlEntities(name)).append("'")
        if (kinds.isNotEmpty()) append(" (").append(StringUtil.escapeXmlEntities(kinds.joinToString())).append(")")
        if (own.isNotEmpty()) {
          append("<br>Runs on its own: ").append(StringUtil.escapeXmlEntities(own.joinToString { "${it.kind} ${it.name}" }))
        }
      }
    }
  }
}
