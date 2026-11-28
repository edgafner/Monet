package com.gafner.monet.gateway

import com.gafner.monet.store.CustomizationId
import com.intellij.diagnostic.DialogAppender
import com.intellij.diagnostic.MessagePool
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
import com.intellij.ide.plugins.PluginUtil
import com.intellij.ide.plugins.PluginXmlPathResolver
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
import com.intellij.openapi.extensions.impl.ExtensionPointImpl
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.updateSettings.impl.PluginUpdateSourceService
import com.intellij.openapi.wm.ToolWindowEP
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.buildData.productInfo.ProductInfoLayoutItemKind
import com.intellij.platform.ide.productInfo.IdeProductInfo
import com.intellij.util.lang.ZipFilePool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.annotations.TestOnly
import java.io.IOException
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandleProxies
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.Field
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val LOG = logger<Platform263Gateway>()

/**
 * The map field `pool` (jar path to cached jar) of the class-loader zip cache [poolClass] or one of its superclasses, or null when it
 * has none: the one place the gateway knows the private shape of 263's `ZipFilePoolImpl` (findings §18.23). Public for the light
 * test that pins that shape.
 */
fun poolMapField(poolClass: Class<*>): Field? =
  generateSequence(poolClass) { it.superclass }
    .firstNotNullOfOrNull { c -> c.declaredFields.firstOrNull { it.name == "pool" && Map::class.java.isAssignableFrom(it.type) } }

/**
 * Drops [jar] from the class-loader zip cache [pool] (see [poolMapField]), so the next class loader that reads that path reads the
 * file as it is now. True when it was dropped (or was not cached); false, with a warning, when [pool] is not the shape this code
 * knows. Public for the light test that pins it (light tests run without the IDE's cache, findings §18.23).
 */
fun dropFromClassLoaderPool(pool: ZipFilePool, jar: Path): Boolean {
  val field = poolMapField(pool.javaClass)
  if (field == null) {
    LOG.warn("the IDE's class-loader zip cache (${pool.javaClass.name}) has no map field 'pool': a re-applied customization would run its previous classes")
    return false
  }
  try {
    field.isAccessible = true
    val map = field.get(pool) as MutableMap<*, *>
    val target = jar.toAbsolutePath().normalize()
    val keys = map.keys.filter { it is Path && it.toAbsolutePath().normalize() == target }
    for (key in keys) map.remove(key)
    if (keys.isNotEmpty()) LOG.info("dropped $target from the IDE's class-loader zip cache")
    return true
  }
  catch (e: ReflectiveOperationException) {
    LOG.warn("cannot drop $jar from the IDE's class-loader zip cache: a re-applied customization would run its previous classes", e)
    return false
  }
  catch (e: RuntimeException) {
    if (e is ProcessCanceledException || e is CancellationException) throw e
    LOG.warn("cannot drop $jar from the IDE's class-loader zip cache: a re-applied customization would run its previous classes", e)
    return false
  }
}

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

  override fun inPluginSetNotLoaded(pluginId: String): Boolean {
    requireCustomization(pluginId)
    val descriptor = PluginManagerCore.getPlugin(PluginId.getId(pluginId)) as? PluginMainDescriptor ?: return false
    // A build for another IDE branch (left from before an IDE upgrade) is in the set too, but only as the incompatible jar the IDE
    // refused at startup: it is not a disabled plugin, and the startup check replaces it live (findings §18.23).
    return !PluginManagerCore.isLoaded(descriptor) && !PluginManagerCore.isIncompatible(descriptor)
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
      // so deleting the file is all an uninstall means.
      val jar = installedJar(pluginId) ?: return UninstallResult.NOT_INSTALLED
      Files.deleteIfExists(jar)
      return UninstallResult.UNINSTALLED
    }
    // Loaded but already disabled on disk (pending a restart): 263 unloads it and deletes the jar, but keeps the descriptor in
    // its plugin set, because its unload removes a plugin from the set only when the plugin is not disabled. That stale
    // descriptor later collides with a fresh install of the same id. So the flag is lifted for the unload and put back after,
    // all inside one EDT block: the id is enabled on disk only while the synchronous uninstall call runs, never while this
    // coroutine waits for the EDT.
    val id = PluginId.getId(pluginId)
    val disabledWhileLoaded = withContext(Dispatchers.EDT) { PluginManagerCore.isLoaded(descriptor) && isDisabled(pluginId) }
    // Unload (when loaded), then delete the jar; false means the IDE scheduled the delete for the next start instead.
    val done = if (!disabledWhileLoaded) {
      onEdtWithoutOurFrames(UNINSTALL.bindTo(descriptor)) as Boolean
    }
    else {
      // Rare (a restart is pending anyway): this path keeps the flag change and the uninstall in one EDT block, with our frame on
      // the EDT's stack while it runs.
      withContext(Dispatchers.EDT) {
        val lifted = PluginManagerCore.isLoaded(descriptor) && isDisabled(pluginId)
        if (lifted) PluginEnabler.HEADLESS.enableById(setOf(id))
        try {
          PluginInstaller.uninstallDynamicPlugin(descriptor)
        }
        finally {
          if (lifted) PluginEnabler.HEADLESS.disableById(setOf(id))
        }
      }
    }
    // The deleted jar's cached copy would otherwise stay mapped for the rest of the session (findings §18.23).
    if (done) evictFromClassLoaderPool(descriptor.pluginPath)
    return if (done) UninstallResult.UNINSTALLED else UninstallResult.NEEDS_RESTART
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
    // The installed copy keeps the file name of every earlier build of this id: the IDE's class-loader zip cache must not hand the
    // new class loader the old build's classes (findings §18.23).
    if (!evictFromClassLoaderPool(pluginsDir().resolve(jar.fileName.toString()))) {
      return InstallResult.NeedsRestart("the IDE's class-loader cache cannot be cleared for ${jar.fileName}: restart to load the new version")
    }
    val ok = onEdtWithoutOurFrames(MethodHandles.insertArguments(INSTALL, 0, jar, descriptor)) as Boolean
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

  /** Forgets [stagedByUs] without touching the IDE's startup script (the light tests' tearDown deletes that). */
  @TestOnly
  fun forgetStagedForTests() {
    synchronized(staged) { staged.clear() }
  }

  override fun unstage(pluginId: String): Boolean {
    val hash12 = requireNotNull(customizationOrNull(pluginId)) { "not a customization id: $pluginId" }
    val name = jarName(hash12)
    val script = PathManager.getStartupScriptDir().resolve(StartupActionScriptManager.ACTION_SCRIPT_FILE)
    // The platform's own writers (addActionCommand and friends) are static synchronized on the class: same lock, no lost command.
    val removed = synchronized(StartupActionScriptManager::class.java) {
      if (!Files.isRegularFile(script)) return@synchronized false
      val commands = StartupActionScriptManager.loadActionScript(script)
      val kept = commands.filterNot { installsJarNamed(it, name) }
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
    val jar = installedJar(pluginId) ?: return false
    return Files.deleteIfExists(jar)
  }

  override fun installedJar(pluginId: String): Path? {
    val hash12 = customizationOrNull(pluginId) ?: return null
    val jar = pluginsDir().resolve(jarName(hash12))
    return jar.takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
  }

  override fun installedCustomizations(): List<PluginInfo> {
    val dir = pluginsDir()
    if (!Files.isDirectory(dir)) return emptyList()
    val jars = Files.newDirectoryStream(dir, "monet-*.jar").use { s -> s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) } }
    return jars.mapNotNull { jar ->
      // Only `monet-<hash12>.jar` of the id the descriptor declares: any other name is not one of ours as we install them.
      readDescriptor(jar)?.takeIf { info -> customizationOrNull(info.id)?.let(::jarName) == jar.fileName.toString() }
    }.sortedBy { it.id }
  }

  override fun pluginsDir(): Path = PathManager.getPluginsDir()

  override suspend fun preflight(newJar: Path, replacing: String?): Preflight = withContext(Dispatchers.Default) {
    val newDescriptor = requireNotNull(loadMainDescriptor(newJar)) { "the IDE cannot read the plugin descriptor in $newJar" }
    val newId = newDescriptor.pluginId.idString
    requireCustomization(newId)
    replacing?.let(::requireCustomization)
    require(replacing != null || !isLoadedAtAll(newId)) { "$newId is loaded: pass its plugin id as replacing" }

    // Quick checks first: anything already waiting for a restart means this swap waits for it too.
    val staged = stagedByUs()
    if (staged.isNotEmpty()) {
      return@withContext Preflight.RestartNeeded(staged, "customizations are already staged for the next restart: ${staged.joinToString()}")
    }
    pendingStartupActions()?.let { return@withContext Preflight.RestartNeeded(emptyList(), it) }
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
      else addPlugin(descriptor)
    }
    for (name in declaredModules) {
      val module = pluginSet.findEnabledModule(PluginModuleId.getId(name, PluginModuleId.JETBRAINS_NAMESPACE))
      if (module == null || isDisabled(module.pluginId.idString)) unresolved += name else addModule(module)
    }
    val (present, missing) = jars.partition { Files.exists(it) }
    if (missing.isNotEmpty()) LOG.warn("compile classpath: ${missing.size} jar(s) named by the IDE do not exist: ${missing.joinToString()}")
    return ClasspathResult(present, unresolved.distinct())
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
      beanOrInterface = (ep as? ExtensionPointImpl<*>)?.className ?: "",
      declaredBy = ep.pluginDescriptor.pluginId.idString,
    )
  }

  override fun errorsOf(pluginId: String, since: Instant): List<AttributedError> {
    val id = PluginId.getId(pluginId)
    val sinceMillis = since.toEpochMilli()
    return MessagePool.getInstance().getFatalErrors(true, true)
      .filter { it.date.time >= sinceMillis && PluginUtil.getInstance().findPluginId(it.throwable) == id }
      .map { message ->
        val t = message.throwable
        AttributedError(message.date.time, message.message ?: t.message ?: t.javaClass.name, message.throwableText)
      }
  }

  /**
   * The path an error takes to the pool in 263: the plugin's `LOG.error` (or the platform's, for what a listener threw) goes to
   * the platform's log thread (`AsyncLogKt`), which hands it to the root handlers in order; the error appender (`DialogAppender`)
   * then adds it to the pool from a coroutine of its own. So this first lets the EDT run what is queued on it (a listener's
   * `invokeLater`), then logs a marker on a category of its own and waits until a handler on that category sees it (every record
   * logged before it has reached the root handlers then), then waits for the appender's and the pool's pending jobs, all
   * within [SETTLE_LIMIT]. When the marker never arrives (a logger that is not the platform's), it polls the pool every
   * [SETTLE_POLL] until an error is found or the limit has passed.
   */
  override suspend fun settledErrorsOf(pluginId: String, since: Instant): List<AttributedError> {
    val settled = withTimeoutOrNull(SETTLE_LIMIT) {
      withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {}
      if (!logQueueDrained()) return@withTimeoutOrNull false
      for (handler in java.util.logging.Logger.getLogger("").handlers) (handler as? DialogAppender)?.awaitPendingJobs()
      MessagePool.getInstance().awaitPendingJobs()
      true
    } == true
    if (settled) return errorsOf(pluginId, since)
    val deadline = TimeSource.Monotonic.markNow() + SETTLE_LIMIT
    while (true) {
      val errors = errorsOf(pluginId, since)
      if (errors.isNotEmpty() || deadline.hasPassedNow()) return errors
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
    checkNotNull(PluginManagerCore.getPlugin(PluginId.getId(OWN_PLUGIN_ID))) { "our own plugin $OWN_PLUGIN_ID is not in the plugin set" }.pluginPath

  override fun ownVersion(): String = PluginManagerCore.getPlugin(PluginId.getId(OWN_PLUGIN_ID))?.version ?: "unknown"

  override fun assignUpdateSource(pluginId: String): Boolean {
    requireOursOrCustomization(pluginId)
    if (!PluginUpdateSourceService.isFunctionalitySupported()) return false
    val service = PluginUpdateSourceService.getInstance()
    service.setPluginUpdateSourceId(PluginId.getId(pluginId), service.createCustomRepositoryPluginUpdateSourceId(UPDATE_HOST))
    return true
  }

  override fun updateSourceOf(pluginId: String): String? =
    PluginUpdateSourceService.getInstance().getPluginUpdateSourceId(PluginId.getId(pluginId))?.presentableName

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
   * Whether [command] copies or unzips a file named [name], by its source or its target. Only `getSource()` is public; the target
   * is read from `toString()`, which in 263 is `copy[<source>,<target>]` / `unzip[<source>,<target>]` (the part after the last comma).
   */
  private fun installsJarNamed(command: StartupActionScriptManager.ActionCommand, name: String): Boolean {
    val source = when (command) {
      is StartupActionScriptManager.CopyCommand -> command.source
      is StartupActionScriptManager.UnzipCommand -> command.source
      else -> return false
    }
    val target = command.toString().removeSuffix("]").substringAfterLast(',', missingDelimiterValue = "")
    return fileNameOf(source) == name || fileNameOf(target) == name
  }

  private fun fileNameOf(path: String): String? =
    try {
      if (path.isBlank()) null else Path.of(path.trim()).fileName?.toString()
    }
    catch (_: InvalidPathException) {
      null
    }

  /** Why the IDE's startup action script makes a restart pending, or null when it has no commands. */
  private fun pendingStartupActions(): String? {
    val script = PathManager.getStartupScriptDir().resolve(StartupActionScriptManager.ACTION_SCRIPT_FILE)
    return try {
      val commands = StartupActionScriptManager.loadActionScript(script)
      if (commands.isEmpty()) null else "the IDE has ${commands.size} install or delete action(s) waiting for the next restart"
    }
    catch (e: IOException) {
      LOG.info("cannot read the startup action script $script", e)
      "the IDE's startup action script cannot be read, so a restart may be pending"
    }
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

  /**
   * Drops [jar] from the zip cache every plugin class loader reads its jars through (`ZipFilePool.PATH_CLASSLOADER_POOL`; in 263 a
   * `ZipFilePoolImpl` that keeps each opened jar by its path for the whole session and has no call to forget one). A customization
   * is always installed as the same `monet-<hash12>.jar`, so without this the class loader of a new build is handed the old build's
   * cached jar and runs the old classes (findings §18.23, seen only in a real IDE: light tests run without that cache). The entry's
   * old copy stays reachable from the old class loader as long as that lives, and only from it. True when there is nothing to drop
   * (no such cache) or it was dropped; false, with a warning, when the cache is not the shape this code knows, so the caller can
   * refuse a live load instead of loading stale classes.
   */
  private fun evictFromClassLoaderPool(jar: Path): Boolean {
    val pool = ZipFilePool.PATH_CLASSLOADER_POOL ?: return true
    return dropFromClassLoaderPool(pool, jar)
  }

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

    /** Our own plugin's id (never a customization's; those start with `com.gafner.monet.c.`). */
    const val OWN_PLUGIN_ID = "com.gafner.monet"

    /** The Compose UI plugin of 2026.3 (`plugins/platform-compose-plugin`): Compose, Jewel and Skiko modules. */
    const val COMPOSE_PLUGIN_ID = "com.intellij.modules.compose"

    /** The JUL category of [logQueueDrained]'s marker. */
    const val SETTLE_CATEGORY = "monet.settle-errors"

    /** How long [settledErrorsOf] waits for the error path to drain, and how often it polls when it cannot tell. */
    val SETTLE_LIMIT = 1.seconds
    val SETTLE_POLL = 100.milliseconds

    /** A made-up host nothing serves (spec §6.5, `.invalid` is reserved, RFC 2606): no update is ever found there. */
    const val UPDATE_HOST = "updates.monet.invalid"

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
    fun changedPluginIds(current: ResolvedPluginSet, target: ResolvedPluginSet): Set<String> {
      val before = current.sortedResolvedDescriptors
      val after = target.sortedResolvedDescriptors
      return ((before - after) + (after - before)).mapTo(LinkedHashSet()) { it.pluginId.idString }
    }

    /** Our own plugin or a customization. */
    fun isOurs(pluginId: String): Boolean = pluginId == OWN_PLUGIN_ID || pluginId.startsWith(CustomizationId.PLUGIN_ID_PREFIX)

    /** [assignUpdateSource] serves customizations and our own plugin (spec §6.5), nothing else. */
    fun requireOursOrCustomization(pluginId: String) {
      if (pluginId != OWN_PLUGIN_ID) requireCustomization(pluginId)
    }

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

/**
 * The IDE's own jar layout from its `product-info.json`, with paths resolved against the IDE home: the core jars (the boot class
 * path, `launch[0].bootClassPathJarNames` under `<home>/lib`) and the jars of every bundled plugin and content module.
 */
private class BundledLayout(val coreJars: List<Path>, val pluginJars: Map<String, List<Path>>, val moduleJars: Map<String, List<Path>>) {
  companion object {
    fun read(): BundledLayout {
      val info = IdeProductInfo.getInstance().currentProductInfo
      val home = Path.of(PathManager.getHomePath())
      val lib = home.resolve("lib")
      val core = info.launch.firstOrNull()?.bootClassPathJarNames.orEmpty().map { lib.resolve(it) }
      val plugins = HashMap<String, List<Path>>()
      val modules = HashMap<String, List<Path>>()
      for (item in info.layout) {
        if (item.classPath.isEmpty()) continue
        val paths = item.classPath.map { home.resolve(it) }
        when (item.kind) {
          ProductInfoLayoutItemKind.plugin -> plugins[item.name] = paths
          ProductInfoLayoutItemKind.moduleV2, ProductInfoLayoutItemKind.productModuleV2 -> modules[item.name] = paths
          ProductInfoLayoutItemKind.pluginAlias -> {}
        }
      }
      return BundledLayout(core, plugins, modules)
    }
  }
}
