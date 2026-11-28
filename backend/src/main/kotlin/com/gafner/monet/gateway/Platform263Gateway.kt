package com.gafner.monet.gateway

import com.gafner.monet.store.CustomizationId
import com.intellij.ide.plugins.DynamicPlugins
import com.intellij.ide.plugins.IdeaPluginDescriptorImpl
import com.intellij.ide.plugins.PluginEnabler
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginMainDescriptor
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.plugins.PluginXmlPathResolver
import com.intellij.ide.plugins.loadDescriptor
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.coroutines.cancellation.CancellationException

private val LOG = logger<Platform263Gateway>()

/**
 * [PlatformGateway] for IntelliJ Platform branch 263. A plain class: the engine holds one, each light test its own.
 *
 * Every call that changes the IDE's plugin set goes through the platform's own installer (`PluginInstaller`), so the IDE's
 * bookkeeping (plugin set, disabled list, startup script) stays its own. The only exceptions are the two places where calling
 * the platform would do harm, documented on [installAndLoad].
 */
class Platform263Gateway : PlatformGateway {
  // In memory only here; Task 14 persists it through AppliedStore.markPending.
  private val staged = LinkedHashSet<String>()

  override fun readDescriptor(jar: Path): PluginInfo? = loadMainDescriptor(jar)?.toInfo()

  override fun loaded(pluginId: String): PluginInfo? = loadedDescriptor(pluginId)?.toInfo()

  override fun classLoaderOf(pluginId: String): ClassLoader? = loadedDescriptor(pluginId)?.pluginClassLoader

  override fun isDisabled(pluginId: String): Boolean = PluginEnabler.HEADLESS.isDisabled(PluginId.getId(pluginId))

  override fun reasonCannotLoad(jar: Path): String? {
    val descriptor = loadMainDescriptor(jar) ?: return "the IDE cannot read the plugin descriptor in ${jar.fileName}"
    requireCustomization(descriptor.pluginId.idString)
    return DynamicPlugins.validateCanLoadWithoutRestart(descriptor)
  }

  override fun reasonCannotUnload(pluginId: String): String? {
    requireCustomization(pluginId)
    val descriptor = loadedDescriptor(pluginId) ?: return null
    return DynamicPlugins.validateCanUnloadWithoutRestart(descriptor)
  }

  override suspend fun uninstall(pluginId: String): UninstallResult {
    requireCustomization(pluginId)
    val descriptor = PluginManagerCore.getPlugin(PluginId.getId(pluginId)) as? PluginMainDescriptor
    if (descriptor == null) {
      // Not in the IDE's plugin set: a jar we copied while the id was disabled (see installAndLoad). Nothing of it is loaded,
      // so deleting the file is all an uninstall means.
      val jar = installedJar(pluginId) ?: return UninstallResult.NOT_INSTALLED
      Files.deleteIfExists(jar)
      return UninstallResult.UNINSTALLED
    }
    // Loaded but already disabled on disk (pending a restart): 263 unloads it and deletes the jar, but keeps the descriptor in
    // its plugin set, because its unload removes a plugin from the set only when the plugin is not disabled. That stale
    // descriptor later collides with a fresh install of the same id. So the flag is lifted for the unload and put back after.
    val id = PluginId.getId(pluginId)
    val disabledWhileLoaded = PluginManagerCore.isLoaded(descriptor) && isDisabled(pluginId)
    if (disabledWhileLoaded) PluginEnabler.HEADLESS.enableById(setOf(id))
    try {
      // Unload (when loaded), then delete the jar; false means the IDE scheduled the delete for the next start instead.
      val done = withContext(Dispatchers.EDT) { PluginInstaller.uninstallDynamicPlugin(descriptor) }
      return if (done) UninstallResult.UNINSTALLED else UninstallResult.NEEDS_RESTART
    }
    finally {
      if (disabledWhileLoaded) PluginEnabler.HEADLESS.disableById(setOf(id))
    }
  }

  /**
   * - An older version still loaded (even one disabled on disk, pending a restart): refused **without calling the platform**.
   *   The platform copies the new jar over the open old one first and only then sees the old version is loaded and asks for a
   *   restart, so the running version's jar would change under it.
   * - The id disabled: the jar is only copied into the plugins folder. For an id not in its plugin set, the platform drops the
   *   disabled flag whatever the load does (`plugins.drop-disabled-flag-of-uninstalled-plugins`; in 263.8311.100 it returns
   *   false, loads nothing and still enables the id, findings §18.20), and a disabled customization must stay off.
   * - Otherwise the platform's own install call copies and loads it. "true" is not trusted alone: [loaded] must see it.
   */
  override suspend fun installAndLoad(jar: Path): InstallResult {
    val descriptor = requireNotNull(loadMainDescriptor(jar)) { "the IDE cannot read the plugin descriptor in $jar" }
    val pluginId = descriptor.pluginId.idString
    val hash12 = requireCustomization(pluginId)
    require(jar.fileName.toString() == jarName(hash12)) { "${jar.fileName} is not the jar name of $pluginId (${jarName(hash12)})" }

    // Any loaded version counts here, also one already disabled on disk (it keeps running until the restart).
    if (isLoadedAtAll(pluginId)) return InstallResult.NeedsRestart("an older version is still loaded")
    if (isDisabled(pluginId)) {
      Files.createDirectories(pluginsDir())
      Files.copy(jar, pluginsDir().resolve(jar.fileName.toString()), StandardCopyOption.REPLACE_EXISTING)
      return InstallResult.Disabled
    }
    val ok = withContext(Dispatchers.EDT) { PluginInstaller.installAndLoadDynamicPlugin(jar, descriptor) }
    return when {
      !ok -> InstallResult.NeedsRestart("the IDE asked for a restart")
      loaded(pluginId) != null -> InstallResult.Loaded
      else -> InstallResult.Disabled
    }
  }

  /** [replacing] is the plugin id of the installed version to delete first, if any. */
  override fun stageForRestart(jar: Path, replacing: String?) {
    val descriptor = requireNotNull(loadMainDescriptor(jar)) { "the IDE cannot read the plugin descriptor in $jar" }
    val pluginId = descriptor.pluginId.idString
    requireCustomization(pluginId)
    val existing = replacing?.let { old ->
      requireCustomization(old)
      PluginManagerCore.getPlugin(PluginId.getId(old))?.pluginPath ?: installedJar(old)
    }
    PluginInstaller.installAfterRestart(descriptor, jar, existing, false)
    synchronized(staged) { staged += pluginId }
  }

  override fun stagedByUs(): List<String> = synchronized(staged) { staged.toList() }

  override fun installedJar(pluginId: String): Path? {
    val hash12 = customizationOrNull(pluginId) ?: return null
    val jar = pluginsDir().resolve(jarName(hash12))
    return jar.takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
  }

  override fun installedCustomizations(): List<PluginInfo> {
    val dir = pluginsDir()
    if (!Files.isDirectory(dir)) return emptyList()
    val jars = Files.newDirectoryStream(dir, "monet-*.jar").use { s -> s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) } }
    return jars.mapNotNull { readDescriptor(it) }
      .filter { it.id.startsWith(CustomizationId.PLUGIN_ID_PREFIX) }
      .sortedBy { it.id }
  }

  override fun pluginsDir(): Path = PathManager.getPluginsDir()

  private fun isLoadedAtAll(pluginId: String): Boolean =
    (PluginManagerCore.getPlugin(PluginId.getId(pluginId)) as? PluginMainDescriptor)?.let { PluginManagerCore.isLoaded(it) } ?: false

  private fun loadedDescriptor(pluginId: String): PluginMainDescriptor? {
    val descriptor = PluginManagerCore.getPlugin(PluginId.getId(pluginId)) as? PluginMainDescriptor ?: return null
    return descriptor.takeIf { PluginManagerCore.isLoaded(it) && !isDisabled(pluginId) }
  }

  private fun loadMainDescriptor(jar: Path): PluginMainDescriptor? =
    try {
      loadDescriptor(jar, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)
    }
    catch (e: ProcessCanceledException) {
      throw e
    }
    catch (e: CancellationException) {
      throw e
    }
    catch (e: Exception) {
      LOG.info("cannot read the plugin descriptor in $jar", e)
      null
    }

  private fun IdeaPluginDescriptorImpl.toInfo(): PluginInfo =
    PluginInfo(
      id = pluginId.idString,
      version = version ?: "",
      name = name ?: "",
      path = pluginPath,
      extensionNames = extensions.keys.sorted(),
    )

  private companion object {
    val HASH12 = Regex("^[0-9a-f]{12}$")

    /** The hash12 of a customization plugin id, or null when [pluginId] is not one. */
    fun customizationOrNull(pluginId: String): String? =
      pluginId.takeIf { it.startsWith(CustomizationId.PLUGIN_ID_PREFIX) }
        ?.removePrefix(CustomizationId.PLUGIN_ID_PREFIX)
        ?.takeIf { HASH12.matches(it) }

    /** The gateway only ever handles customization plugins, never our own plugin or anyone else's. */
    fun requireCustomization(pluginId: String): String =
      requireNotNull(customizationOrNull(pluginId)) { "$pluginId is not a customization plugin id" }

    fun jarName(hash12: String): String = "monet-$hash12.jar"
  }
}
