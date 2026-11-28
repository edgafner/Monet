package com.gafner.monet.testbridge

import com.gafner.monet.engine.CustomizationEngine
import com.gafner.monet.engine.JobId
import com.gafner.monet.engine.JobState
import com.gafner.monet.engine.Report
import com.gafner.monet.gateway.Platform263Gateway
import com.gafner.monet.link.LinkServer
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.MonetPathsService
import com.gafner.monet.store.RecordStore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.ToolWindowManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.awt.Component
import java.awt.Container
import java.awt.Dialog
import java.awt.Window
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.time.Duration.Companion.milliseconds

/**
 * What the IDE Starter tests (tier b, `src/uiTest`) call inside the launched IDE through a Driver stub. Every method refuses
 * ([IllegalStateException]) unless the IDE runs with `-Dmonet.testBridge=true`, which only `MonetStarterSupport` sets.
 *
 * Driver passes only `String`, `Long`, `Int` and `Boolean` both ways: no value classes, no `Duration`, nothing `suspend`.
 * Waiting methods block the Driver's calling thread (never the EDT). Reports come back as the engine's JSON (`Report`, the wire
 * names of `connector/contract/`); [rowInfo] as `key=value` lines.
 *
 * Holds nothing: a light service with no scope and no state, so it never keeps our plugin's unload from finishing.
 */
@Service(Service.Level.APP)
class MonetTestBridge {
  /** Applies [id] and waits up to [maxMs] for the job; the report's JSON, or `{"outcome":"WAIT_TIMED_OUT",…}`. */
  fun applyAndWait(id: String, maxMs: Long): String {
    guard()
    val engine = CustomizationEngine.getInstance()
    return await(engine.submitApply(idOf(id)), maxMs)
  }

  /**
   * Copies the fixture folder [fixtureDir] (a `plugin.xml` and `src/`) to the source folder of [id] under `~/.monet/customizations`
   * of the IDE's `user.home`, with Monet's folder and file modes. Returns that folder.
   */
  fun createFromFixture(id: String, fixtureDir: String): String {
    guard()
    val from = Path.of(fixtureDir)
    check(from.isDirectory()) { "no fixture folder $fixtureDir" }
    val paths = service<MonetPathsService>().paths
    paths.ensureSecureDir(paths.customizations)
    val to = paths.customizations.resolve(idOf(id).value)
    check(!Files.exists(to, LinkOption.NOFOLLOW_LINKS)) { "$to exists already" }
    Files.walk(from).use { files ->
      for (file in files.sorted().toList()) {
        val target = to.resolve(from.relativize(file).toString())
        when {
          file.isDirectory() -> paths.ensureSecureDir(target)
          file.isRegularFile() -> paths.createSecureFile(target, Files.readAllBytes(file))
        }
      }
    }
    return to.toString()
  }

  /** Disables [id] and waits up to 120 s; the report's JSON. */
  fun disable(id: String): String {
    guard()
    return await(CustomizationEngine.getInstance().submitDisable(idOf(id)), JOB_WAIT_MS)
  }

  /** Removes [id] from this IDE (not "everywhere") and waits up to 120 s; the report's JSON. */
  fun remove(id: String): String {
    guard()
    return await(CustomizationEngine.getInstance().submitRemove(idOf(id), everywhere = false), JOB_WAIT_MS)
  }

  /** The note of the record of [id] ("old version still in memory; …" after a failed freed check), or "" when it has none. */
  fun noteOf(id: String): String {
    guard()
    return service<RecordStore>().get(idOf(id))?.note.orEmpty()
  }

  /**
   * The row of [id] as `customization_list` shows it, plus its record, as `key=value` lines (newlines in values as `\n`): `state`,
   * `changedSinceApply`, `note`, `reportOutcome`, `reportMessage`, `reportNote` (the last job's report, else this session's
   * startup check's; empty while there is neither), `wanted`, `appliedHash`, `builtForBranch`, `lastLoadedAt`, `reconcileState`.
   */
  fun rowInfo(id: String): String {
    guard()
    val cid = idOf(id)
    val row = CustomizationEngine.getInstance().list().firstOrNull { it.id == cid.value }
    val record = service<RecordStore>().get(cid)
    val values = linkedMapOf(
      "state" to row?.state,
      "changedSinceApply" to row?.changedSinceApply?.toString(),
      "note" to row?.note,
      "reportOutcome" to row?.lastReport?.outcome?.name,
      "reportMessage" to row?.lastReport?.message,
      "reportNote" to row?.lastReport?.note,
      "wanted" to record?.wanted?.toString(),
      "appliedHash" to record?.appliedHash,
      "builtForBranch" to record?.builtForBranch,
      "lastLoadedAt" to record?.lastLoadedAt?.toString(),
      "reconcileState" to record?.reconcileState,
    )
    return values.entries.joinToString("\n") { (k, v) -> "$k=${v.orEmpty().replace("\n", "\\n")}" }
  }

  /** The plugin id of [id]: `com.gafner.monet.c.` + hash12. */
  fun pluginIdOf(id: String): String {
    guard()
    return idOf(id).pluginId
  }

  /**
   * Calls the static no-argument method [method] of [className] in the loaded build of customization [id] and returns its result
   * as text: which build runs. Fails when it is not loaded.
   */
  fun callStatic(id: String, className: String, method: String): String {
    guard()
    val pluginId = idOf(id).pluginId
    // Through the gateway, the one place that reads the IDE's plugin set (stateless reads); no platform lookup here.
    val loader = checkNotNull(Platform263Gateway().classLoaderOf(pluginId)) { "$pluginId is not loaded" }
    return Class.forName(className, true, loader).getMethod(method).invoke(null).toString()
  }

  /** Holds every apply after its compile, before it is stored or swapped (`CustomizationEngine.holdSwapsForTests`). */
  fun holdSwaps() {
    guard()
    CustomizationEngine.getInstance().holdSwapsForTests()
  }

  /** Lets the held applies go on. */
  fun releaseSwaps() {
    guard()
    CustomizationEngine.getInstance().releaseSwapsForTests()
  }

  /** The link's port, or 0 when it is not running. */
  fun linkPort(): Int {
    guard()
    return LinkServer.getInstanceIfCreated()?.port ?: 0
  }

  /** This IDE's run file, `<private folder>/run/ide-<pid>.json` (it exists only while the link runs). */
  fun runFilePath(): String {
    guard()
    return service<MonetPathsService>().paths.run.resolve("ide-${ProcessHandle.current().pid()}.json").toString()
  }

  /** This IDE's process id. */
  fun processId(): Long {
    guard()
    return ProcessHandle.current().pid()
  }

  /** The IDE's `idea.log`. */
  fun logPath(): String {
    guard()
    return PathManager.getLogDir().resolve("idea.log").toString()
  }

  /** Task 23's negative control: switches hide-before-unload off ([skip]) or on again (Task 16). */
  fun setSkipHideBeforeUnload(skip: Boolean) {
    guard()
    CustomizationEngine.getInstance().setSkipHideForTests(skip)
  }

  /** Shows the tool window [toolWindowId] in the first open project; false when that project has no such tool window. */
  fun showToolWindow(toolWindowId: String): Boolean {
    guard()
    return onEdt {
      val window = project()?.let { ToolWindowManager.getInstance(it).getToolWindow(toolWindowId) } ?: return@onEdt false
      window.show()
      true
    }
  }

  /** Whether the tool window [toolWindowId] of the first open project is visible. */
  fun toolWindowVisible(toolWindowId: String): Boolean {
    guard()
    return onEdt { project()?.let { ToolWindowManager.getInstance(it).getToolWindow(toolWindowId)?.isVisible } == true }
  }

  /**
   * Opens Settings for the first open project with the configurable [configurableId] selected (`""`: its default page), through
   * `invokeLater`, without waiting: a modal dialog would block the caller.
   */
  fun openSettingsLater(configurableId: String) {
    guard()
    val project = project()
    ApplicationManager.getApplication().invokeLater({
      val settings = ShowSettingsUtil.getInstance()
      val p = project ?: return@invokeLater
      if (configurableId.isEmpty()) settings.showSettingsDialog(p, null as Configurable?)
      else settings.showSettingsDialog(p, { (it as? SearchableConfigurable)?.id == configurableId }, null)
    }, ModalityState.nonModal())
  }

  /** The titles of the showing modal dialogs, one per line. */
  fun modalDialogTitles(): String {
    guard()
    return onEdt { modalDialogs().joinToString("\n") { it.title.orEmpty() } }
  }

  /** The titles of every showing dialog, modal or not (263 opens Settings in a non-modal window by default), one per line. */
  fun dialogTitles(): String {
    guard()
    return onEdt { Window.getWindows().filterIsInstance<Dialog>().filter { it.isShowing }.joinToString("\n") { it.title.orEmpty() } }
  }

  /** Whether a showing window shows the Plugins settings page (a showing component of the platform's `newui` plugins UI). */
  fun pluginsPageShowing(): Boolean {
    guard()
    return onEdt {
      Window.getWindows().any { w ->
        w.isShowing && generateSequence(listOf<Component>(w)) { level -> level.flatMap { (it as? Container)?.components?.toList().orEmpty() }.takeIf { it.isNotEmpty() } }
          .take(64).flatten().any { it.isShowing && it.javaClass.name.startsWith("com.intellij.ide.plugins.newui.") }
      }
    }
  }

  /** Closes every showing modal dialog that is a `DialogWrapper`, with the cancel code; returns how many. */
  fun closeModalDialogs(): Int {
    guard()
    return onEdt {
      var closed = 0
      for (window in modalDialogs()) {
        val wrapper = DialogWrapper.findInstance(window) ?: continue
        wrapper.close(DialogWrapper.CANCEL_EXIT_CODE)
        closed++
      }
      closed
    }
  }

  private fun await(job: JobId, maxMs: Long): String {
    val state = runBlocking { CustomizationEngine.getInstance().await(job, maxMs.milliseconds) }
    return when (state) {
      is JobState.Done -> JSON.encodeToString(Report.serializer(), state.report)
      else -> """{"outcome":"WAIT_TIMED_OUT","id":"","message":"job $job is still ${if (state is JobState.Running) "running" else "queued"} after $maxMs ms"}"""
    }
  }

  private fun modalDialogs(): List<Dialog> = Window.getWindows().filterIsInstance<Dialog>().filter { it.isShowing && it.isModal }

  private fun project(): Project? = ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed }

  private fun <T> onEdt(block: () -> T): T {
    var result: Result<T>? = null
    ApplicationManager.getApplication().invokeAndWait({ result = runCatching(block) }, ModalityState.any())
    return result!!.getOrThrow()
  }

  private fun idOf(raw: String): CustomizationId = requireNotNull(CustomizationId.parse(raw)) { "not a customization id: '$raw'" }

  private fun guard() {
    check(System.getProperty(PROPERTY) == "true") { "the Monet test bridge needs -D$PROPERTY=true" }
  }

  private companion object {
    const val PROPERTY = "monet.testBridge"
    const val JOB_WAIT_MS = 120_000L
    val JSON = Json { encodeDefaults = true }
  }
}
