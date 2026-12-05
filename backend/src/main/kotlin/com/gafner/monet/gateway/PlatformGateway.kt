package com.gafner.monet.gateway

import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.time.Instant

/**
 * Everything the engine asks of the IDE's plugin machinery, in one place. The implementation for branch 263 is
 * [Platform263Gateway], the only code (with `engine/PlatformUiQuiescer.kt`) that touches `@Internal` platform calls.
 *
 * Plugin ids here are customization ids (`com.gafner.monet.c.` + hash12), never our own plugin's, except in [assignUpdateSource],
 * which also serves our own plugin (`com.gafner.monet`, spec §6.5).
 */
interface PlatformGateway {
  /** The descriptor in [jar], read with the IDE's own loader, or null when it cannot be read. */
  fun readDescriptor(jar: Path): PluginInfo?

  /** The plugin with [pluginId] if it is enabled AND loaded; null otherwise. */
  fun loaded(pluginId: String): PluginInfo?

  /** The class loader of the loaded plugin [pluginId], or null when it is not loaded. */
  fun classLoaderOf(pluginId: String): ClassLoader?

  /** Whether [pluginId] is on the IDE's disabled list. */
  fun isDisabled(pluginId: String): Boolean

  /**
   * Whether the IDE's plugin set has a descriptor for the customization [pluginId] that is not loaded: true for a customization the
   * IDE found disabled at startup (findings §18.20). That descriptor stays in the set for the whole session, so the platform's
   * install and uninstall calls would collide with it: callers never install or uninstall such an id live, they stage it for
   * the next restart. False for a descriptor the IDE refused at startup as incompatible (a build for another IDE branch, left from
   * before an IDE upgrade): that one does not block a live install, and the startup check rebuilds and loads it (findings §18.23).
   */
  fun inPluginSetNotLoaded(pluginId: String): Boolean

  /** Why the plugin in [jar] cannot be loaded without a restart, or null when it can. Not on the EDT. */
  fun reasonCannotLoad(jar: Path): String?

  /** Why the loaded plugin [pluginId] cannot be unloaded without a restart, or null when it can (or is not loaded). Not on the EDT. */
  fun reasonCannotUnload(pluginId: String): String?

  /**
   * Unloads [pluginId] and deletes its jar. Callers put a time limit on it: it waits for the EDT.
   *
   * The platform work itself is not cancellable: once it has started on the EDT it runs to the end even when the caller's
   * coroutine is cancelled or times out. After a timeout or a cancellation, callers re-read [loaded] and [installedJar] instead of
   * assuming nothing changed.
   */
  suspend fun uninstall(pluginId: String): UninstallResult

  /**
   * Copies [jar] into [pluginsDir] under a file name of that build's own, `monet-<hash12>-<sha12>.jar` (`<sha12>`: the first 12 hex
   * digits of the SHA-256 of its bytes), and loads it; every earlier jar of the id in [pluginsDir] is deleted first. A changed
   * build so never shares a path with an earlier one (the IDE's class-loader zip cache keys by path). Never touches the platform
   * while an older version of the same id is still loaded. Callers put a time limit on it: it waits for the EDT.
   *
   * The platform work itself is not cancellable: once it has started on the EDT it runs to the end even when the caller's
   * coroutine is cancelled or times out. After a timeout or a cancellation, callers re-read [loaded] and [installedJar] instead of
   * assuming nothing changed.
   *
   * @throws IllegalArgumentException when the IDE cannot read the descriptor in [jar], its id is not a customization id, or the
   *   file name is not `monet-<hash12>.jar` of that id (the store's name; the installed copy gets its own).
   */
  suspend fun installAndLoad(jar: Path): InstallResult

  /**
   * Asks the IDE to install [jar] at the next start, deleting the installed version of plugin id [replacing] first, if given.
   * The IDE copies [jar] itself at that start, under [jar]'s file name, and does not delete it (`deleteSourceFile = false`), so
   * [jar] must still exist then: pass a file that survives until the next start (the applied store's), never a temporary one.
   * Such an install so comes back as `monet-<hash12>.jar`, a name every lookup here still accepts.
   */
  fun stageForRestart(jar: Path, replacing: String?)

  /** Plugin ids this gateway staged for the next restart. */
  fun stagedByUs(): List<String>

  /**
   * Takes back every install that the IDE's startup action script would do at the next start for the customization [pluginId]:
   * the copy (or unzip) commands whose source or target file name is one of its jar names (`monet-<hash12>.jar` or
   * `monet-<hash12>-<sha12>.jar`). Every other command (another plugin's,
   * or a delete) is left as it is. [pluginId] also leaves [stagedByUs]. Returns whether a command was removed.
   *
   * The script is replaced atomically (a new file beside it, then a move over it): a failed write leaves it exactly as it was,
   * never shortened or gone.
   *
   * @throws java.io.IOException when the action script cannot be read or written (it is then unchanged)
   */
  fun unstage(pluginId: String): Boolean

  /**
   * Deletes every jar of the customization [pluginId] in [pluginsDir] (`monet-<hash12>.jar` and `monet-<hash12>-<sha12>.jar`) when
   * no version of it is loaded (also one loaded but disabled on disk). False, deleting nothing, when it is loaded or there is no
   * such file. Nothing else is touched.
   */
  fun deleteUnloadedJar(pluginId: String): Boolean

  /**
   * The jar of [pluginId] in [pluginsDir] (`monet-<hash12>.jar` or `monet-<hash12>-<sha12>.jar`) if one exists, loaded or not.
   * Should there be several, the newest by modification time (with a warning in the log).
   */
  fun installedJar(pluginId: String): Path?

  /**
   * Every customization descriptor (`com.gafner.monet.c.*`) in [pluginsDir], loaded or not. A jar is listed only when its file
   * name is a jar name (`monet-<hash12>.jar` or `monet-<hash12>-<sha12>.jar`) of the id its descriptor declares.
   */
  fun installedCustomizations(): List<PluginInfo>

  /** The IDE's plugins folder. */
  fun pluginsDir(): Path

  /**
   * Whether swapping in [newJar] (and taking out the installed plugin [replacing], if given) can happen now without a restart,
   * and with nothing else changing (spec §6.3 step 3). [RestartNeeded][Preflight.RestartNeeded] when this gateway staged
   * something or Monet's own applied store marks a customization as waiting for a restart in this IDE process (an earlier
   * instance's staging; a mark of an earlier IDE session, whose restart ran the script, and another plugin's pending startup
   * command do not count), when the IDE already wants a restart, or when the
   * IDE's own check says the new plugin set cannot be reached live or would load, unload or change any other plugin. Changes
   * nothing. Not on the EDT.
   *
   * Contract: when a version of the same customization is loaded, [replacing] is its plugin id (the one being replaced).
   *
   * @throws IllegalArgumentException when the IDE cannot read the descriptor in [newJar], its id or [replacing] is not a
   *   customization id, or its id is loaded and [replacing] is null.
   */
  suspend fun preflight(newJar: Path, replacing: String?): Preflight

  /**
   * The compile classpath for a descriptor that declares [declaredPlugins] and [declaredModules] (spec §6.2): the IDE's core jars
   * (its boot class path), plus the jars of each declared module with its own `<dependencies>` transitively, plus each declared
   * plugin's jars and those of its embedded content modules. Nothing else from the IDE: code that uses an undeclared module must
   * not compile. A declared id this IDE does not have enabled, our own plugin or a customization (never on a customization's
   * classpath), and a module whose jars the IDE does not name are in [ClasspathResult.unresolved].
   */
  fun compileClasspath(declaredPlugins: List<String>, declaredModules: List<String>): ClasspathResult

  /**
   * A lookup that tells whether a reflective icon reference (`AllIcons.Nodes.Plugin`,
   * `com.intellij.vcs.git.icons.GitIcons.Worktree`) loads in this IDE, from the core class loader or the class loader of one of
   * [declaredPlugins] or [declaredModules] (found as [compileClasspath] finds them: enabled only, never ours, aliases resolved),
   * found at most once for all the references one Apply asks. False for a resource path and for an empty string: those are not
   * asked here. A reference that does not load gives false; the first reference outside `AllIcons` can throw
   * [java.io.IOException] when the IDE's plugin layout cannot be read, as [compileClasspath] throws it.
   */
  fun iconLookup(declaredPlugins: List<String>, declaredModules: List<String>): (String) -> Boolean

  /** [iconLookup] for one [reference]. */
  fun iconExists(reference: String, declaredPlugins: List<String>, declaredModules: List<String>): Boolean =
    iconLookup(declaredPlugins, declaredModules)(reference)

  /**
   * The extension point [qualifiedName] (`com.intellij.toolWindow`): application-level, else project-level (looked up in the
   * default project), or null when the IDE has none by that name.
   */
  fun extensionPoint(qualifiedName: String): ExtensionPointInfo?

  /**
   * Starts listening for changes on the extension points [names] (spec item 12): with the public `ExtensionPoint.addChangeListener`
   * on the application-level point when one is registered, otherwise on the point in the default project and in every open project
   * that has it. Any change marks the name as changed; a name without a point never changes. No extension instance is created.
   * The caller opens it right before a load and closes it (in a `finally`) once it has read [ExtensionWatch.unchanged].
   */
  fun watchExtensionPoints(names: List<String>): ExtensionWatch

  /**
   * The load errors of [pluginId] logged at or after [since]: the error-level records with a throwable that the IDE attributes to
   * it (`PluginUtil.findPluginId`), as Monet's log tap kept them since the engine started (errors logged before, such as those of
   * the IDE's loads at startup, are not reported).
   */
  fun errorsOf(pluginId: String, since: Instant): List<AttributedError>

  /**
   * [errorsOf] once what was logged before this call has reached the log tap. In the IDE an error takes an asynchronous path
   * there (the platform's log thread, which hands it to the root handlers), so [errorsOf] right after a load can miss what the
   * load threw. This waits for that path to drain, at most about a second, then reads. Not on the EDT.
   */
  suspend fun settledErrorsOf(pluginId: String, since: Instant): List<AttributedError>

  /** Our own plugin's folder (`com.gafner.monet`), from the IDE's plugin set. */
  fun ownPluginPath(): Path

  /** Our own plugin's version, or "unknown" when the plugin set does not have it. */
  fun ownVersion(): String

  /**
   * Gives [pluginId] a custom-repository update source, so the IDE does not warn about a plugin without one. A customization gets
   * a made-up host nothing serves (spec §6.5), so no update is ever found for it. Our own plugin gets the dorka plugin repository
   * the user configured (the first configured repository whose path ends in `/plugins/monet/updatePlugins.xml`, else the
   * canonical `https://dorkag.com/plugins/monet/updatePlugins.xml`), because the IDE only offers an update when the plugin's
   * update source equals a configured repository (spec "Monet: its own update source"). False, doing nothing, when the IDE's
   * update-source feature is off.
   */
  fun assignUpdateSource(pluginId: String): Boolean

  /**
   * Plugin ids (and plugin aliases such as `com.intellij.modules.platform`) a descriptor may depend on: those of plugins that are
   * loaded, minus every id on the IDE's disabled list. A plugin still loaded but already disabled on disk counts as missing.
   */
  fun availablePluginIds(): Set<String>

  /** Names of the content modules the IDE has enabled. */
  fun availableModuleNames(): Set<String>

  /** Whether the IDE's Compose UI plugin (`com.intellij.modules.compose`, which carries Compose, Jewel and Skiko) is available. */
  fun composeEnabled(): Boolean

  /** The running IDE's branch, `263` for 2026.3. */
  fun ideBranch(): String

  /**
   * Each of [actionIds] (actions and groups) and [toolWindowIds] that the running IDE already has registered by any plugin other
   * than [replacing] (the customization's own plugin id when it is being replaced). The IDE unregisters actions and groups by id
   * on unload with no owner check, so a customization that declared an IDE's own id would remove the IDE's action when it is
   * removed. Ids come back in the order given, actions first.
   */
  fun collidingIds(actionIds: List<String>, toolWindowIds: List<String>, replacing: String?): List<String>
}

sealed interface Preflight {
  /** The swap can happen now, and nothing but our plugin changes. */
  data object Clear : Preflight

  /** Do not swap: keep the build for the next restart. [otherPlugins] are the other plugin ids involved, if known. */
  data class RestartNeeded(val otherPlugins: List<String>, val reason: String) : Preflight
}

/**
 * [jars] in classpath order (core first); [unresolved] are declared plugin ids and module names the IDE does not have enabled;
 * [loaders] are the class loaders of the declared plugins and modules it does have (aliases resolved), for icon lookups.
 */
data class ClasspathResult(val jars: List<Path>, val unresolved: List<String>, val loaders: List<ClassLoader> = emptyList())

/** One extension point: its qualified [name], and whether plugins can add to it and remove from it without a restart ([dynamic]). */
data class ExtensionPointInfo(val name: String, val dynamic: Boolean)

/** One error the IDE attributes to a plugin. [timeMillis] is epoch millis (Task 19 serializes it); [stack] the full trace text. */
@Serializable
data class AttributedError(val timeMillis: Long, val message: String, val stack: String)

/** What the engine needs to know of one plugin. */
data class PluginInfo(val id: String, val version: String, val name: String, val path: Path)

/** Listeners on some extension points, from [PlatformGateway.watchExtensionPoints]. */
interface ExtensionWatch : AutoCloseable {
  /** The watched names, in the given order, whose point never changed since the watch opened (also those that have no point). */
  fun unchanged(): List<String>

  /** Removes every listener. Idempotent. */
  override fun close()
}

enum class UninstallResult { UNINSTALLED, NEEDS_RESTART, NOT_INSTALLED }

sealed interface InstallResult {
  /** Installed and really loaded. */
  data object Loaded : InstallResult

  /** Installed (the jar is in the plugins folder), but the id is disabled, so it is not loaded. */
  data object Disabled : InstallResult

  /** Nothing loaded; the IDE needs a restart, for [reason]. */
  data class NeedsRestart(val reason: String) : InstallResult
}
