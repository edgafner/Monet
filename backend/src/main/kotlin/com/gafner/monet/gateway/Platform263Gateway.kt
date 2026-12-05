package com.gafner.monet.gateway

import com.gafner.monet.descriptor.DescriptorRules
import com.gafner.monet.store.CustomizationId
import com.intellij.icons.AllIcons
import com.intellij.ide.plugins.ContentModuleDescriptor
import com.intellij.ide.plugins.DynamicPlugins
import com.intellij.ide.plugins.IdeaPluginDescriptorImpl
import com.intellij.ide.plugins.InstalledPluginsState
import com.intellij.ide.plugins.ModuleLoadingRule
import com.intellij.ide.plugins.PluginEnabler
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginMainDescriptor
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.plugins.PluginModuleDescriptor
import com.intellij.ide.plugins.PluginModuleId
import com.intellij.ide.plugins.PluginXmlPathResolver
import com.intellij.ide.plugins.RepositoryHelper
import com.intellij.ide.plugins.ResolvedPluginSet
import com.intellij.ide.plugins.loadDescriptor
import com.intellij.ide.startup.StartupActionScriptManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ex.ActionManagerEx
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.ExtensionPoint
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.updateSettings.impl.PluginUpdateSourceService
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.ToolWindowEP
import com.intellij.openapi.wm.ToolWindowManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.annotations.TestOnly
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandleProxies
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val LOG = logger<Platform263Gateway>()

/**
 * [PlatformGateway] for IntelliJ Platform branch 263. A plain class: the engine holds one, each light test its own.
 *
 * Every call that changes the IDE's plugin set goes through the platform's own installer (`PluginInstaller`), so the IDE's
 * bookkeeping (plugin set, disabled list, startup script) stays its own. The only exceptions are the two places where calling
 * the platform would do harm, documented on [installAndLoad].
 */
class Platform263Gateway(
  /** The customizations' load errors (spec item #9): in the IDE, the engine's log tap. */
  private val errors: LoadErrorSource = LoadErrorSource.NONE,
  /**
   * The customization plugin ids that the applied store marks as waiting for a restart in this IDE process (in the IDE, the
   * engine's `pendingThisProcess`). Called on each pre-flight, so a mark that was cleared stops blocking at once.
   */
  private val pendingRestart: () -> List<String> = { emptyList() },
) : PlatformGateway {
  // In memory only, so lost when Monet itself reloads: [pendingRestart] (the applied store's pending marks) covers that.
  private val staged = LinkedHashSet<String>()

  override fun readDescriptor(jar: Path): PluginInfo? = loadMainDescriptor(jar)?.toInfo()

  override fun loaded(pluginId: String): PluginInfo? = loadedDescriptor(pluginId)?.toInfo()

  override fun classLoaderOf(pluginId: String): ClassLoader? = loadedDescriptor(pluginId)?.pluginClassLoader

  override fun isDisabled(pluginId: String): Boolean = PluginManagerCore.isDisabled(PluginId.getId(pluginId))

  override fun inPluginSetNotLoaded(pluginId: String): Boolean {
    requireCustomization(pluginId)
    val descriptor = PluginManagerCore.getPlugin(PluginId.getId(pluginId)) as? PluginMainDescriptor ?: return false
    // A build for another IDE branch (left from before an IDE upgrade) is in the set too, but only as the incompatible jar the IDE
    // refused at startup: it is not a disabled plugin, and the startup check replaces it live (findings §18.23).
    return !PluginManagerCore.isLoaded(PluginId.getId(pluginId)) && !PluginManagerCore.isIncompatible(descriptor)
  }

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
      // so deleting its files is all an uninstall means.
      return if (deleteJarsOf(pluginId)) UninstallResult.UNINSTALLED else UninstallResult.NOT_INSTALLED
    }
    // Loaded but already disabled on disk (pending a restart): 263 unloads it and deletes the jar, but keeps the descriptor in
    // its plugin set, because its unload removes a plugin from the set only when the plugin is not disabled. That stale
    // descriptor later collides with a fresh install of the same id. So the flag is lifted for the unload and put back after,
    // all inside one EDT block: the id is enabled on disk only while the synchronous uninstall call runs, never while this
    // coroutine waits for the EDT.
    val id = PluginId.getId(pluginId)
    val disabledWhileLoaded = withContext(Dispatchers.EDT) { PluginManagerCore.isLoaded(id) && isDisabled(pluginId) }
    // Unload (when loaded), then delete the jar; false means the IDE scheduled the delete for the next start instead.
    val done = if (!disabledWhileLoaded) {
      onEdtWithoutOurFrames(UNINSTALL.bindTo(descriptor)) as Boolean
    }
    else {
      // Rare (a restart is pending anyway): this path keeps the flag change and the uninstall in one EDT block, with our frame on
      // the EDT's stack while it runs.
      withContext(Dispatchers.EDT) {
        val lifted = PluginManagerCore.isLoaded(id) && isDisabled(pluginId)
        if (lifted) PluginEnabler.HEADLESS.enableById(setOf(id))
        try {
          PluginInstaller.uninstallDynamicPlugin(descriptor)
        }
        finally {
          if (lifted) PluginEnabler.HEADLESS.disableById(setOf(id))
        }
      }
    }
    if (!done) return UninstallResult.NEEDS_RESTART
    // Unloaded and its jar deleted: any other jar of the id still in the plugins folder (a leftover under the other name) goes too.
    deleteJarsOf(pluginId)
    return UninstallResult.UNINSTALLED
  }

  /**
   * - An older version still loaded (even one disabled on disk, pending a restart): refused **without calling the platform**.
   *   The platform copies the new jar over the open old one first and only then sees the old version is loaded and asks for a
   *   restart, so the running version's jar would change under it.
   * - The id disabled: the jar is only copied into the plugins folder. For an id not in its plugin set, the platform drops the
   *   disabled flag whatever the load does (`plugins.drop-disabled-flag-of-uninstalled-plugins`; in 263.8311.100 it returns
   *   false, loads nothing and still enables the id, findings §18.20), and a disabled customization must stay off.
   * - Otherwise the platform's own install call copies and loads it. "true" is not trusted alone: [loaded] must see it.
   *
   * The IDE's class-loader zip cache (`ZipFilePool.PATH_CLASSLOADER_POOL`) keeps each jar it opened by its path for the whole
   * session, with no public call to forget one, so a build installed under an earlier build's path would run the earlier build's
   * classes (findings §18.23). That cache is avoided by name: each build goes into the plugins folder as [installedJarName]
   * (`monet-<hash12>-<sha12>.jar`), so a changed build always has a path the cache has not seen, and the same bytes always come
   * back under the same name. The old build's jar stays mapped in the cache until the restart (spec, known trade-offs). The
   * platform copies a jar under its own file name, so the copy handed to it is made under that name in a temporary folder first.
   * Every earlier jar of the id ([isJarNameOf]) is deleted before the new one is copied in.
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
      deleteJarsOf(pluginId)
      Files.copy(jar, pluginsDir().resolve(installedJarName(hash12, jar)), StandardCopyOption.REPLACE_EXISTING)
      return InstallResult.Disabled
    }
    val staging = Files.createTempDirectory("monet-install-")
    try {
      // Named after the bytes of this copy, so the name always matches what the platform installs.
      val copy = staging.resolve(jarName(hash12))
      Files.copy(jar, copy)
      val named = Files.move(copy, staging.resolve(installedJarName(hash12, copy)))
      val namedDescriptor = requireNotNull(loadMainDescriptor(named)) { "the IDE cannot read the plugin descriptor in $named" }
      check(namedDescriptor.pluginId.idString == pluginId) { "the copy of $jar declares ${namedDescriptor.pluginId}, not $pluginId" }
      // Not loaded (checked above): every jar of the id in the plugins folder is a leftover, the new build's own name too.
      deleteJarsOf(pluginId)
      val ok = onEdtWithoutOurFrames(MethodHandles.insertArguments(INSTALL, 0, named, namedDescriptor)) as Boolean
      return when {
        !ok -> InstallResult.NeedsRestart("the IDE asked for a restart")
        loaded(pluginId) != null -> InstallResult.Loaded
        else -> InstallResult.Disabled
      }
    }
    finally {
      deleteTree(staging)
    }
  }

  /**
   * [replacing] is the plugin id of the installed version to delete first, if any. The IDE copies [jar] at the next start under
   * [jar]'s own file name (the store's `monet-<hash12>.jar`, which must survive until then), so a staged install comes back under
   * that legacy name; [isJarNameOf] accepts it.
   */
  override fun stageForRestart(jar: Path, replacing: String?) {
    val descriptor = requireNotNull(loadMainDescriptor(jar)) { "the IDE cannot read the plugin descriptor in $jar" }
    val pluginId = descriptor.pluginId.idString
    requireCustomization(pluginId)
    val existing = replacing?.let { old ->
      requireCustomization(old)
      // The descriptor's path only while it is still a file there (its jar may have gone since), else the jar that is there.
      PluginManagerCore.getPlugin(PluginId.getId(old))?.pluginPath?.takeIf { Files.isRegularFile(it) } ?: installedJar(old)
    }
    PluginInstaller.installAfterRestart(descriptor, jar, existing, false)
    synchronized(staged) { staged += pluginId }
  }

  override fun stagedByUs(): List<String> = synchronized(staged) { staged.toList() }

  /** Forgets [stagedByUs] without touching the IDE's startup script (the light tests' tearDown deletes that). */
  @TestOnly
  fun forgetStagedForTests() {
    synchronized(staged) { staged.clear() }
  }

  override fun unstage(pluginId: String): Boolean {
    val hash12 = requireNotNull(customizationOrNull(pluginId)) { "not a customization id: $pluginId" }
    val script = PathManager.getStartupScriptDir().resolve(StartupActionScriptManager.ACTION_SCRIPT_FILE)
    // The platform's own writers (addActionCommand and friends) are static synchronized on the class: same lock, no lost command.
    val removed = synchronized(StartupActionScriptManager::class.java) {
      if (!Files.isRegularFile(script)) return@synchronized false
      val commands = StartupActionScriptManager.loadActionScript(script)
      val kept = commands.filterNot { installsJarOf(it, hash12) }
      if (kept.size == commands.size) return@synchronized false
      if (kept.isEmpty()) Files.deleteIfExists(script) else replaceActionScript(script, kept)
      true
    }
    synchronized(staged) { staged -= pluginId }
    return removed
  }

  /**
   * Writes [commands] as the action script [script] through a new file beside it, moved over it: the platform's
   * `saveActionScript` deletes the file it was writing when a write fails, which on the real script would drop every other
   * plugin's pending install too. A failure here leaves [script] as it was (and no temp file).
   */
  private fun replaceActionScript(script: Path, commands: List<StartupActionScriptManager.ActionCommand>) {
    val temp = script.resolveSibling("${script.fileName}.${UUID.randomUUID()}.tmp")
    try {
      StartupActionScriptManager.saveActionScript(commands, temp)
      try {
        Files.move(temp, script, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      }
      catch (_: AtomicMoveNotSupportedException) {
        Files.move(temp, script, StandardCopyOption.REPLACE_EXISTING)
      }
    }
    finally {
      Files.deleteIfExists(temp)
    }
  }

  override fun deleteUnloadedJar(pluginId: String): Boolean {
    requireCustomization(pluginId)
    if (isLoadedAtAll(pluginId)) return false
    return deleteJarsOf(pluginId)
  }

  override fun installedJar(pluginId: String): Path? {
    val jars = jarsOf(pluginId)
    if (jars.size <= 1) return jars.singleOrNull()
    val newest = jars.maxBy { Files.getLastModifiedTime(it, LinkOption.NOFOLLOW_LINKS) }
    LOG.warn("${jars.size} jars of $pluginId in the plugins folder (${jars.joinToString { it.fileName.toString() }}): using the newest, ${newest.fileName}")
    return newest
  }

  /** Every regular file in [pluginsDir] whose name [isJarNameOf] the customization [pluginId] (none for any other id). */
  private fun jarsOf(pluginId: String): List<Path> {
    val hash12 = customizationOrNull(pluginId) ?: return emptyList()
    val dir = pluginsDir()
    if (!Files.isDirectory(dir)) return emptyList()
    return Files.newDirectoryStream(dir, "monet-$hash12*.jar").use { s ->
      s.filter { isJarNameOf(hash12, it.fileName.toString()) && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.sorted()
    }
  }

  /** Deletes every jar of [pluginId] in [pluginsDir] ([jarsOf]); true when one was deleted. The caller knows none is loaded. */
  private fun deleteJarsOf(pluginId: String): Boolean =
    jarsOf(pluginId).fold(false) { deleted, jar -> Files.deleteIfExists(jar) || deleted }

  override fun installedCustomizations(): List<PluginInfo> {
    val dir = pluginsDir()
    if (!Files.isDirectory(dir)) return emptyList()
    val jars = Files.newDirectoryStream(dir, "monet-*.jar").use { s -> s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) } }
    return jars.mapNotNull { jar ->
      // Only a name of the id the descriptor declares ([isJarNameOf]): any other name is not one of ours as we install them.
      readDescriptor(jar)?.takeIf { info -> customizationOrNull(info.id)?.let { isJarNameOf(it, jar.fileName.toString()) } == true }
    }.sortedBy { it.id }
  }

  override fun pluginsDir(): Path = PathManager.getPluginsDir()

  override suspend fun preflight(newJar: Path, replacing: String?): Preflight = withContext(Dispatchers.Default) {
    val newDescriptor = requireNotNull(loadMainDescriptor(newJar)) { "the IDE cannot read the plugin descriptor in $newJar" }
    val newId = newDescriptor.pluginId.idString
    requireCustomization(newId)
    replacing?.let(::requireCustomization)
    require(replacing != null || !isLoadedAtAll(newId)) { "$newId is loaded: pass its plugin id as replacing" }

    // Quick checks first: anything of ours already waiting for a restart means this swap waits for it too.
    val waiting = (stagedByUs() + pendingRestart()).distinct()
    if (waiting.isNotEmpty()) {
      return@withContext Preflight.RestartNeeded(waiting, "customizations are already waiting for the next restart: ${waiting.joinToString()}")
    }
    if (InstalledPluginsState.getInstance().isRestartRequired) {
      return@withContext Preflight.RestartNeeded(emptyList(), "the IDE already has a restart pending")
    }

    // The IDE's own check (what its installer runs), with only our plugin added and the old build removed. The target state is
    // computed from the IDE's actual on-disk state, so a plugin that is loaded but already disabled on disk would be unloaded
    // along with ours: that, and any other plugin or module that would load, unload or change, makes it a restart.
    val oldDescriptor = replacing?.let { PluginManagerCore.getPlugin(PluginId.getId(it)) as? PluginMainDescriptor }
    val ours = setOfNotNull(newId, replacing)
    val others = LinkedHashSet<String>()
    val expectOursLoads = DynamicPlugins.expectPluginsState(expectToLoad = listOf(newDescriptor.pluginId))
    val live = DynamicPlugins.checkCanReconfigureWithoutRestart(
      addNewCustomPlugins = listOf(newDescriptor),
      forceRemovePlugins = listOfNotNull(oldDescriptor),
      extraStateValidator = { target ->
        others += changedPluginIds(PluginManagerCore.getPluginSet().resolvedPluginSet, target) - ours
        if (others.isNotEmpty()) "other plugins would change with it: ${others.joinToString()}" else expectOursLoads.validate(target)
      },
      pretendEnabled = emptyList(),
      pretendDisabled = emptyList(),
    )
    when {
      live -> Preflight.Clear
      others.isNotEmpty() ->
        Preflight.RestartNeeded(others.toList(), "other plugins would be loaded, unloaded or changed with it: ${others.joinToString()}")
      else -> Preflight.RestartNeeded(
        emptyList(),
        // The old build going out is the likelier blocker when replacing; then the new one coming in.
        replacing?.let(::reasonCannotUnload)?.let { "the installed version cannot be unloaded: $it" }
        ?: DynamicPlugins.validateCanLoadWithoutRestart(newDescriptor)
        ?: "the IDE cannot load it without a restart",
      )
    }
  }

  override fun compileClasspath(declaredPlugins: List<String>, declaredModules: List<String>): ClasspathResult {
    val pluginSet = PluginManagerCore.getPluginSet()
    val layout = BundledLayout.read()
    val jars = LinkedHashSet<Path>(layout.coreJars)
    val unresolved = ArrayList<String>()
    val loaders = LinkedHashSet<ClassLoader>()
    // Identity: descriptors do not override equals.
    val visited = HashSet<IdeaPluginDescriptorImpl>()

    // A bundled plugin's own class path is empty (the IDE builds its class loader from its layout), so the jars come from the
    // layout in product-info.json. A plugin installed from disk has its own class path (one jar, or its lib/ folder).
    fun mainJars(plugin: PluginMainDescriptor): List<Path> =
      plugin.ownClassPath?.takeIf { it.isNotEmpty() }
      ?: layout.pluginJars[plugin.pluginId.idString]
      ?: plugin.pluginPath.resolve("lib").let { lib ->
        if (!Files.isDirectory(lib)) emptyList() else Files.newDirectoryStream(lib, "*.jar").use { it.sorted() }
      }

    // A module without jars of its own has its classes in its plugin's jars. A core module that is in neither its own class path
    // nor the layout has no jars we can name: it is reported unresolved rather than silently left out.
    fun moduleJars(module: ContentModuleDescriptor): List<Path> =
      module.ownClassPath?.takeIf { it.isNotEmpty() }
      ?: layout.moduleJars[module.moduleId.name]
      ?: if (module.parent.pluginId == PluginManagerCore.CORE_ID) emptyList<Path>().also { unresolved += module.moduleId.name }
      else mainJars(module.parent)

    lateinit var addPlugin: (PluginModuleDescriptor) -> Unit

    fun addModule(module: ContentModuleDescriptor) {
      if (!visited.add(module)) return
      jars += moduleJars(module)
      for (dep in module.moduleDependencies.modules) pluginSet.findEnabledModule(dep)?.let(::addModule)
      for (dep in module.moduleDependencies.plugins) pluginSet.findEnabledPlugin(dep)?.let(addPlugin)
    }

    addPlugin = { descriptor ->
      when (descriptor) {
        // A plugin alias declared by a content module (`com.intellij.modules.xml` and the like) means that module.
        is ContentModuleDescriptor -> addModule(descriptor)
        is PluginMainDescriptor ->
          // The core (and its aliases such as com.intellij.modules.platform) adds nothing beyond the core jars; Monet and the
          // customizations never add anything (a customization may not depend on them).
          if (descriptor.pluginId != PluginManagerCore.CORE_ID && !isOurs(descriptor.pluginId.idString) && visited.add(descriptor)) {
            jars += mainJars(descriptor)
            for (module in descriptor.contentModules) {
              if (module.moduleLoadingRule == ModuleLoadingRule.EMBEDDED && pluginSet.findEnabledModule(module.moduleId) === module) {
                jars += moduleJars(module)
              }
            }
          }
      }
    }

    for (id in declaredPlugins) {
      val descriptor = pluginSet.findEnabledPlugin(PluginId.getId(id))
      if (descriptor == null || isDisabled(descriptor.pluginId.idString) || isOurs(descriptor.pluginId.idString)) unresolved += id
      else {
        addPlugin(descriptor)
        descriptor.pluginClassLoader?.let { loaders += it }
      }
    }
    for (name in declaredModules) {
      val module = pluginSet.findEnabledModule(PluginModuleId.getId(name, PluginModuleId.JETBRAINS_NAMESPACE))
      if (module == null || isDisabled(module.pluginId.idString)) unresolved += name
      else {
        addModule(module)
        module.pluginClassLoader?.let { loaders += it }
      }
    }
    val (present, missing) = jars.partition { Files.exists(it) }
    if (missing.isNotEmpty()) LOG.warn("compile classpath: ${missing.size} jar(s) named by the IDE do not exist: ${missing.joinToString()}")
    return ClasspathResult(present, unresolved.distinct(), loaders.toList())
  }

  override fun iconLookup(declaredPlugins: List<String>, declaredModules: List<String>): (String) -> Boolean {
    val core = AllIcons::class.java.classLoader
    // Found at most once per lookup, and only for an icon outside AllIcons: finding them reads the IDE's plugin layout. They come
    // as the compile step finds them, so there is no second lookup of the IDE's plugin set. The core loader is left out: every
    // plugin and module class loader also sees the core classes.
    val declared by lazy {
      if (declaredPlugins.isEmpty() && declaredModules.isEmpty()) emptyList()
      else compileClasspath(declaredPlugins, declaredModules).loaders.filter { it !== core }
    }
    return { reference ->
      when {
        !DescriptorRules.isReflectiveIcon(reference) -> false
        reference.startsWith("AllIcons.") -> iconLoads(reference, core)
        else -> iconInLoaders(reference, declared, core) { iconLoads(reference, it) }
      }
    }
  }

  /** The public lookup: a missing class or field gives null (and a WARN in the log), never a placeholder icon. */
  private fun iconLoads(reference: String, loader: ClassLoader): Boolean =
    try {
      IconLoader.findIcon(reference, loader) != null
    } catch (e: ProcessCanceledException) {
      throw e
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      LOG.debug("icon $reference did not load", e)
      false
    } catch (e: LinkageError) {
      LOG.debug("icon $reference did not load", e)
      false
    }

  override fun extensionPoint(qualifiedName: String): ExtensionPointInfo? {
    // Application-level first, then project-level (the default project carries every project-level extension point).
    val ep: ExtensionPoint<Any> =
      ApplicationManager.getApplication().extensionArea.getExtensionPointIfRegistered(qualifiedName)
      ?: ProjectManager.getInstance().defaultProject.extensionArea.getExtensionPointIfRegistered(qualifiedName)
      ?: return null
    return ExtensionPointInfo(
      name = qualifiedName,
      dynamic = ep.isDynamic,
    )
  }

  override fun watchExtensionPoints(names: List<String>): ExtensionWatch {
    val parent = Disposer.newDisposable("Monet extension watch")
    val changed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    try {
      for (name in names.distinct()) {
        val onChange = Runnable { changed += name }
        val appPoint = ApplicationManager.getApplication().extensionArea.getExtensionPointIfRegistered<Any>(name)
        if (appPoint != null) {
          appPoint.addChangeListener(onChange, parent)
          continue
        }
        // Project-level: a dynamic load registers the extension in the default project and in every open project, so one
        // listener that sees it is enough. Each project is best-effort: one disposed since the check (its area then refuses) is
        // left unwatched and logged, never a failure of the swap this watch spans.
        val projectManager = ProjectManager.getInstance()
        for (project in (listOf(projectManager.defaultProject) + projectManager.openProjects).distinct()) {
          if (project.isDisposed) continue
          try {
            project.extensionArea.getExtensionPointIfRegistered<Any>(name)?.addChangeListener(onChange, parent)
          }
          catch (e: Exception) {
            if (e is ProcessCanceledException || e is CancellationException) throw e
            LOG.warn("cannot watch the extension point $name in ${project.name}", e)
          }
        }
      }
    }
    catch (e: Throwable) {
      Disposer.dispose(parent)
      throw e
    }
    val closed = AtomicBoolean(false)
    return object : ExtensionWatch {
      override fun unchanged(): List<String> = names.distinct().filter { it !in changed }

      override fun close() {
        if (closed.compareAndSet(false, true)) Disposer.dispose(parent)
      }
    }
  }

  override fun errorsOf(pluginId: String, since: Instant): List<AttributedError> = errors.loadErrorsOf(pluginId, since.toEpochMilli())

  /**
   * The path an error takes to the log tap in 263: the plugin's `LOG.error` (or the platform's, for what a listener threw) goes to
   * the platform's log thread (`AsyncLogKt`), which hands it to the root handlers in order, the tap among them, and the tap keeps
   * it during that call. So this first lets the EDT run what is queued on it (a listener's `invokeLater`), then logs a marker on a
   * category of its own and waits until a handler on that category sees it, within [SETTLE_LIMIT]: once the marker is seen, every
   * record logged before it has been through the root handlers, so the tap has it. When the marker never arrives (a logger that
   * is not the platform's), it polls [errorsOf] every [SETTLE_POLL] until an error is found or the limit has passed.
   */
  override suspend fun settledErrorsOf(pluginId: String, since: Instant): List<AttributedError> {
    val settled = withTimeoutOrNull(SETTLE_LIMIT) {
      withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {}
      logQueueDrained()
    } == true
    if (settled) return errorsOf(pluginId, since)
    val deadline = TimeSource.Monotonic.markNow() + SETTLE_LIMIT
    while (true) {
      val found = errorsOf(pluginId, since)
      if (found.isNotEmpty() || deadline.hasPassedNow()) return found
      delay(SETTLE_POLL)
    }
  }

  /**
   * Logs a marker on [SETTLE_CATEGORY] (its own JUL logger: level ALL, no parent handlers, so nothing reaches `idea.log`) and
   * waits until the handler added for this call sees it. The handler is removed again, so nothing of ours stays on the logger.
   */
  private suspend fun logQueueDrained(): Boolean {
    val jul = java.util.logging.Logger.getLogger(SETTLE_CATEGORY)
    jul.useParentHandlers = false
    jul.level = Level.ALL
    val marker = "monet-settle-${UUID.randomUUID()}"
    val seen = CompletableDeferred<Unit>()
    val handler = object : Handler() {
      override fun publish(record: LogRecord?) {
        if (record?.message == marker) seen.complete(Unit)
      }

      override fun flush() {}

      override fun close() {}
    }
    jul.addHandler(handler)
    try {
      Logger.getInstance(SETTLE_CATEGORY).info(marker)
      return withTimeoutOrNull(SETTLE_LIMIT) { seen.await() } != null
    }
    finally {
      jul.removeHandler(handler)
    }
  }

  override fun ownPluginPath(): Path =
    checkNotNull(OwnPlugin.descriptor()) { "our own plugin's descriptor is not known (not loaded by a plugin class loader)" }.pluginPath

  override fun ownVersion(): String = OwnPlugin.descriptor()?.version ?: "unknown"

  override fun assignUpdateSource(pluginId: String): Boolean {
    requireOursOrCustomization(pluginId)
    if (!PluginUpdateSourceService.isFunctionalitySupported()) return false
    val service = PluginUpdateSourceService.getInstance()
    // Our own plugin follows the dorka repository the user configured; a customization has no server (spec "Monet: its own update source").
    val host = if (pluginId == OWN_PLUGIN_ID) ownUpdateRepository(RepositoryHelper.getCustomPluginRepositoryHosts()) else UPDATE_HOST
    service.setPluginUpdateSourceId(PluginId.getId(pluginId), service.createCustomRepositoryPluginUpdateSourceId(host))
    return true
  }

  override fun availablePluginIds(): Set<String> {
    val ids = LinkedHashSet<String>()
    for (descriptor in PluginManagerCore.getPluginSet().getEnabledModules()) {
      // Loaded but disabled on disk counts as missing: it goes away at the next start.
      if (isDisabled(descriptor.pluginId.idString)) continue
      if (descriptor is PluginMainDescriptor) ids += descriptor.pluginId.idString
      descriptor.pluginAliases.mapTo(ids) { it.idString }
    }
    return ids
  }

  override fun availableModuleNames(): Set<String> =
    PluginManagerCore.getPluginSet().getEnabledModules()
      .filterIsInstance<ContentModuleDescriptor>()
      .filterNot { isDisabled(it.pluginId.idString) }
      .mapTo(LinkedHashSet()) { it.moduleId.name }

  override fun composeEnabled(): Boolean = COMPOSE_PLUGIN_ID in availablePluginIds()

  override fun ideBranch(): String = ApplicationInfo.getInstance().build.baselineVersion.toString()

  override fun collidingIds(actionIds: List<String>, toolWindowIds: List<String>, replacing: String?): List<String> {
    val actionManager = ActionManager.getInstance()
    val ownActions = replacing?.let { (actionManager as? ActionManagerEx)?.getPluginActions(PluginId.getId(it))?.toSet() }.orEmpty()
    val actions = actionIds.distinct().filter { actionManager.getActionOrStub(it) != null && it !in ownActions }

    // Declared tool windows, with the plugins that declare them; and those registered in code in an open project (owner unknown).
    val declaredBy = HashMap<String, MutableSet<String>>()
    for (ep in ToolWindowEP.EP_NAME.extensionList) {
      val id = ep.id ?: continue
      declaredBy.getOrPut(id) { HashSet() } += ep.pluginDescriptor.pluginId.idString
    }
    val registered = ProjectManager.getInstance().openProjects.flatMapTo(HashSet()) { ToolWindowManager.getInstance(it).toolWindowIdSet }
    val toolWindows = toolWindowIds.distinct().filter { id ->
      val owners = declaredBy[id].orEmpty()
      owners.any { it != replacing } || (id in registered && replacing !in owners)
    }
    return actions + toolWindows
  }

  /**
   * Whether [command] copies or unzips a jar of the customization [hash12] ([isJarNameOf]), by its source or its target. Only
   * `getSource()` is public; the target is read from `toString()`, which in 263 is `copy[<source>,<target>]` /
   * `unzip[<source>,<target>]` (the part after the last comma).
   */
  private fun installsJarOf(command: StartupActionScriptManager.ActionCommand, hash12: String): Boolean {
    val source = when (command) {
      is StartupActionScriptManager.CopyCommand -> command.source
      is StartupActionScriptManager.UnzipCommand -> command.source
      else -> return false
    }
    val target = command.toString().removeSuffix("]").substringAfterLast(',', missingDelimiterValue = "")
    return listOf(source, target).any { path -> fileNameOf(path)?.let { isJarNameOf(hash12, it) } == true }
  }

  private fun fileNameOf(path: String): String? =
    try {
      if (path.isBlank()) null else Path.of(path.trim()).fileName?.toString()
    }
    catch (_: InvalidPathException) {
      null
    }

  /**
   * Runs [call] (a method handle of a platform method, bound to all its arguments) on the EDT so that no class of ours is on the
   * EDT's stack while it runs, and returns its result. The platform's install and uninstall turn the file-based index off and on
   * again, and its storages keep the stack of their `close()` (`MMappedFileStorage.closeStackTrace`, a static path from the core
   * class loader through the VFS) for the life of the IDE: a class of ours on that stack pins Monet's class loader, so our own
   * unload never frees it (findings §18.23). So the EDT runs a `FutureTask` of a JDK-made proxy of [call] (hidden frames, as in
   * `PlatformUiQuiescer.initializeActualsOffStack`); only the waiting caller's stack, on another thread, has our frames. Not
   * cancellable once it runs on the EDT, as before.
   */
  private suspend fun onEdtWithoutOurFrames(call: MethodHandle): Any? = withContext(Dispatchers.IO) {
    // The EDT may run it long after it was queued: when the job was cancelled meanwhile (also when our plugin unloads, which
    // cancels the engine's scope), the platform is not called. The check is `Job.isActive` through a method handle too, so it adds
    // no frame of ours either.
    val skipped = Any()
    val guarded = MethodHandles.guardWithTest(
      IS_ACTIVE.bindTo(coroutineContext.job),
      call.asType(MethodType.methodType(Any::class.java)),
      MethodHandles.constant(Any::class.java, skipped),
    )
    val task = FutureTask(MethodHandleProxies.asInterfaceInstance(Callable::class.java, guarded))
    ApplicationManager.getApplication().invokeAndWait(task, ModalityState.nonModal())
    val result = try {
      task.get()
    }
    catch (e: ExecutionException) {
      throw e.cause ?: e
    }
    // Only a call that did not run is a cancellation: one that ran has changed the IDE, and its result must reach the caller.
    if (result === skipped) throw CancellationException("cancelled before the IDE ran it")
    result
  }

  /** Deletes [dir] and everything in it, best effort: a leftover temporary file is logged, never thrown. */
  private fun deleteTree(dir: Path) {
    try {
      Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
    catch (e: java.io.IOException) {
      LOG.warn("cannot delete the temporary folder $dir", e)
    }
    catch (e: java.io.UncheckedIOException) {
      LOG.warn("cannot delete the temporary folder $dir", e)
    }
  }

  private fun isLoadedAtAll(pluginId: String): Boolean =
    PluginManagerCore.isLoaded(PluginId.getId(pluginId))

  private fun loadedDescriptor(pluginId: String): PluginMainDescriptor? {
    val descriptor = PluginManagerCore.getPlugin(PluginId.getId(pluginId)) as? PluginMainDescriptor ?: return null
    return descriptor.takeIf { PluginManagerCore.isLoaded(PluginId.getId(pluginId)) && !isDisabled(pluginId) }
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
    )

  companion object {
    private val HASH12 = Regex("^[0-9a-f]{12}$")

    /**
     * The file name a live install gives the customization build [jar] in the plugins folder: `monet-<hash12>-<sha12>.jar`,
     * `<sha12>` being the first 12 hex digits of the SHA-256 of [jar]'s bytes. A changed build gets a path the IDE's class-loader
     * zip cache has not seen; the same bytes always get the same name.
     */
    fun installedJarName(hash12: String, jar: Path): String = "monet-$hash12-${sha256Hex(Files.readAllBytes(jar)).take(12)}.jar"

    /**
     * Whether [fileName] is a jar name of the customization [hash12]: `monet-<hash12>.jar` (the legacy name, also what every
     * restart-staged install leaves, see [stageForRestart]) or `monet-<hash12>-<12 hex>.jar` ([installedJarName]).
     */
    fun isJarNameOf(hash12: String, fileName: String): Boolean {
      if (fileName == jarName(hash12)) return true
      val prefix = "monet-$hash12-"
      return fileName.startsWith(prefix) && fileName.endsWith(".jar") &&
             HASH12.matches(fileName.substring(prefix.length, fileName.length - ".jar".length))
    }

    /** Lowercase hex of the SHA-256 of [bytes]. */
    private fun sha256Hex(bytes: ByteArray): String =
      MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Our own plugin's id (never a customization's; those start with `com.gafner.monet.c.`). */
    private const val OWN_PLUGIN_ID = "com.gafner.monet"

    /** The Compose UI plugin of 2026.3 (`plugins/platform-compose-plugin`): Compose, Jewel and Skiko modules. */
    private const val COMPOSE_PLUGIN_ID = "com.intellij.modules.compose"

    /** The JUL category of [logQueueDrained]'s marker. */
    private const val SETTLE_CATEGORY = "monet.settle-errors"

    /** How long [settledErrorsOf] waits for the error path to drain, and how often it polls when it cannot tell. */
    private val SETTLE_LIMIT = 1.seconds
    private val SETTLE_POLL = 100.milliseconds

    /**
     * A made-up host nothing serves (spec §6.5, `.invalid` is reserved, RFC 2606): no update is ever found there. Customizations
     * only; our own plugin takes the configured dorka repository ([ownUpdateRepository]).
     */
    private const val UPDATE_HOST = "updates.monet.invalid"

    /** `PluginInstaller.installAndLoadDynamicPlugin(Path, IdeaPluginDescriptorImpl)`, for [onEdtWithoutOurFrames]. */
    private val INSTALL: MethodHandle = MethodHandles.publicLookup().findStatic(
      PluginInstaller::class.java, "installAndLoadDynamicPlugin",
      MethodType.methodType(Boolean::class.javaPrimitiveType, Path::class.java, IdeaPluginDescriptorImpl::class.java),
    )

    /** `PluginInstaller.uninstallDynamicPlugin(PluginMainDescriptor)`, for [onEdtWithoutOurFrames]. */
    private val UNINSTALL: MethodHandle = MethodHandles.publicLookup().findStatic(
      PluginInstaller::class.java, "uninstallDynamicPlugin",
      MethodType.methodType(Boolean::class.javaPrimitiveType, PluginMainDescriptor::class.java),
    )

    /** `Job.isActive`, the guard of [onEdtWithoutOurFrames]. */
    private val IS_ACTIVE: MethodHandle =
      MethodHandles.publicLookup().findVirtual(Job::class.java, "isActive", MethodType.methodType(Boolean::class.javaPrimitiveType))

    /**
     * The plugin ids (main plugins, content modules and their sub-descriptors) whose loaded state differs between [current] and
     * [target]: present in one and not the other. Descriptors are compared by identity, so a plugin replaced by another build of
     * the same id counts as changed.
     */
    private fun changedPluginIds(current: ResolvedPluginSet, target: ResolvedPluginSet): Set<String> {
      val before = current.sortedResolvedDescriptors
      val after = target.sortedResolvedDescriptors
      return ((before - after) + (after - before)).mapTo(LinkedHashSet()) { it.pluginId.idString }
    }

    /** Our own plugin or a customization. */
    private fun isOurs(pluginId: String): Boolean = pluginId == OWN_PLUGIN_ID || pluginId.startsWith(CustomizationId.PLUGIN_ID_PREFIX)

    /** [assignUpdateSource] serves customizations and our own plugin (spec §6.5), nothing else. */
    private fun requireOursOrCustomization(pluginId: String) {
      if (pluginId != OWN_PLUGIN_ID) requireCustomization(pluginId)
    }

    /** The hash12 of a customization plugin id, or null when [pluginId] is not one. */
    private fun customizationOrNull(pluginId: String): String? =
      pluginId.takeIf { it.startsWith(CustomizationId.PLUGIN_ID_PREFIX) }
        ?.removePrefix(CustomizationId.PLUGIN_ID_PREFIX)
        ?.takeIf { HASH12.matches(it) }

    /** The gateway only ever handles customization plugins, never our own plugin or anyone else's. */
    private fun requireCustomization(pluginId: String): String =
      requireNotNull(customizationOrNull(pluginId)) { "$pluginId is not a customization plugin id" }

    private fun jarName(hash12: String): String = "monet-$hash12.jar"
  }
}

/**
 * Asks [loads] with the class loaders a reflective icon [reference] may come from: [core] when nothing is declared; otherwise only
 * the [declared] loaders (plugins or modules) that have the icon's class file, or all of them when none has it. The platform logs
 * a WARN with a stack trace for each loader that lacks the class, so an icon that exists leaves none.
 */
internal fun iconInLoaders(reference: String, declared: List<ClassLoader>, core: ClassLoader, loads: (ClassLoader) -> Boolean): Boolean =
  if (declared.isEmpty()) loads(core) else declared.filter { hasIconClass(reference, it) }.ifEmpty { declared }.any(loads)

/**
 * Whether [loader] has a class file the platform could read [reference]'s field from: the part before the field, with each
 * trailing `.` turned into `$` in turn for nested classes, as the platform tries them. A resource lookup logs nothing.
 */
internal fun hasIconClass(reference: String, loader: ClassLoader): Boolean {
  var name = reference.substringBeforeLast('.', "")
  while (name.isNotEmpty()) {
    if (loader.getResource(name.replace('.', '/') + ".class") != null) return true
    val dot = name.lastIndexOf('.')
    if (dot < 0) return false
    name = name.substring(0, dot) + '$' + name.substring(dot + 1)
  }
  return false
}
