package com.gafner.monet.engine

import com.gafner.monet.compiler.Compiler
import com.gafner.monet.compiler.CompilerLocator
import com.gafner.monet.compiler.KotlinCompilerRunner
import com.gafner.monet.descriptor.COMPOSE_MODULES
import com.gafner.monet.descriptor.DescriptorRules
import com.gafner.monet.gateway.AttributedError
import com.gafner.monet.gateway.Platform263Gateway
import com.gafner.monet.snapshot.SnapshotCopier
import com.gafner.monet.startup.StartupReconciler
import com.gafner.monet.startup.reconcileReport
import com.gafner.monet.snapshot.TreeHash
import com.gafner.monet.store.AppliedStore
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.CustomizationRecord
import com.gafner.monet.store.IdeStateFile
import com.gafner.monet.store.MonetPaths
import com.gafner.monet.store.MonetPathsService
import com.gafner.monet.store.RecordStore
import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.jetbrains.annotations.TestOnly
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val LOG = logger<CustomizationEngine>()

/** When this IDE process (the JVM) started. A Monet reload keeps the JVM, so every Monet instance of one IDE session sees the same. */
val PROCESS_START: Instant = Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().startTime)

/**
 * The plugin ids of the customizations waiting for a restart that make a live apply wait too (spec item #7): those whose pending
 * mark was written in this IDE process ([AppliedStore.pendingSince] [processStart]), by this Monet instance or an earlier one that
 * the IDE unloaded since. The IDE's startup script still holds their copy commands. A mark of an earlier IDE session does not
 * count: that session's restart ran (and deleted) the script, so nothing of it is pending any more, and the startup check
 * installs its build.
 */
fun pendingThisProcess(applied: AppliedStore, processStart: Instant = PROCESS_START): List<String> =
  applied.pendingSince(processStart).map { it.first.pluginId }

/**
 * One row of `customization_list` (spec 6.4) and of the tool window.
 *
 * @property id the customization id; for an "unknown customization" (a built plugin with our prefix and no record) its plugin id
 * @property state one of "loaded", "restart to apply", "compile failed", "load failed", "disabled",
 *   "switched off in Plugins settings", "needs Apply", "unknown customization", "not applied"
 * @property name the shown name: the record's, else the last report's, else the `<name>` of the source folder's `plugin.xml`
 *   (so a name given to `create` shows at once)
 * @property sourcePath the source folder, or null when there is none (an "unknown customization")
 * @property onInOtherIdes the other IDEs (their config folder names) that have it on
 * @property lastJob the id of its last job that ran to its end in this IDE session, and [lastReport] that job's report
 * @property changedSinceApply the source folder differs from the applied snapshot
 * @property note the record's note (for example "old version still in memory; a restart frees it")
 */
@Serializable
data class CustomizationView(
  val id: String,
  val name: String?,
  val state: String,
  val sourcePath: String?,
  val contributions: List<Contribution>,
  val onInOtherIdes: List<String>,
  val lastJob: String?,
  val lastReport: Report?,
  val changedSinceApply: Boolean,
  val note: String?,
)

/**
 * The engine (spec 6): the one job queue, and everything around it in the running IDE.
 *
 * The pipeline, the lifecycle and the stores are cheap and are built for each job from [MonetPathsService]'s paths of that moment
 * (so a light test's temporary roots apply to every job). The gateway, the UI quiescer, the log tap and the notifier live as long
 * as the service. [cs] is the service's scope: it runs the queue and the pipeline's "was the old version freed" checks, and is
 * cancelled when our plugin unloads.
 *
 * Compose housekeeping (findings §18.21): Compose's statics are initialized off our stack once, when the engine starts and before
 * its first job runs ([PlatformUiQuiescer.warmUpCompose]); `Snapshot.sendApplyNotifications()` follows every uninstall
 * ([PlatformUiQuiescer.afterUninstall]).
 */
@Service(Service.Level.APP)
class CustomizationEngine(private val cs: CoroutineScope) : Disposable {
  /** Declared before [gw], which reads the customizations' load errors from it. */
  private val tap = CustomizationLogTap()

  // The marks are read live on each pre-flight: the store is built from the current paths, as everywhere else in this class.
  private val gw = Platform263Gateway(errors = tap, pendingRestart = { pendingThisProcess(AppliedStore(paths())) })

  /** The engine's own quiescer. Public for Task 23's negative control and the light tests. */
  val uiQuiescer: PlatformUiQuiescer = PlatformUiQuiescer(gw)

  private val notifier = LoadNotifier(disable = { submitDisable(it) }, snapshotOf = ::appliedSnapshotOf)

  /** Located on first use: the compiler folder is under our plugin's folder, which the plugin set knows once we are loaded. */
  private val compiler: Compiler by lazy { KotlinCompilerRunner(CompilerLocator(gw.ownPluginPath())) }

  /** Awaited by every job. Never fails: a failed warm-up only means a Compose build's loader may outlive its unload. */
  private val warmUp = cs.async(CoroutineName("monet-compose-warm-up")) {
    try {
      uiQuiescer.warmUpCompose()
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ProcessCanceledException) throw e
      LOG.warn("the Compose warm-up failed", e)
    }
  }

  private val queue = EngineQueue(cs) { key -> run(key) }

  /** The gates of [holdQueueForTests], by the token in their job's key. */
  private val holds = ConcurrentHashMap<String, Deferred<Unit>>()

  /**
   * Each customization's report from this session's startup check (with its compile errors), for `customization_list` while it
   * has no job of its own yet. Unknown customizations are not in it (their report id is a plugin id).
   */
  private val startupReports = ConcurrentHashMap<CustomizationId, Report>()

  /** The gate of [holdSwapsForTests]; null when applies are not held. */
  private val swapGate = AtomicReference<CompletableDeferred<Unit>?>(null)

  /** The customization whose job runs now, if any: its first build has no record yet when the IDE loads it. */
  @Volatile
  private var runningFor: CustomizationId? = null

  init {
    Disposer.register(this, notifier)
    tap.install()
    refreshTap()
    // The log tap learns a new build's loader as soon as the IDE has loaded it, so the records written during its load are kept
    // even when the pipeline rolls it back right after.
    ApplicationManager.getApplication().messageBus.connect(this).subscribe(
      DynamicPluginListener.TOPIC,
      object : DynamicPluginListener {
        override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) = onLoaded(pluginDescriptor)
      },
    )
  }

  fun submitApply(id: CustomizationId): JobId = queue.submit(JobKey(id, JobKind.APPLY, sourceHash(id)))

  fun submitDisable(id: CustomizationId): JobId = queue.submit(JobKey(id, JobKind.DISABLE, null))

  fun submitEnable(id: CustomizationId): JobId = queue.submit(JobKey(id, JobKind.ENABLE, null))

  fun submitRemove(id: CustomizationId, everywhere: Boolean): JobId = queue.submit(JobKey(id, JobKind.REMOVE, null, everywhere))

  fun submitReconcile(): JobId = queue.submit(JobKey(null, JobKind.RECONCILE, null))

  /** See [EngineQueue.await]. */
  suspend fun await(job: JobId, max: Duration): JobState = queue.await(job, max)

  /** See [EngineQueue.awaitOrNull]: null for a job the queue does not know. */
  suspend fun awaitOrNull(job: JobId, max: Duration): JobState? = queue.awaitOrNull(job, max)

  /**
   * Queues a job that holds the queue until [gate] completes (at most [HOLD_LIMIT]), so a light test knows that the jobs it
   * submits next are still waiting when a tool answers. Unit-test mode only.
   */
  @TestOnly
  fun holdQueueForTests(gate: Deferred<Unit>): JobId {
    check(ApplicationManager.getApplication().isUnitTestMode) { "the queue can only be held in unit-test mode" }
    val token = "hold-${UUID.randomUUID()}"
    holds[token] = gate
    return queue.submit(JobKey(null, JobKind.HOLD, token))
  }

  /** Every source folder and every record of this IDE, then each built plugin with our prefix that has neither. */
  fun list(): List<CustomizationView> {
    val paths = paths()
    val records = records()
    val applied = AppliedStore(paths)
    val ideState = IdeStateFile(paths, ideKey())
    val pending = applied.pending().mapTo(HashSet()) { it.first }
    val ids = (sourceIds(paths) + records.all().mapNotNull { CustomizationId.parse(it.id) }).distinct().sortedBy { it.value }
    val views = ids.map { view(it, records.get(it), paths, ideState, pending) }
    val known = ids.mapTo(HashSet()) { it.pluginId }
    val unknown = gw.installedCustomizations().filter { it.id !in known }.map {
      CustomizationView(
        id = it.id, name = it.name.removePrefix(NAME_PREFIX), state = UNKNOWN, sourcePath = null, contributions = emptyList(),
        onInOtherIdes = emptyList(), lastJob = null, lastReport = null, changedSinceApply = false, note = null,
      )
    }
    return views + unknown
  }

  /**
   * Creates the source folder of [id] with a starter `plugin.xml` named [name] (with the fixed Compose/Jewel block when
   * [compose]) and an empty `src/`. Returns the folder.
   *
   * @throws FileAlreadyExistsException when the folder exists
   * @throws IllegalArgumentException when [name] is blank
   */
  fun create(id: CustomizationId, name: String, compose: Boolean): Path {
    require(name.isNotBlank()) { "the name must not be blank" }
    val paths = paths()
    paths.ensureSecureDir(paths.customizations)
    val dir = paths.customizations.resolve(id.value)
    if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) throw FileAlreadyExistsException(dir.toString())
    paths.ensureSecureDir(dir)
    paths.ensureSecureDir(dir.resolve("src"))
    paths.createSecureFile(dir.resolve("plugin.xml"), starterXml(name.trim(), compose).toByteArray(Charsets.UTF_8))
    return dir
  }

  /**
   * What the IDE attributes to [id] since its last load: the load errors of its last job's report (read by the pipeline right
   * after the load), the load errors the log tap attributed to it since the record's `lastLoadedAt`, and the log records of its
   * classes since then; without duplicates (same time and message), cut to the answer size of [capErrors]. The tap starts with
   * the engine, so errors logged before that (those of the IDE's loads at startup) are not reported.
   */
  fun errors(id: CustomizationId): List<AttributedError> {
    val since = records().get(id)?.lastLoadedAt ?: 0L
    val fromReport = queue.lastResult(id)?.second?.loadErrors.orEmpty()
    val fromLoads = gw.errorsOf(id.pluginId, Instant.ofEpochMilli(since))
    val tapped = tap.recordsOf(id).filter { it.timeMillis >= since }
    return capErrors((fromReport + fromLoads + tapped).distinctBy { it.timeMillis to it.message })
  }

  /** Our own plugin's version, as the IDE's plugin set has it ("unknown" when it does not). */
  fun ownVersion(): String = gw.ownVersion()

  /**
   * Switches hide-before-unload off ([skip]) or on again, for Task 23's negative control.
   *
   * @throws IllegalStateException unless the system property `monet.testBridge` is `true`
   */
  fun setSkipHideForTests(skip: Boolean) {
    check(System.getProperty(TEST_BRIDGE_PROPERTY) == "true") { "hide-before-unload can only be switched off with -D$TEST_BRIDGE_PROPERTY=true" }
    uiQuiescer.skipHideForTests = skip
  }

  /**
   * Holds every apply after its compile and before anything is stored or swapped, until [releaseSwapsForTests] (or our unload, which
   * cancels the waiting job): Task 23's own-unload test unloads Monet while a build waits there, so that build can never load.
   *
   * @throws IllegalStateException unless the system property `monet.testBridge` is `true`
   */
  fun holdSwapsForTests() {
    check(System.getProperty(TEST_BRIDGE_PROPERTY) == "true") { "swaps can only be held with -D$TEST_BRIDGE_PROPERTY=true" }
    swapGate.compareAndSet(null, CompletableDeferred())
  }

  /** Lets the applies held by [holdSwapsForTests] go on. */
  fun releaseSwapsForTests() {
    check(System.getProperty(TEST_BRIDGE_PROPERTY) == "true") { "swaps can only be held with -D$TEST_BRIDGE_PROPERTY=true" }
    swapGate.getAndSet(null)?.complete(Unit)
  }

  /** The [holdSwapsForTests] gate, waited for at most [HOLD_LIMIT] (as [holdQueueForTests]): a forgotten release never wedges the queue. */
  private suspend fun awaitSwapGate() {
    val gate = swapGate.get() ?: return
    if (withTimeoutOrNull(HOLD_LIMIT) { gate.await() } == null) LOG.warn("the test's swap hold timed out after $HOLD_LIMIT; the apply goes on")
  }

  /**
   * Forgets what the engine's gateway staged in this session and the startup check's reports; the light tests' tearDown calls it
   * (the service outlives tests).
   */
  @TestOnly
  fun forgetStagedForTests() {
    gw.forgetStagedForTests()
    startupReports.clear()
  }

  override fun dispose() {
    tap.uninstall()
  }

  private fun onLoaded(descriptor: IdeaPluginDescriptor) {
    val pluginId = descriptor.pluginId.idString
    if (!pluginId.startsWith(CustomizationId.PLUGIN_ID_PREFIX)) return
    val loader = descriptor.pluginClassLoader ?: return
    val candidates = listOfNotNull(runningFor) + records().all().mapNotNull { CustomizationId.parse(it.id) }
    val id = candidates.firstOrNull { it.pluginId == pluginId } ?: return
    // Class lookups: not on the EDT, where the IDE sends this.
    cs.launch(Dispatchers.Default + CoroutineName("monet-log-tap-$id")) { tap.addOwner(id, loader) }
  }

  // ---- jobs ----

  private suspend fun run(key: JobKey): Report {
    if (key.kind == JobKind.HOLD) {
      val gate = key.hash?.let(holds::remove)
      val released = gate == null || withTimeoutOrNull(HOLD_LIMIT) { gate.await() } != null
      return Report(Outcome.LOADED, "", if (released) "the test released the queue" else "the test hold timed out")
    }
    // Before any customization code runs: Compose's statics must not be first touched from a customization's stack.
    warmUp.await()
    val paths = paths()
    val records = records()
    val applied = AppliedStore(paths)
    val ideState = IdeStateFile(paths, ideKey())
    val pipeline = ApplyPipeline(
      gw, compiler, PluginPackager(gw), SnapshotCopier(), records, applied, uiQuiescer, paths, ideState, cs,
      beforeCommit = ::awaitSwapGate,
    )
    val lifecycle = Lifecycle(gw, records, applied, uiQuiescer, paths, ideState, pipeline, Instant::now)
    runningFor = key.id
    // The log tap keeps unowned records only while a job runs (a build's load-time records come before its loader is known).
    tap.startJob()
    val report = try {
      when (key.kind) {
        JobKind.APPLY -> pipeline.apply(requireNotNull(key.id))
        JobKind.DISABLE -> lifecycle.disable(requireNotNull(key.id))
        JobKind.ENABLE -> lifecycle.enable(requireNotNull(key.id))
        JobKind.REMOVE -> lifecycle.remove(requireNotNull(key.id), key.everywhere)
        JobKind.RECONCILE -> {
          val reports = StartupReconciler(gw, records, applied, pipeline, lifecycle, paths).reconcile()
          startupReports.clear()
          for (r in reports) CustomizationId.parse(r.id)?.let { startupReports[it] = r }
          reconcileReport(reports)
        }
        JobKind.HOLD -> error("handled above")
      }
    }
    finally {
      runningFor = null
      tap.endJob()
      refreshTap()
    }
    val id = key.id
    if (key.kind == JobKind.APPLY && id != null && report.outcome == Outcome.LOADED) notifier.loaded(id, report)
    return report
  }

  /** The loaders of the customizations this IDE has records of and that are loaded now, for the log tap. */
  private fun refreshTap() {
    val loaders = LinkedHashMap<CustomizationId, ClassLoader>()
    for (record in records().all()) {
      val id = CustomizationId.parse(record.id) ?: continue
      gw.classLoaderOf(id.pluginId)?.let { loaders[id] = it }
    }
    tap.setOwners(loaders, known = loaders.keys + records().all().mapNotNull { CustomizationId.parse(it.id) } + sourceIds(paths()))
  }

  // ---- views ----

  private fun view(
    id: CustomizationId,
    record: CustomizationRecord?,
    paths: MonetPaths,
    ideState: IdeStateFile,
    pending: Set<CustomizationId>,
  ): CustomizationView {
    val last = queue.lastResult(id)
    // Its own last job first; without one, what this session's startup check found.
    val startup = startupReports[id]
    val report = last?.second ?: startup
    val source = paths.sourceDirOf(id)
    val sourceHash = source?.let(::hashOrNull)
    val contributions = record?.contributions?.map { Contribution(it.kind, it.name, it.runsOnItsOwn) } ?: report?.contributions.orEmpty()
    return CustomizationView(
      id = id.value,
      name = record?.name ?: report?.name ?: source?.let(::nameInSource),
      state = stateOf(id, record, last?.second, id in pending, startup != null),
      sourcePath = source?.toString(),
      contributions = contributions,
      onInOtherIdes = ideState.othersHaving(id.value),
      lastJob = last?.first?.value,
      lastReport = report,
      changedSinceApply = record?.appliedHash != null && sourceHash != null && sourceHash != record.appliedHash,
      note = record?.note,
    )
  }

  /**
   * The state shows what the IDE has now, the last job's failure only when nothing of it is running (spec 6.7: a compile error
   * or a failed load leaves the running version as it is). With no job of its own in this session, the row state this session's
   * startup check wrote ([checkedAtStartup]: `CustomizationRecord.reconcileState`), so a startup "compile failed" or "load failed"
   * shows (spec 6.6).
   */
  private fun stateOf(id: CustomizationId, record: CustomizationRecord?, last: Report?, pending: Boolean, checkedAtStartup: Boolean): String {
    val pluginId = id.pluginId
    val loaded = gw.loaded(pluginId) != null
    return when {
      pending || (!loaded && last?.outcome == Outcome.RESTART_NEEDED) -> "restart to apply"
      record != null && (gw.isDisabled(pluginId) || gw.inPluginSetNotLoaded(pluginId)) -> "switched off in Plugins settings"
      last == null && checkedAtStartup && record?.reconcileState != null -> record.reconcileState
      record != null && !record.wanted -> "disabled"
      loaded -> "loaded"
      last?.outcome == Outcome.COMPILE_FAILED -> "compile failed"
      last?.outcome == Outcome.LOAD_FAILED -> "load failed"
      record != null -> "needs Apply"
      else -> "not applied"
    }
  }

  // ---- helpers ----

  private fun paths(): MonetPaths = service<MonetPathsService>().paths

  private fun records(): RecordStore = service<RecordStore>()

  /** This IDE's key in `~/.monet/state/`: its config folder name, such as `IntelliJIdea2026.3`. */
  private fun ideKey(): String = PathManager.getConfigDir().fileName.toString()

  private fun sourceHash(id: CustomizationId): String? = paths().sourceDirOf(id)?.let(::hashOrNull)

  private fun hashOrNull(dir: Path): String? =
    try {
      TreeHash.of(dir)
    }
    catch (e: IOException) {
      LOG.info("cannot hash $dir", e)
      null
    }

  private fun sourceIds(paths: MonetPaths): List<CustomizationId> = paths.sourceIds()

  /** The `<name>` of [dir]'s `plugin.xml` (a regular file of at most 1 MiB, not a link), or null. */
  private fun nameInSource(dir: Path): String? {
    val xml = dir.resolve("plugin.xml")
    return try {
      if (!Files.isRegularFile(xml, LinkOption.NOFOLLOW_LINKS) || Files.size(xml) > MAX_DESCRIPTOR_BYTES) return null
      DescriptorRules.nameOf(Files.readString(xml))
    }
    catch (e: IOException) {
      LOG.info("cannot read $xml", e)
      null
    }
  }

  private fun appliedSnapshotOf(id: CustomizationId): Path? {
    val hash = records().get(id)?.appliedHash ?: return null
    return AppliedStore(paths()).snapshotDir(id, hash)
  }

  companion object {
    private const val TEST_BRIDGE_PROPERTY = "monet.testBridge"
    private const val NAME_PREFIX = "Customization: "
    private const val UNKNOWN = "unknown customization"
    private const val MAX_DESCRIPTOR_BYTES = 1L shl 20
    private val HOLD_LIMIT = 120.seconds

    fun getInstance(): CustomizationEngine = service()


    /** The starter descriptor of [create]: the name, the platform (and the fixed Compose/Jewel block), an empty extensions block. */
    fun starterXml(name: String, compose: Boolean): String = buildString {
      appendLine("<idea-plugin>")
      appendLine("  <name>${StringUtil.escapeXmlEntities(name)}</name>")
      appendLine("  <dependencies>")
      appendLine("    <plugin id=\"com.intellij.modules.platform\"/>")
      if (compose) COMPOSE_MODULES.forEach { appendLine("    <module name=\"$it\"/>") }
      appendLine("  </dependencies>")
      appendLine("  <extensions defaultExtensionNs=\"com.intellij\">")
      appendLine("  </extensions>")
      appendLine("</idea-plugin>")
    }
  }
}
