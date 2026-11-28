package uitest.sw

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory

/** A text widget in the status bar: a second, non-tool-window customization. */
class Factory : StatusBarWidgetFactory {
  override fun getId(): String = ID

  override fun getDisplayName(): String = "Monet UI test status"

  override fun createWidget(project: Project): StatusBarWidget = Widget()
}

private class Widget : StatusBarWidget, StatusBarWidget.TextPresentation {
  override fun ID(): String = ID

  override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

  override fun getText(): String = "Monet UI test ${Marker.text()}"

  override fun getAlignment(): Float = 0f

  override fun getTooltipText(): String = "Monet UI test status widget"
}

private const val ID = "monet.uitest.status"

/** Which build runs: the tests change the text and read it back through the test bridge. */
object Marker {
  @JvmStatic
  fun text(): String = "v1"
}
