package com.gafner.monet.engine

import com.gafner.monet.gateway.PlatformGateway
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.plugins.PluginManagerConfigurable
import com.intellij.ide.plugins.PluginModuleId
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.options.newEditor.SettingsEditor
import com.intellij.openapi.options.newEditor.SettingsNonModalDialog
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.actionSystem.AnActionHolder
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.ui.popup.util.PopupUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.popup.AbstractPopup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.Component
import java.awt.Container
import java.awt.Dialog
import java.awt.Frame
import java.awt.Window
import javax.swing.JList
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandleProxies
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val LOG = logger<PlatformUiQuiescer>()

/**
 * [UiQuiescer] for the running IDE (spec 6.3 steps 4 to 6). With `gateway/`, the only code allowed to use `@Internal` platform
 * calls (`LaterInvocator`'s modality, the settings dialog's selected page, the plugin set's modules for Compose).
 *
 * It also owns the two pieces of Compose housekeeping the engine needs (findings §18.21), because both touch the platform's
 * Compose class loader:
 * - [warmUpCompose], once when the engine starts: initializes `androidx.compose.ui.Actuals_skikoKt` (and Compose's `Snapshot`)
 *   on a fresh thread whose stack holds only JDK frames ([initializeActualsOffStack]). Its class initializer keeps a static
 *   `CancellationException`, whose stack trace pins every class on the stack that first touched it: a customization's (it could
 *   then never be unloaded), or ours (then Monet could not be).
 * - [afterUninstall], after every uninstall of a customization: `Snapshot.sendApplyNotifications()` on the EDT, so global
 *   snapshot writes left by a closed Compose scene of the old build do not keep its class loader.
 */
class PlatformUiQuiescer(private val gw: PlatformGateway) : UiQuiescer {
  /**
   * Task 23's negative control: when true, [hideAndClose] hides and closes nothing and returns an empty token. Set only through
   * `CustomizationEngine.setSkipHideForTests`, which refuses unless `monet.testBridge` is `true`.
   */
  @Volatile
  var skipHideForTests: Boolean = false

  /** Whether [warmUpCompose] has initialized Compose's statics off our stack (also true when they were initialized already). */
  @Volatile
  var composeWarmedUp: Boolean = false
    private set

  /**
   * Closes the windows the customization owns ([isOwnedBy]): never a window of the IDE's that only hosts one of its components
   * (a Settings dialog showing its settings page). Those are left for [waitForQuiet] to block on, so the user's unapplied edits
   * there are never thrown away (spec 6.3 step 4).
   */
  override suspend fun closeOwnedWindows(pluginId: String) {
    val loader = gw.classLoaderOf(pluginId) ?: return
    onEdtInAnyModality {
      for (window in Window.getWindows()) {
        if (!window.isDisplayable) continue
        val dialog = DialogWrapper.findInstance(window)
        val popup = PopupUtil.getPopupFor(window)
        if (!isOwnedBy(window.javaClass, dialog?.javaClass, popup?.let(::popupContentOf), loader, popup?.let(::popupModelOf).orEmpty())) continue
        LOG.info("closing a window of $pluginId: ${window.javaClass.name}")
        when {
          dialog != null -> dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
          popup != null -> popup.cancel()
          else -> window.dispose()
        }
      }
    }
  }

  /**
   * Polls every 100 ms: the Plugins settings page blocks at once; a modal state blocks until it ends or [max] has passed. The
   * modal probe (confirmed in 263, findings §18.22) runs on the EDT in any modality: `ModalityState.current()` there is
   * `LaterInvocator.getCurrentModalityState()`, which is not `nonModal()` while any modal entity is entered, with or without a
   * window (headless light tests enter one directly).
   */
  override suspend fun waitForQuiet(max: Duration): QuietResult {
    val deadline = TimeSource.Monotonic.markNow() + max
    while (true) {
      val probe = onEdtInAnyModality { Probe(pluginsPageTitle(), ModalityState.current() != ModalityState.nonModal(), modalDialogTitle()) }
      probe.pluginsPage?.let { return QuietResult.Blocked(it) }
      if (!probe.modal) return QuietResult.Quiet
      if (deadline.hasPassedNow()) return QuietResult.Blocked(probe.dialogTitle ?: A_DIALOG)
      delay(minOf(POLL, -deadline.elapsedNow()).coerceAtLeast(1.milliseconds))
    }
  }

  override suspend fun hideAndClose(pluginId: String, toolWindowIds: List<String>): RestoreToken {
    if (skipHideForTests) {
      LOG.warn("hide-before-unload is switched off for a test: nothing of $pluginId is hidden or closed")
      return RestoreToken(emptyMap(), emptyMap())
    }
    val loader = gw.classLoaderOf(pluginId)
    val ids = toolWindowIds.distinct()
    return onEdtInAnyModality {
      val visible = LinkedHashMap<String, List<String>>()
      val files = LinkedHashMap<String, List<String>>()
      for (project in openProjects()) {
        val key = keyOf(project)
        val manager = ToolWindowManager.getInstance(project)
        val shown = ids.filter { manager.getToolWindow(it)?.isVisible == true }
        for (id in shown) manager.getToolWindow(id)?.hide()
        if (shown.isNotEmpty()) visible[key] = shown
        if (loader != null) {
          val editors = FileEditorManager.getInstance(project)
          val owned = editors.openFiles.filter { providedBy(project, it, loader) }
          for (file in owned) editors.closeFile(file)
          if (owned.isNotEmpty()) files[key] = owned.map { it.url }
        }
      }
      RestoreToken(visible, files)
    }
  }

  /**
   * Shows the tool windows again (waiting up to 2 s for each to be registered: the new build registers its tool windows as the
   * plugin loads) and reopens the files that still exist. A project that was closed meanwhile is skipped.
   */
  override suspend fun restore(token: RestoreToken) {
    for (project in openProjects()) {
      val key = keyOf(project)
      for (id in token.visibleToolWindows[key].orEmpty()) {
        val deadline = TimeSource.Monotonic.markNow() + TOOL_WINDOW_WAIT
        while (onEdtInAnyModality { ToolWindowManager.getInstance(project).getToolWindow(id) } == null && !deadline.hasPassedNow()) {
          delay(50.milliseconds)
        }
        onEdtInAnyModality { ToolWindowManager.getInstance(project).getToolWindow(id)?.show() }
      }
      val urls = token.openFiles[key].orEmpty()
      if (urls.isNotEmpty()) {
        onEdtInAnyModality {
          val editors = FileEditorManagerEx.getInstanceEx(project)
          for (url in urls) VirtualFileManager.getInstance().findFileByUrl(url)?.takeIf { it.isValid }?.let { editors.requestOpenFile(it) }
        }
      }
    }
  }

  /** `Snapshot.sendApplyNotifications()` on the EDT when Compose is available; a no-op when nothing is pending (findings §18.21). */
  override suspend fun afterUninstall(pluginId: String) {
    // Without the warm-up, reading Snapshot here could run Compose's class initializers from our stack (class comment).
    if (!composeWarmedUp || !gw.composeEnabled()) return
    val snapshot = composeClass(SNAPSHOT, RUNTIME_MODULE) ?: return
    onEdtInAnyModality {
      try {
        val companion = snapshot.getField("Companion").get(null)
        companion.javaClass.getMethod("sendApplyNotifications").invoke(companion)
      }
      catch (e: ReflectiveOperationException) {
        LOG.warn("Compose's sendApplyNotifications failed after uninstalling $pluginId", e)
      }
      catch (e: LinkageError) {
        LOG.warn("Compose's sendApplyNotifications failed after uninstalling $pluginId", e)
      }
    }
  }

  /**
   * Initializes Compose's statics once, off our stack (class comment). Does nothing when Compose is not available. Never throws
   * (but for cancellation): a failure only means a Compose customization's class loader may stay in memory after its unload.
   */
  suspend fun warmUpCompose() {
    if (composeWarmedUp || !gw.composeEnabled()) return
    withContext(Dispatchers.IO) {
      val actuals = composeClass(ACTUALS, FOUNDATION_MODULE)
      if (actuals == null) {
        LOG.info("Compose is enabled, but $ACTUALS was not found: nothing to warm up")
        return@withContext
      }
      try {
        initializeActualsOffStack(actuals)
        composeClass(SNAPSHOT, RUNTIME_MODULE)?.let(::initializeSnapshotOffStack)
        composeWarmedUp = true
      }
      catch (e: ReflectiveOperationException) {
        LOG.warn("cannot initialize Compose's statics off the stack", e)
      }
      catch (e: ExecutionException) {
        LOG.warn("initializing Compose's statics failed", e)
      }
      catch (e: TimeoutException) {
        LOG.warn("initializing Compose's statics took longer than $WARM_UP_LIMIT", e)
      }
    }
  }

  // ---- windows ----

  private class Probe(val pluginsPage: String?, val modal: Boolean, val dialogTitle: String?)

  /** The title of a showing window that shows the Plugins settings page, or null (approach recorded in findings §18.22). */
  private fun pluginsPageTitle(): String? {
    for (window in Window.getWindows()) {
      if (!window.isShowing) continue
      val settingsWindow = window is Dialog || SettingsNonModalDialog.isSettingsWindow(window)
      if (!settingsWindow) continue
      var found = false
      walk(window) { c ->
        val onPluginsPage = (c is SettingsEditor && c.isShowing && c.selectedConfigurableId == PluginManagerConfigurable.ID) ||
                            (c.isShowing && c.javaClass.name.startsWith(PLUGINS_UI_PACKAGE))
        if (onPluginsPage) found = true
        !found
      }
      if (found) return titleOf(window)?.let { "$it, the Plugins page" } ?: "the Plugins settings page"
    }
    return null
  }

  private fun modalDialogTitle(): String? =
    Window.getWindows().filter { it.isShowing && it is Dialog && it.isModal }.firstNotNullOfOrNull { titleOf(it) }

  private fun titleOf(window: Window): String? =
    when (window) {
      is Dialog -> window.title
      is Frame -> window.title
      else -> null
    }?.takeIf { it.isNotBlank() }

  /** The component a popup was built with (not the platform's wrapper around it), else its content. */
  private fun popupContentOf(popup: JBPopup): Component = (popup as? AbstractPopup)?.component ?: popup.content

  /** What a list popup shows: its step and the step's first values (an action popup's values hold its actions). */
  private fun popupModelOf(popup: JBPopup): List<Any?> {
    val step = (popup as? ListPopup)?.listStep ?: return emptyList()
    return listOf<Any?>(step) + step.values.take(MODEL_LIMIT)
  }

  /** Visits [root] and its components depth first, at most [WALK_LIMIT] of them, while [visit] returns true. */
  private fun walk(root: Component, visit: (Component) -> Boolean) {
    val stack = ArrayDeque<Component>()
    stack.addLast(root)
    var seen = 0
    while (stack.isNotEmpty() && seen++ < WALK_LIMIT) {
      val c = stack.removeLast()
      if (!visit(c)) return
      if (c is Container) c.components.forEach(stack::addLast)
    }
  }

  private fun providedBy(project: Project, file: VirtualFile, loader: ClassLoader): Boolean {
    val pair = FileEditorManagerEx.getInstanceEx(project).getEditorsWithProviders(file)
    val editors = pair.first
    val providers = pair.second
    return editors.any { it.javaClass.classLoader === loader } || providers.any { it.javaClass.classLoader === loader }
  }

  private fun openProjects(): List<Project> = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }

  /** A project's key in a [RestoreToken]: its base path, else its name. */
  private fun keyOf(project: Project): String = project.basePath ?: project.name

  private suspend fun <T> onEdtInAnyModality(block: () -> T): T =
    withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { block() }

  // ---- Compose ----

  /**
   * [name] through the platform's Compose class loader, without initializing it: the loader of [module] (a content module of
   * the Compose plugin), else the Compose plugin's, else the core's. Null when none of them has it.
   */
  private fun composeClass(name: String, module: String): Class<*>? {
    val loaders = listOfNotNull(
      PluginManagerCore.getPluginSet().findEnabledModule(PluginModuleId.getId(module, PluginModuleId.JETBRAINS_NAMESPACE))?.pluginClassLoader,
      PluginManagerCore.getPlugin(PluginId.getId(COMPOSE_PLUGIN_ID))?.pluginClassLoader,
      PluginManagerCore::class.java.classLoader,
    ).distinct()
    for (loader in loaders) {
      try {
        return Class.forName(name, false, loader)
      }
      catch (_: ClassNotFoundException) {
        // Try the next one.
      }
      catch (_: LinkageError) {
        // Try the next one.
      }
    }
    return null
  }

  companion object {
    const val ACTUALS: String = "androidx.compose.ui.Actuals_skikoKt"
    const val SNAPSHOT: String = "androidx.compose.runtime.snapshots.Snapshot"
    private const val FOUNDATION_MODULE = "intellij.libraries.compose.foundation.desktop"
    private const val RUNTIME_MODULE = "intellij.libraries.compose.runtime.desktop"
    private const val COMPOSE_PLUGIN_ID = "com.intellij.modules.compose"
    private const val PLUGINS_UI_PACKAGE = "com.intellij.ide.plugins.newui."
    private const val A_DIALOG = "a dialog"
    private const val WALK_LIMIT = 5_000
    /** Values of a popup's list looked at, at most. */
    private const val MODEL_LIMIT = 500
    private val POLL = 100.milliseconds
    private val TOOL_WINDOW_WAIT = 2.seconds
    private val WARM_UP_LIMIT = 10.seconds

    /**
     * Whether a window belongs to the customization whose classes [loader] defined.
     *
     * - Any window, a dialog included: its own class ([windowClass]) or its dialog wrapper's ([dialogWrapperClass]) is the
     *   customization's. Nothing deeper counts for a dialog: an IDE dialog that only hosts a customization's component (the
     *   Settings dialog showing its settings page) is the IDE's, and Apply must never cancel it (the user's edits there).
     * - A popup (a `JBPopup`, also one the platform's popup builders made): also when its content component ([popupContent]),
     *   any component inside it, or what its list shows ([popupModel]: the step, its values, a `JList`'s model and items, the
     *   action of an action item) is the customization's. A popup is short-lived and has no edits to lose, and one the platform
     *   built around a customization's list or actions would otherwise keep the old build's classes after its unload.
     */
    fun isOwnedBy(
      windowClass: Class<*>,
      dialogWrapperClass: Class<*>?,
      popupContent: Component?,
      loader: ClassLoader,
      popupModel: List<Any?> = emptyList(),
    ): Boolean {
      if (windowClass.classLoader === loader || dialogWrapperClass?.classLoader === loader) return true
      if (popupModel.any { definedBy(it, loader) }) return true
      val content = popupContent ?: return false
      var owned = false
      walkTree(content) { c ->
        owned = c.javaClass.classLoader === loader || (c is JList<*> && listOwnedBy(c, loader))
        !owned
      }
      return owned
    }

    /** [value]'s class, or the class of the action it holds, is the customization's. */
    private fun definedBy(value: Any?, loader: ClassLoader): Boolean =
      value != null && (value.javaClass.classLoader === loader || (value as? AnActionHolder)?.action?.javaClass?.classLoader === loader)

    private fun listOwnedBy(list: JList<*>, loader: ClassLoader): Boolean {
      val model = list.model
      if (model.javaClass.classLoader === loader) return true
      return (0 until minOf(model.size, MODEL_LIMIT)).any { definedBy(model.getElementAt(it), loader) }
    }

    /** Visits [root] and its components depth first, at most [WALK_LIMIT] of them, while [visit] returns true. */
    private fun walkTree(root: Component, visit: (Component) -> Boolean) {
      val stack = ArrayDeque<Component>()
      stack.addLast(root)
      var seen = 0
      while (stack.isNotEmpty() && seen++ < WALK_LIMIT) {
        val c = stack.removeLast()
        if (!visit(c)) return
        if (c is Container) c.components.forEach(stack::addLast)
      }
    }

    /**
     * Initializes [actuals] (`androidx.compose.ui.Actuals_skikoKt`, or a fresh copy of it in a test) by calling its no-op
     * `removePost(null)` on a new thread. That thread's stack holds only JDK frames: `Thread.run`, `FutureTask`, the JDK-made
     * proxy of a method handle (hidden frames, which a stack trace leaves out anyway) and Compose's own. So the
     * `CancellationException` its class initializer keeps pins none of our classes and no customization's. The method handle is
     * looked up with the public lookup and `removePost` is not caller-sensitive, so no class of ours is bound into it either.
     *
     * @throws ExecutionException when the initializer threw; [TimeoutException] after 10 s
     */
    fun initializeActualsOffStack(actuals: Class<*>) {
      val removePost = MethodHandles.publicLookup().findStatic(actuals, "removePost", MethodType.methodType(Void.TYPE, Any::class.java))
      runOffStack(MethodHandles.insertArguments(removePost, 0, *arrayOf<Any?>(null)))
    }

    /** `Snapshot.Companion.getCurrent()` off the stack, which initializes Compose's snapshot statics before any customization does. */
    private fun initializeSnapshotOffStack(snapshot: Class<*>) {
      val companionType = snapshot.getField("Companion").type
      val lookup = MethodHandles.publicLookup()
      val companion = lookup.findStaticGetter(snapshot, "Companion", companionType)
      val current = lookup.findVirtual(companionType, "getCurrent", MethodType.methodType(snapshot))
      runOffStack(MethodHandles.filterReturnValue(companion, current).asType(MethodType.methodType(Void.TYPE)))
    }

    /** Runs [action] (`()V`) on a new daemon thread whose stack has only JDK frames, and waits for it. */
    private fun runOffStack(action: MethodHandle) {
      val runnable = MethodHandleProxies.asInterfaceInstance(Runnable::class.java, action)
      val task = FutureTask<Any?>(runnable, null)
      Thread(task, "Monet Compose warm-up").apply { isDaemon = true }.start()
      task.get(WARM_UP_LIMIT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }
  }
}
