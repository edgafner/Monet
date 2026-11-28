package uitest.tl

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent

/** An action that does nothing: something for the build to register. */
class Say : AnAction() {
  override fun actionPerformed(e: AnActionEvent) {}
}

/** Which build runs: the test changes the text and reads it back through the test bridge. */
object Marker {
  @JvmStatic
  fun text(): String = "v1"
}
