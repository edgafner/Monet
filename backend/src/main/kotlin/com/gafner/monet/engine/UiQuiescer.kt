package com.gafner.monet.engine

import kotlin.time.Duration

/** What [UiQuiescer.waitForQuiet] found. */
sealed interface QuietResult {
  /** No modal dialog is open: the swap may use the UI thread. */
  data object Quiet : QuietResult

  /** A dialog titled [title] is still open after the wait, or the Plugins settings page is open (then at once). */
  data class Blocked(val title: String) : QuietResult
}

/**
 * What [UiQuiescer.hideAndClose] took away, so [UiQuiescer.restore] can put it back.
 *
 * @property visibleToolWindows project path to the ids of the tool windows that were visible
 * @property openFiles project path to the URLs of the files whose editor tabs were closed
 */
class RestoreToken(val visibleToolWindows: Map<String, List<String>>, val openFiles: Map<String, List<String>>)

/**
 * The UI side of a swap (spec 6.3 steps 4 to 6). The platform implementation is `PlatformUiQuiescer` (Task 16), the only file
 * outside `gateway/` that may use `@Internal` platform calls.
 */
interface UiQuiescer {
  /** Closes every window whose classes [pluginId] loaded, including ones our checking tools opened for it. */
  suspend fun closeOwnedWindows(pluginId: String)

  /**
   * Waits up to [max] for the IDE to have no modal dialog open. [QuietResult.Blocked] with the dialog's title after [max], and
   * at once when the Plugins settings page is open.
   */
  suspend fun waitForQuiet(max: Duration): QuietResult

  /** Hides the tool windows [toolWindowIds] of [pluginId] in every open project and closes the editor tabs it provides. */
  suspend fun hideAndClose(pluginId: String, toolWindowIds: List<String>): RestoreToken

  /** Shows again what [hideAndClose] hid and reopens the files it closed (those that still exist). */
  suspend fun restore(token: RestoreToken)

  /** Called after every uninstall of a customization (the pipeline's, disable's, remove's): Compose housekeeping (Task 16). */
  suspend fun afterUninstall(pluginId: String)
}
