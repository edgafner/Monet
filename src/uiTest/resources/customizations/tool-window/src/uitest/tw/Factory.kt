package uitest.tw

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import javax.swing.JLabel

/** A plain Swing tool window: the case of spike finding 2 (a visible tool window keeps the old build's loader). */
class Factory : ToolWindowFactory, DumbAware {
  override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
    val content = ContentFactory.getInstance().createContent(JLabel("Monet UI test tool window, ${Marker.text()}"), "", false)
    toolWindow.contentManager.addContent(content)
  }
}

/** Which build runs: the tests change the text and read it back through the test bridge. */
object Marker {
  @JvmStatic
  fun text(): String = "v1"
}
