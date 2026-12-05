package com.gafner.monet.engine

import com.gafner.monet.descriptor.COMPOSE_MODULES
import com.gafner.monet.gateway.AttributedError
import com.gafner.monet.gateway.ClasspathResult
import com.gafner.monet.gateway.ExtensionPointInfo
import com.gafner.monet.gateway.ExtensionWatch
import com.gafner.monet.gateway.InstallResult
import com.gafner.monet.gateway.PlatformGateway
import com.gafner.monet.gateway.PluginInfo
import com.gafner.monet.gateway.Preflight
import com.gafner.monet.gateway.UninstallResult
import com.gafner.monet.store.CustomizationId
import kotlinx.coroutines.delay
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.time.Duration

/**
 * A [PlatformGateway] without an IDE. Installed jars are real files in [pluginsDir]; [readDescriptor] parses the jar's real
 * `META-INF/plugin.xml`, so the real `PluginPackager` read-back works. [log] is shared with a [FakeUiQuiescer] when a test needs
 * the order of UI and swap calls together.
 */
class FakePlatformGateway(private val pluginsDir: Path, private val log: MutableList<String> = mutableListOf()) : PlatformGateway {
  /** Only `"install"` and `"uninstall"`, in call order (a rollback's install counts). */
  val swapCalls: List<String> get() = _swapCalls
  private val _swapCalls = ArrayList<String>()

  /** Every call as `"<method>:<plugin id>"`; a jar argument is recorded by its descriptor's id. */
  val calls: List<String> get() = _calls
  private val _calls = ArrayList<String>()

  val extensionPoints: MutableMap<String, ExtensionPointInfo> = listOf(
    "com.intellij.toolWindow", "com.intellij.applicationService", "com.intellij.projectService",
    "com.intellij.applicationConfigurable", "com.intellij.projectConfigurable", "com.intellij.postStartupActivity",
    "com.intellij.statusBarWidgetFactory", "com.intellij.notificationGroup",
  ).associateWithTo(LinkedHashMap()) { ExtensionPointInfo(it, true) }

  var reasonCannotLoad: String? = null
  var preflight: Preflight = Preflight.Clear
  /**
   * When set, [preflight] first does what the real gateway's first check does (spec item #7): anything [stagedByUs] or named by
   * this (the engine reads the applied store's pending marks here) makes it RestartNeeded. When null, [preflight] answers
   * [preflight] alone. Read on each call; a [restartedGateway] does not keep it.
   */
  var pendingRestart: (() -> List<String>)? = null
  var preflightDelay: Duration = Duration.ZERO
  /** Returned by every [uninstall] while set (NEEDS_RESTART changes nothing). */
  var uninstallResult: UninstallResult? = null
  /** Returned (once) by the next [installAndLoad] instead of loading. */
  var nextInstall: InstallResult? = null
  var installDelay: Duration = Duration.ZERO
  /** Runs when [uninstall] starts. */
  var onUninstall: () -> Unit = {}
  /** When true, the class loader of an uninstalled version stays strongly referenced here. */
  var oldLoaderStaysReachable: Boolean = false
  /** When set, [readDescriptor] reports this id instead of the jar's. */
  var readBackIdOverride: String? = null
  /** Returned by [collidingIds]. */
  var collidingIds: List<String> = emptyList()
  /** Returned as [ClasspathResult.unresolved] by [compileClasspath]. */
  var unresolved: List<String> = emptyList()
  /** Attached to the id of the next [installAndLoad], whatever it returns; [errorsOf] returns them until the next install or uninstall. */
  var nextInstallErrors: List<AttributedError> = emptyList()
  /** Backs [isDisabled]. A disabled id not loaded is only copied in by [installAndLoad], which answers Disabled (as 263 does). */
  val disabledIds: MutableSet<String> = HashSet()
  /**
   * When true, the next load that succeeds registers none of its extensions: no open [watches] sees a change (so the pipeline's
   * verify fails); used once.
   */
  var nextLoadMissesExtensions: Boolean = false
  /** Extension point names no load ever changes: every [watches] entry keeps them in [ExtensionWatch.unchanged]. */
  val neverRegistered: MutableSet<String> = HashSet()

  /** Every watch [watchExtensionPoints] opened, in order. */
  val watches: List<FakeWatch> get() = _watches
  private val _watches = ArrayList<FakeWatch>()

  /** A watch on [names]; a successful load marks the extension names its descriptor declares as changed while it is open. */
  class FakeWatch(val names: List<String>) : ExtensionWatch {
    val changed: MutableSet<String> = LinkedHashSet()
    var closed: Boolean = false
      private set

    override fun unchanged(): List<String> = names.distinct().filter { it !in changed }

    override fun close() {
      closed = true
    }
  }
  /** Runs when [preflight] starts; may throw. */
  var onPreflight: () -> Unit = {}
  /** Runs when [installAndLoad] starts, before the copy; may throw. */
  var onInstall: () -> Unit = {}
  /** Runs when [settledErrorsOf] starts; may throw. */
  var onSettledErrors: () -> Unit = {}
  /** Backs [inPluginSetNotLoaded]. */
  val inPluginSetNotLoaded: MutableSet<String> = HashSet()
  /** Added to [installedCustomizations] (a built plugin nobody here made: an "unknown customization"). */
  val extraInstalled: MutableList<PluginInfo> = ArrayList()

  /** Thrown by every [unstage] while set (the action script cannot be written); nothing is taken back then. */
  var unstageFailure: java.io.IOException? = null
  /** Thrown by every [assignUpdateSource] while set. */
  var assignUpdateSourceFailure: RuntimeException? = null

  /**
   * The IDE's startup action script as 263 keeps it for our installs: [stageForRestart] APPENDS a copy of its jar (the platform
   * never replaces an earlier one), [unstage] removes every copy of that id's jar name.
   */
  val scriptCopies: List<Path> get() = _scriptCopies
  private val _scriptCopies = ArrayList<Path>()

  /** The jar passed to the last [installAndLoad]. */
  val lastInstalledJar: Path? get() = _lastInstalledJar
  private var _lastInstalledJar: Path? = null
  val lastPreflightReplacing: String? get() = _lastPreflightReplacing
  private var _lastPreflightReplacing: String? = null

  private val loadedPlugins = LinkedHashMap<String, PluginInfo>()
  private val loaders = HashMap<String, ClassLoader>()
  private val keptLoaders = ArrayList<ClassLoader>()
  private val staged = LinkedHashSet<String>()
  private val errors = HashMap<String, List<AttributedError>>()

  private fun record(method: String, arg: String) {
    _calls += "$method:$arg"
  }

  private fun swap(what: String) {
    _swapCalls += what
    log += what
  }

  override fun readDescriptor(jar: Path): PluginInfo? = parse(jar)?.let { info -> readBackIdOverride?.let { info.copy(id = it) } ?: info }

  override fun loaded(pluginId: String): PluginInfo? {
    record("loaded", pluginId)
    return loadedPlugins[pluginId]
  }

  override fun classLoaderOf(pluginId: String): ClassLoader? {
    record("classLoaderOf", pluginId)
    return loaders[pluginId]
  }

  override fun isDisabled(pluginId: String): Boolean {
    record("isDisabled", pluginId)
    return pluginId in disabledIds
  }

  override fun inPluginSetNotLoaded(pluginId: String): Boolean {
    record("inPluginSetNotLoaded", pluginId)
    return pluginId in inPluginSetNotLoaded
  }

  override fun reasonCannotLoad(jar: Path): String? {
    record("reasonCannotLoad", idOf(jar))
    return reasonCannotLoad
  }

  override fun reasonCannotUnload(pluginId: String): String? {
    record("reasonCannotUnload", pluginId)
    return null
  }

  override suspend fun uninstall(pluginId: String): UninstallResult {
    record("uninstall", pluginId)
    swap("uninstall")
    onUninstall()
    errors.remove(pluginId)
    uninstallResult?.let { if (it == UninstallResult.NEEDS_RESTART) return it }
    val jar = jarPath(pluginId)
    val wasLoaded = loadedPlugins.remove(pluginId) != null
    val wasThere = Files.deleteIfExists(jar) || wasLoaded
    loaders.remove(pluginId)?.let { if (oldLoaderStaysReachable) keptLoaders += it }
    return uninstallResult ?: if (wasThere) UninstallResult.UNINSTALLED else UninstallResult.NOT_INSTALLED
  }

  override suspend fun installAndLoad(jar: Path): InstallResult {
    val info = requireNotNull(parse(jar)) { "cannot read the descriptor in $jar" }
    record("installAndLoad", info.id)
    swap("install")
    _lastInstalledJar = jar
    errors[info.id] = nextInstallErrors
    nextInstallErrors = emptyList()
    delay(installDelay)
    onInstall()
    nextInstall?.let { result ->
      nextInstall = null
      if (result == InstallResult.Disabled) copyIn(jar, info.id)
      return result
    }
    if (info.id in loadedPlugins) return InstallResult.NeedsRestart("an older version is still loaded")
    if (info.id in disabledIds) {
      copyIn(jar, info.id)
      return InstallResult.Disabled
    }
    val installed = copyIn(jar, info.id)
    val missing = nextLoadMissesExtensions
    nextLoadMissesExtensions = false
    if (!missing) {
      val registered = extensionNamesOf(jar) - neverRegistered
      for (watch in _watches) if (!watch.closed) watch.changed += registered
    }
    loadedPlugins[info.id] = info.copy(path = installed)
    loaders[info.id] = URLClassLoader(arrayOf(installed.toUri().toURL()), null)
    return InstallResult.Loaded
  }

  override fun stageForRestart(jar: Path, replacing: String?) {
    val id = idOf(jar)
    record("stageForRestart", id)
    staged += id
    _scriptCopies.add(jar)
  }

  override fun stagedByUs(): List<String> = staged.toList()

  /** Takes [pluginId] off the staged list; true when it was on it. */
  override fun unstage(pluginId: String): Boolean {
    record("unstage", pluginId)
    unstageFailure?.let { throw it }
    val name = jarPath(pluginId).fileName.toString()
    _scriptCopies.removeAll { it.fileName.toString() == name }
    return staged.remove(pluginId)
  }

  override fun deleteUnloadedJar(pluginId: String): Boolean {
    record("deleteUnloadedJar", pluginId)
    if (pluginId in loadedPlugins) return false
    return Files.deleteIfExists(jarPath(pluginId))
  }

  override fun installedJar(pluginId: String): Path? {
    record("installedJar", pluginId)
    return jarPath(pluginId).takeIf { Files.isRegularFile(it) }
  }

  override fun installedCustomizations(): List<PluginInfo> {
    val jars = if (Files.isDirectory(pluginsDir)) Files.newDirectoryStream(pluginsDir, "monet-*.jar").use { s -> s.mapNotNull { parse(it) } } else emptyList()
    return (jars + extraInstalled).sortedBy { it.id }
  }

  /**
   * The same IDE after a restart: the same [pluginsDir] files, [disabledIds] and [extraInstalled]; nothing loaded, nothing staged,
   * empty call lists, default answers. Every installed id in [disabledIds] is also in [inPluginSetNotLoaded] (263 keeps the
   * descriptor of a plugin it found disabled at startup, findings §18.20). With [loadInstalled], every other installed jar the
   * IDE can read is loaded, as the IDE does at startup; without it, none is (the IDE refused them).
   */
  fun restartedGateway(loadInstalled: Boolean = false): FakePlatformGateway {
    val fresh = FakePlatformGateway(pluginsDir)
    fresh.disabledIds += disabledIds
    fresh.extraInstalled += extraInstalled
    if (Files.isDirectory(pluginsDir)) {
      val jars = Files.newDirectoryStream(pluginsDir, "monet-*.jar").use { it.toList() }.sorted()
      for (jar in jars) {
        val pluginId = CustomizationId.PLUGIN_ID_PREFIX + jar.fileName.toString().removePrefix("monet-").removeSuffix(".jar")
        if (pluginId in disabledIds) {
          fresh.inPluginSetNotLoaded += pluginId
        }
        else if (loadInstalled) {
          val info = parse(jar)?.takeIf { it.id == pluginId } ?: continue
          fresh.loadedPlugins[pluginId] = info
          fresh.loaders[pluginId] = URLClassLoader(arrayOf(jar.toUri().toURL()), null)
        }
      }
    }
    return fresh
  }

  override fun pluginsDir(): Path = pluginsDir

  override suspend fun preflight(newJar: Path, replacing: String?): Preflight {
    val id = idOf(newJar)
    record("preflight", id)
    _lastPreflightReplacing = replacing
    onPreflight()
    require(replacing != null || id !in loadedPlugins) { "$id is loaded: pass its plugin id as replacing" }
    delay(preflightDelay)
    pendingRestart?.let { marks ->
      val waiting = (stagedByUs() + marks()).distinct()
      if (waiting.isNotEmpty()) return Preflight.RestartNeeded(waiting, "customizations are already waiting for the next restart: ${waiting.joinToString()}")
    }
    return preflight
  }

  /** The reflective icon references this fake IDE has. */
  val knownIcons: MutableSet<String> = mutableSetOf("AllIcons.Toolwindows.ToolWindowPalette", "AllIcons.Nodes.Plugin")

  override fun iconLookup(declaredPlugins: List<String>, declaredModules: List<String>): (String) -> Boolean {
    record("iconLookup", (declaredPlugins + declaredModules).joinToString(","))
    return { it in knownIcons }
  }

  override fun compileClasspath(declaredPlugins: List<String>, declaredModules: List<String>): ClasspathResult {
    record("compileClasspath", (declaredPlugins + declaredModules).joinToString(","))
    return ClasspathResult(emptyList(), unresolved)
  }

  override fun extensionPoint(qualifiedName: String): ExtensionPointInfo? {
    record("extensionPoint", qualifiedName)
    return extensionPoints[qualifiedName]
  }

  override fun watchExtensionPoints(names: List<String>): ExtensionWatch {
    record("watchExtensionPoints", names.joinToString(","))
    return FakeWatch(names).also { _watches += it }
  }

  override fun errorsOf(pluginId: String, since: Instant): List<AttributedError> {
    record("errorsOf", pluginId)
    return errors[pluginId].orEmpty()
  }

  override fun assignUpdateSource(pluginId: String): Boolean {
    record("assignUpdateSource", pluginId)
    assignUpdateSourceFailure?.let { throw it }
    return true
  }

  /** The errors of [errorsOf]: here they are attached synchronously, so nothing has to settle. */
  override suspend fun settledErrorsOf(pluginId: String, since: Instant): List<AttributedError> {
    record("settledErrorsOf", pluginId)
    onSettledErrors()
    return errors[pluginId].orEmpty()
  }

  override fun ownPluginPath(): Path = pluginsDir.resolveSibling("monet-plugin")

  override fun ownVersion(): String = "1.0.0-test"

  override fun availablePluginIds(): Set<String> = setOf("com.intellij", "com.intellij.modules.platform", "com.intellij.modules.compose")

  override fun availableModuleNames(): Set<String> = COMPOSE_MODULES.toSet()

  override fun composeEnabled(): Boolean = true

  override fun ideBranch(): String = "263"

  override fun collidingIds(actionIds: List<String>, toolWindowIds: List<String>, replacing: String?): List<String> {
    record("collidingIds", replacing.toString())
    return collidingIds
  }

  private fun jarPath(pluginId: String): Path =
    pluginsDir.resolve("monet-${pluginId.removePrefix(CustomizationId.PLUGIN_ID_PREFIX)}.jar")

  private fun copyIn(jar: Path, pluginId: String): Path {
    Files.createDirectories(pluginsDir)
    return Files.copy(jar, jarPath(pluginId), StandardCopyOption.REPLACE_EXISTING)
  }

  private fun idOf(jar: Path): String = parse(jar)?.id ?: "?"

  /** The jar's real `META-INF/plugin.xml`: id, version and name. */
  private fun parse(jar: Path): PluginInfo? {
    val root = descriptorRoot(jar) ?: return null
    fun text(tag: String) = root.getElementsByTagName(tag).item(0)?.textContent?.trim().orEmpty()
    return PluginInfo(text("id"), text("version"), text("name"), jar)
  }

  /** The qualified names of the extensions the jar's `META-INF/plugin.xml` registers. */
  private fun extensionNamesOf(jar: Path): Set<String> {
    val root = descriptorRoot(jar) ?: return emptySet()
    val extensions = LinkedHashSet<String>()
    val blocks = root.getElementsByTagName("extensions")
    for (i in 0 until blocks.length) {
      val block = blocks.item(i) as Element
      val ns = block.getAttribute("defaultExtensionNs")
      var c = block.firstChild
      while (c != null) {
        if (c is Element) extensions += "$ns.${c.tagName}"
        c = c.nextSibling
      }
    }
    return extensions
  }

  private fun descriptorRoot(jar: Path): Element? {
    if (!Files.isRegularFile(jar)) return null
    val bytes = try {
      ZipFile(jar.toFile()).use { zip -> zip.getEntry("META-INF/plugin.xml")?.let { e -> zip.getInputStream(e).use { it.readBytes() } } }
    }
    catch (_: java.io.IOException) {
      null
    } ?: return null
    return DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().parse(ByteArrayInputStream(bytes)).documentElement
  }
}
