package uitest.ctw

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import org.jetbrains.jewel.bridge.addComposeTab
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.Text

/** A Compose/Jewel tool window with state, as the spike's. */
class Factory : ToolWindowFactory, DumbAware {
  override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
    toolWindow.addComposeTab("UI test") { Content() }
  }
}

@Composable
fun Content() {
  var clicks by remember { mutableStateOf(0) }
  Column {
    Text("Monet UI test Compose tool window, ${Marker.text()}")
    DefaultButton(onClick = { clicks++ }) { Text("Clicked $clicks times") }
  }
}

/** Which build runs: the tests change the text and read it back through the test bridge. */
object Marker {
  @JvmStatic
  fun text(): String = "v1"
}
