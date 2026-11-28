package com.gafner.monet.gateway

import java.nio.file.Path

/**
 * Everything the engine asks of the IDE's plugin machinery, in one place. The implementation for branch 263 is
 * [Platform263Gateway], the only code (with `engine/PlatformUiQuiescer.kt`) that touches `@Internal` platform calls.
 *
 * Plugin ids here are always customization ids (`com.gafner.monet.c.` + hash12), never our own plugin's.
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

  /** Why the plugin in [jar] cannot be loaded without a restart, or null when it can. Not on the EDT. */
  fun reasonCannotLoad(jar: Path): String?

  /** Why the loaded plugin [pluginId] cannot be unloaded without a restart, or null when it can (or is not loaded). Not on the EDT. */
  fun reasonCannotUnload(pluginId: String): String?

  /** Unloads [pluginId] and deletes its jar. Callers put a time limit on it: it waits for the EDT. */
  suspend fun uninstall(pluginId: String): UninstallResult

  /**
   * Copies [jar] into [pluginsDir] (same file name) and loads it. Never touches the platform while an older version of the same
   * id is still loaded. Callers put a time limit on it: it waits for the EDT.
   */
  suspend fun installAndLoad(jar: Path): InstallResult

  /** Asks the IDE to install [jar] at the next start, deleting the installed version of plugin id [replacing] first, if given. */
  fun stageForRestart(jar: Path, replacing: String?)

  /** Plugin ids this gateway staged for the next restart. */
  fun stagedByUs(): List<String>

  /** `pluginsDir()/monet-<hash12>.jar` for [pluginId] if that file exists, loaded or not. */
  fun installedJar(pluginId: String): Path?

  /** Every customization descriptor (`com.gafner.monet.c.*`) in [pluginsDir], loaded or not. */
  fun installedCustomizations(): List<PluginInfo>

  /** The IDE's plugins folder. */
  fun pluginsDir(): Path
}

/** What the engine needs to know of one plugin. [extensionNames] are the qualified extension point names it contributes to. */
data class PluginInfo(val id: String, val version: String, val name: String, val path: Path, val extensionNames: List<String>)

enum class UninstallResult { UNINSTALLED, NEEDS_RESTART, NOT_INSTALLED }

sealed interface InstallResult {
  /** Installed and really loaded. */
  data object Loaded : InstallResult

  /** Installed (the jar is in the plugins folder), but the id is disabled, so it is not loaded. */
  data object Disabled : InstallResult

  /** Nothing loaded; the IDE needs a restart, for [reason]. */
  data class NeedsRestart(val reason: String) : InstallResult
}
