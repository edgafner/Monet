package com.gafner.monet.engine

import com.gafner.monet.descriptor.COMPOSE_MODULES
import com.gafner.monet.descriptor.DescriptorContext
import com.gafner.monet.descriptor.DescriptorResult
import com.gafner.monet.descriptor.DescriptorRules
import com.gafner.monet.snapshot.SnapshotCopier
import com.gafner.monet.snapshot.SnapshotResult
import com.gafner.monet.store.AppliedStore
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.store.CustomizationRecord
import com.gafner.monet.store.MonetPathsService
import com.gafner.monet.store.RecordStore
import com.gafner.monet.testing.MonetLightTestCase
import com.gafner.monet.testing.TestPluginJars
import com.gafner.monet.testing.leakReport
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginXmlPathResolver
import com.intellij.ide.plugins.loadDescriptor
import com.intellij.ide.startup.StartupActionScriptManager
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.util.ref.GCWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.Collections
import java.util.EnumSet
import java.util.function.Consumer
import java.util.logging.Level
import java.util.logging.LogRecord
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The engine service end to end in a light test: the real gateway, the real compiler (from the test sandbox's `compiler/`
 * folder), the real UI quiescer, temp-rooted paths from the base class. Each test applies through [CustomizationEngine]'s queue,
 * as Claude's tools will.
 *
 * The engine is an app service and outlives each test, and so does [RecordStore]: the records are emptied for each test and put
 * back after it.
 */
@OptIn(ExperimentalPathApi::class)
class EngineEndToEndTest : MonetLightTestCase() {
  private val engine: CustomizationEngine get() = CustomizationEngine.getInstance()
  private val records: RecordStore get() = service<RecordStore>()
  private lateinit var savedRecords: RecordStore.State

  /** Fresh copies of Compose's `Actuals_skikoKt`, kept reachable as the platform keeps the real one. */
  private val pinnedCopies = ArrayList<Class<*>>()

  override fun setUp() {
    super.setUp()
    savedRecords = records.state
    records.loadState(RecordStore.State())
  }

  override fun tearDown() {
    try {
      pinnedCopies.clear()
      records.loadState(savedRecords)
    }
    finally {
      super.tearDown()
    }
  }

  fun testCreateApplyChangeDisableRemove() {
    run {
      val id = id("e2e-action")
      val src = engine.create(id, "E2E", compose = false)
      writeAction(src, "monet.e2e.say", "Say One")
      assertLoaded(awaitDone(engine.submitApply(id)))
      assertEquals("Say One", action("monet.e2e.say")!!.templatePresentation.text)

      writeAction(src, "monet.e2e.say", "Say Two")
      assertLoaded(awaitDone(engine.submitApply(id)))
      assertEquals("Say Two", action("monet.e2e.say")!!.templatePresentation.text)

      val loader = GCWatcher.tracking(gw.classLoaderOf(id.pluginId)!!)
      assertEquals(Outcome.DISABLED, awaitDone(engine.submitDisable(id)).outcome)
      assertNull(action("monet.e2e.say"))
      assertEquals(Outcome.REMOVED, awaitDone(engine.submitRemove(id, everywhere = true)).outcome)
      loader.ensureCollectedWithinTimeout(10_000)
    }
  }

  /**
   * Spec 6.6: after an IDE upgrade the startup check rebuilds the applied snapshot; when it no longer compiles, the list shows
   * "compile failed" with the errors, though no job of its own ran in this session.
   */
  fun testStartupCompileFailureShowsInTheList() {
    run {
      val id = id("e2e-startup")
      val src = engine.create(id, "E2E startup", compose = false)
      src.resolve("src").createDirectories().resolve("Broken.kt").writeText("package e2e\n\nfun broken(): Int = \"not an int\"\n")
      // The applied store as an older IDE left it: the snapshot, a jar this IDE cannot use, a record built for branch 253.
      val applied = AppliedStore(service<MonetPathsService>().paths)
      val snapshot = assertIs<SnapshotResult.Ok>(SnapshotCopier().copy(src, applied.newStagingDir(id), id)).snapshot
      val stale = tmpHome.resolve("stale.jar").also { it.writeText("built for another IDE") }
      applied.commit(snapshot, stale)
      applied.setCurrent(id, snapshot.hash)
      records.put(CustomizationRecord(id = id.value, name = "E2E startup", wanted = true, appliedHash = snapshot.hash, builtForBranch = "253"))

      val report = awaitDone(engine.submitReconcile())
      assertEquals(report.toString(), Outcome.LOADED, report.outcome)
      assertTrue(report.problems.toString(), report.problems.any { it.startsWith("${id.value}: COMPILE_FAILED") })
      val row = engine.list().single { it.id == id.value }
      assertEquals("compile failed", row.state)
      assertEquals(Outcome.COMPILE_FAILED, row.lastReport!!.outcome)
      assertTrue(row.lastReport!!.errors.toString(), row.lastReport!!.errors.any { it.file.endsWith("Broken.kt") })
      assertNull(gw.loaded(id.pluginId))
    }
  }

  fun testEditAfterApplyShowsChanged() {
    run {
      val id = id("e2e-changed")
      val src = engine.create(id, "E2E changed", compose = false)
      writeAction(src, "monet.e2e.changed", "Before")
      assertLoaded(awaitDone(engine.submitApply(id)))
      val before = engine.list().single()
      assertEquals("loaded", before.state)
      assertFalse(before.changedSinceApply)

      writeAction(src, "monet.e2e.changed", "After")
      val after = engine.list().single()
      assertEquals(id.value, after.id)
      assertTrue(after.changedSinceApply)
      assertEquals("loaded", after.state)
    }
  }

  fun testThrowingLoadPutsLastGoodBack() {
    run {
      val id = id("e2e-throws")
      val src = engine.create(id, "E2E throws", compose = false)
      writeAction(src, "monet.e2e.throws", "Say One")
      assertLoaded(awaitDone(engine.submitApply(id)))

      // v2's listener throws when the platform instantiates it at load (to send it `pluginLoaded`). The IDE logs that as an
      // error, which in the IDE reaches the root JUL handlers at SEVERE (the engine's log tap among them); here the processor
      // does what the IDE's logger does.
      writeAction(src, "monet.e2e.throws", "Say Two", throwingListener = true)
      val report = LoggedErrorProcessor.executeWith(SevereToRootLogger()).use { awaitDone(engine.submitApply(id)) }
      assertEquals(report.toString(), Outcome.LOAD_FAILED, report.outcome)
      assertEquals(true, report.oldVersionBack)
      assertEquals("Say One", action("monet.e2e.throws")!!.templatePresentation.text)
      assertTrue(report.loadErrors.toString(), report.loadErrors.any { BOOM in it.stack })
      assertTrue(engine.errors(id).toString(), engine.errors(id).any { BOOM in it.stack })
      // v2 logged before it threw, during its load: the log tap learned its loader from the IDE's "plugin loaded" and kept it.
      waitUntil(5.seconds) { engine.errors(id).any { LOAD_TIME_MARKER in it.message } }
    }
  }

  /**
   * Final review I1, with the IDE's real startup script: two "restart needed" applies of different builds, then a prune that
   * deletes the first build. The script must hold exactly one copy of the customization's jar, and its source must exist (a
   * missing source makes the IDE drop the whole script at the next start, other plugins' installs with it).
   */
  fun testTwoRestartNeededAppliesStageOneCopy() {
    run {
      val id = id("e2e-restart-twice")
      val src = engine.create(id, "E2E restart twice", compose = false)
      // Someone else's staged install sits in the script (it must survive our staging and pruning). It no longer makes an
      // apply wait (spec item #7): Monet's own pending mark of an earlier instance does.
      val otherId = id("e2e-restart-other")
      val other = TestPluginJars(tmpHome.resolve("jars")).customization(otherId, "1")
      PluginInstaller.installAfterRestart(loadDescriptor(other, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)!!, other, null, false)
      val store = AppliedStore(service<MonetPathsService>().paths)
      val otherSrc = engine.create(otherId, "E2E restart other", compose = false)
      val otherSnapshot = assertIs<SnapshotResult.Ok>(SnapshotCopier().copy(otherSrc, store.newStagingDir(otherId), otherId)).snapshot
      store.markPending(otherId, store.commit(otherSnapshot, other))

      writeAction(src, "monet.e2e.restart", "One")
      val r1 = awaitDone(engine.submitApply(id))
      assertEquals(r1.toString(), Outcome.RESTART_NEEDED, r1.outcome)
      writeAction(src, "monet.e2e.restart", "Two")
      assertEquals(Outcome.RESTART_NEEDED, awaitDone(engine.submitApply(id)).outcome)
      val applied = AppliedStore(service<MonetPathsService>().paths)
      applied.prune(id, keep = 1)

      val script = PathManager.getStartupScriptDir().resolve(StartupActionScriptManager.ACTION_SCRIPT_FILE)
      val ours = StartupActionScriptManager.loadActionScript(script).filterIsInstance<StartupActionScriptManager.CopyCommand>()
        .filter { Path.of(it.source).fileName.toString() == id.jarName }
      assertEquals(ours.toString(), 1, ours.size)
      assertTrue(ours.single().source, Files.isRegularFile(Path.of(ours.single().source)))
      assertEquals(applied.pending().single { it.first == id }.second, Path.of(ours.single().source))
      // The other plugin's install is still there.
      assertTrue(StartupActionScriptManager.loadActionScript(script).any { other.fileName.toString() in it.toString() })
    }
  }

  /**
   * Final review I1 (spec item #7), through the engine's own wiring and the real gateway: a pending mark of an earlier IDE session
   * (older than this process) does not make an apply wait; the same mark written in this process does.
   */
  fun testOnlyPendingMarksOfThisProcessMakeAnApplyWait() {
    run {
      val id = id("e2e-pending-session")
      val src = engine.create(id, "E2E pending session", compose = false)
      val otherId = id("e2e-pending-other")
      val other = TestPluginJars(tmpHome.resolve("jars")).customization(otherId, "1")
      val paths = service<MonetPathsService>().paths
      val store = AppliedStore(paths)
      val otherSrc = engine.create(otherId, "E2E pending other", compose = false)
      val otherSnapshot = assertIs<SnapshotResult.Ok>(SnapshotCopier().copy(otherSrc, store.newStagingDir(otherId), otherId)).snapshot
      store.markPending(otherId, store.commit(otherSnapshot, other))
      val mark = paths.applied.resolve(otherId.hash12).resolve("pending")
      Files.setLastModifiedTime(mark, FileTime.from(PROCESS_START.minusSeconds(3600)))

      writeAction(src, "monet.e2e.pending", "One")
      assertLoaded(awaitDone(engine.submitApply(id)))

      // The same mark, written in this process: the next apply waits for the restart.
      Files.setLastModifiedTime(mark, FileTime.from(Instant.now()))
      writeAction(src, "monet.e2e.pending", "Two")
      val r = awaitDone(engine.submitApply(id))
      assertEquals(r.toString(), Outcome.RESTART_NEEDED, r.outcome)
      assertContains(r.message, otherId.pluginId)
    }
  }

  /** Final review minor: a customization of resources only (no Kotlin source) compiles nothing and loads. */
  fun testResourcesOnlyCustomizationApplies() {
    run {
      val id = id("e2e-resources-only")
      val src = engine.create(id, "E2E resources only", compose = false)
      src.resolve("plugin.xml").writeText(
        """
        <idea-plugin>
          <name>E2E resources only</name>
          <dependencies><plugin id="com.intellij.modules.platform"/></dependencies>
          <extensions defaultExtensionNs="com.intellij">
            <notificationGroup id="monet.e2e.resources" displayType="BALLOON"/>
          </extensions>
        </idea-plugin>
        """.trimIndent(),
      )
      src.resolve("resources").createDirectories().resolve("note.txt").writeText("only a resource")
      assertLoaded(awaitDone(engine.submitApply(id)))
      assertEquals("only a resource", gw.classLoaderOf(id.pluginId)!!.getResourceAsStream("note.txt")!!.use { String(it.readBytes()) })
    }
  }

  /** Final review I4: an unsafe ~/.monet ends the job with the chmod advice before anything changes. */
  fun testInsecureWorkFolderBlocksTheApply() {
    run {
      val id = id("e2e-insecure")
      val src = engine.create(id, "E2E insecure", compose = false)
      writeAction(src, "monet.e2e.insecure", "Say")
      val work = service<MonetPathsService>().paths.work
      Files.setPosixFilePermissions(work, PosixFilePermissions.fromString("rwxrwxr-x"))
      try {
        val report = awaitDone(engine.submitApply(id))
        assertEquals(report.toString(), Outcome.BLOCKED, report.outcome)
        assertContains(report.message, "~/.monet must be mode 700: run chmod 700 ~/.monet")
        assertNull(gw.loaded(id.pluginId))
        assertNull(records.get(id))
      }
      finally {
        Files.setPosixFilePermissions(work, PosixFilePermissions.fromString("rwx------"))
      }
    }
  }

  fun testReplacedComposeCustomizationIsCollected() {
    run {
      val id = id("e2e-compose")
      val src = engine.create(id, "C", compose = true)
      writeCompose(src, color = "Red")
      assertLoaded(awaitDone(engine.submitApply(id)))
      val red = callRenderOnce(id)
      assertTrue("renderOnce() drew nothing", red > 0)

      val first = GCWatcher.tracking(gw.classLoaderOf(id.pluginId)!!)
      writeCompose(src, color = "Blue")
      assertLoaded(awaitDone(engine.submitApply(id)))
      assertTrue(engine.uiQuiescer.composeWarmedUp)
      if (!first.tryCollect(10_000)) {
        fail("the first build's class loader was not collected; what holds it:\n" + leakReport(id.pluginId, tmpHome.resolve("leak.hprof")))
      }

      assertWarmUpPinsNoneOfTheCallersClasses(id)
    }
  }

  fun testLoadNotificationOffersShowCodeAndDisable() {
    run {
      val seen = captureNotifications()
      val id = id("e2e-notify")
      val src = engine.create(id, "E2E", compose = false)
      writeAction(src, "monet.e2e.notify", "Say", throwingListener = false)
      assertLoaded(awaitDone(engine.submitApply(id)))
      val n = seen.single { it.groupId == LoadNotifier.GROUP_ID }
      assertContains(n.content, "E2E")
      assertContains(n.content, "action")
      assertEquals(listOf("Show code", "Disable"), n.actions.map { it.templateText })
    }
  }

  fun testNotificationsExpireOnDispose() {
    run {
      val seen = captureNotifications()
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val fresh = CustomizationEngine(scope)
      var disposed = false
      try {
        val id = id("e2e-expire")
        val src = fresh.create(id, "E2E expire", compose = false)
        writeAction(src, "monet.e2e.expire", "Say")
        assertLoaded(assertIs<JobState.Done>(fresh.await(fresh.submitApply(id), 50.seconds)).report)
        val created = seen.filter { it.groupId == LoadNotifier.GROUP_ID }
        assertFalse(created.isEmpty())
        assertTrue(created.none { it.isExpired })

        Disposer.dispose(fresh)
        disposed = true
        assertTrue(created.all { it.isExpired })
      }
      finally {
        if (!disposed) Disposer.dispose(fresh)
        scope.cancel()
      }
    }
  }

  fun testCreateWithComposeAddsTheFixedModules() {
    val xml = engine.create(id("c"), "C", compose = true).resolve("plugin.xml").readText()
    COMPOSE_MODULES.forEach { assertContains(xml, it) }
  }

  fun testStarterDescriptorIsValid() {
    for ((value, compose) in listOf("starter-plain" to false, "starter-compose" to true)) {
      val id = id(value)
      val xml = engine.create(id, "Starter <&>", compose).resolve("plugin.xml").readText()
      val ctx = DescriptorContext(id, 1, gw.ideBranch(), gw.availablePluginIds(), gw.availableModuleNames(), gw.composeEnabled())
      val result = DescriptorRules.apply(xml, ctx)
      assertIs<DescriptorResult.Ok>(result, result.toString())
      assertEquals("Starter <&>", result.name)
      assertEquals(if (compose) COMPOSE_MODULES else emptyList(), result.declaredModules)
    }
  }

  fun testErrorsIncludeTappedLogRecords() {
    run {
      val id = id("e2e-logs")
      val src = engine.create(id, "E2E logs", compose = false)
      writeAction(src, "monet.e2e.logs", "Logs", extraSources = mapOf("e2e/Logs.kt" to LOGS_KT))
      assertLoaded(awaitDone(engine.submitApply(id)))

      // The platform's logger hands records to the root handlers on its own log thread (`AsyncLogKt.log`), in order: the other
      // plugin's warning goes first, so once ours has arrived, the other one has been seen as well.
      Logger.getInstance("#com.intellij.openapi.actionSystem.ActionManager").warn(OTHER_MARKER)
      gw.classLoaderOf(id.pluginId)!!.loadClass("e2e.Logs").getMethod("warn").invoke(null)

      waitUntil(5.seconds) { engine.errors(id).any { OUR_MARKER in it.message } }
      val messages = engine.errors(id).map { it.message }
      assertTrue(messages.toString(), messages.none { OTHER_MARKER in it })
    }
  }

  // ---- the "none of ours" part of the Compose warm-up ----

  /**
   * The warm-up's own stack holds none of the caller's classes (findings §18.21). A fresh copy of `Actuals_skikoKt` (kept
   * reachable, as the platform keeps the real one) is initialized through [PlatformUiQuiescer.initializeActualsOffStack], called
   * from a class of a throwaway loader that stands for ours: that loader is collected, and the kept exception's stack names none
   * of its classes and none of Monet's. The control: a second copy initialized from the same kind of class's own stack keeps its
   * loader (the GC check can see a pin).
   */
  private fun assertWarmUpPinsNoneOfTheCallersClasses(id: CustomizationId) {
    val composeLoader = gw.classLoaderOf(id.pluginId)!!.loadClass(PlatformUiQuiescer.ACTUALS).classLoader
    // The static exception exists from 2026.3.1 (263.8311.100) on. 2026.3 (263.7307.200, the platformVersion since 2026-11-30)
    // has neither it nor a static initializer in `Actuals_skikoKt`, so there is no stack to keep and nothing that could pin a
    // caller. The check below then has nothing to measure; the verifier still covers 263.8311.100 (build.gradle.kts).
    val actuals = composeLoader.loadClass(PlatformUiQuiescer.ACTUALS)
    if (actuals.declaredFields.none { it.name == "PostDelayedCancellationException" }) {
      println("compose warm-up: ${PlatformUiQuiescer.ACTUALS} has no static PostDelayedCancellationException in this build; nothing to pin")
      return
    }
    val callerJar = TestPluginJars(tmpHome.resolve("caller")).jar("caller.jar", "<idea-plugin/>", mapOf("w/Caller.java" to CALLER_JAVA))

    val warmed = initializeFreshCopy(callerJar, composeLoader, offStack = true)
    assertTrue(warmed.frames.toString(), warmed.frames.none { it.startsWith("com.gafner.monet.") || it.startsWith("w.") })
    if (!warmed.callerLoader.tryCollect(10_000)) fail("the warm-up's caller is pinned by Compose's static exception: ${warmed.frames}")

    val control = initializeFreshCopy(callerJar, composeLoader, offStack = false)
    assertTrue(control.frames.toString(), "w.Caller" in control.frames)
    assertFalse("the control's caller must stay pinned", control.callerLoader.tryCollect(3_000))
    println("compose warm-up: off-stack frames ${warmed.frames}; control frames ${control.frames}")
  }

  private class Initialized(val callerLoader: GCWatcher, val frames: List<String>)

  /** Not suspend and keeps no reference to the caller's loader: only the [GCWatcher] tracks it. */
  private fun initializeFreshCopy(callerJar: Path, composeLoader: ClassLoader, offStack: Boolean): Initialized {
    val copy = FreshCopyLoader(composeLoader, PlatformUiQuiescer.ACTUALS).loadClass(PlatformUiQuiescer.ACTUALS)
    pinnedCopies += copy
    val loader = URLClassLoader(arrayOf(callerJar.toUri().toURL()), null)
    val caller = loader.loadClass("w.Caller")
    if (offStack) {
      val warmUp = Consumer<Class<*>> { PlatformUiQuiescer.initializeActualsOffStack(it) }
      caller.getMethod("viaWarmUp", Consumer::class.java, Class::class.java).invoke(null, warmUp, copy)
    }
    else {
      caller.getMethod("direct", Class::class.java).invoke(null, copy)
    }
    loader.close()
    val exception = copy.getDeclaredField("PostDelayedCancellationException").apply { isAccessible = true }.get(null) as Throwable
    return Initialized(GCWatcher.tracking(loader), exception.stackTrace.map { it.className })
  }

  /** Defines its own copy of the class [only] from [source]'s bytes; every other class comes from [source]. */
  private class FreshCopyLoader(private val source: ClassLoader, private val only: String) : ClassLoader(source) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
      if (name != only) return super.loadClass(name, resolve)
      synchronized(getClassLoadingLock(name)) {
        findLoadedClass(name)?.let { return it }
        val bytes = source.getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        return defineClass(name, bytes, 0, bytes.size)
      }
    }
  }

  // ---- helpers ----

  private fun id(value: String): CustomizationId = CustomizationId.parse(value)!!.also { testPluginIds += it.pluginId }

  private suspend fun awaitDone(job: JobId): Report = assertIs<JobState.Done>(engine.await(job, 50.seconds), "job $job").report

  private fun assertLoaded(report: Report) = assertEquals(report.toString(), Outcome.LOADED, report.outcome)

  private fun action(id: String): AnAction? = ActionManager.getInstance().getAction(id)

  /** Every notification published on the application bus until the test ends. */
  private fun captureNotifications(): List<Notification> {
    val seen = Collections.synchronizedList(ArrayList<Notification>())
    ApplicationManager.getApplication().messageBus.connect(testRootDisposable).subscribe(
      Notifications.TOPIC,
      object : Notifications {
        override fun notify(notification: Notification) {
          seen += notification
        }
      },
    )
    return seen
  }

  /** Not suspend and keeps nothing: the class and its loader must not stay reachable from the test's coroutine frame. */
  private fun callRenderOnce(id: CustomizationId): Int =
    gw.classLoaderOf(id.pluginId)!!.loadClass("proof.HelloKt").getMethod("renderOnce").invoke(null) as Int

  /**
   * Replaces `plugin.xml` and `src/` of [src] with one action [actionId] (class `e2e.Say`, text [text]); with [throwingListener],
   * also an application listener whose constructor throws.
   */
  private fun writeAction(
    src: Path,
    actionId: String,
    text: String,
    throwingListener: Boolean = false,
    extraSources: Map<String, String> = emptyMap(),
  ) {
    val listener = if (throwingListener) {
      """<applicationListeners><listener class="e2e.Boom" topic="com.intellij.ide.plugins.DynamicPluginListener"/></applicationListeners>"""
    }
    else {
      ""
    }
    src.resolve("plugin.xml").writeText(
      """
      <idea-plugin>
        <name>E2E</name>
        <dependencies><plugin id="com.intellij.modules.platform"/></dependencies>
        <actions><action id="$actionId" class="e2e.Say" text="$text"/></actions>
        $listener
      </idea-plugin>
      """.trimIndent(),
    )
    val sources = buildMap {
      put("e2e/Say.kt", SAY_KT)
      if (throwingListener) put("e2e/Boom.kt", BOOM_KT)
      putAll(extraSources)
    }
    writeSources(src, sources)
  }

  /** Keeps the `plugin.xml` from [CustomizationEngine.create]; `src/` gets Task 11's composable, drawn in [color]. */
  private fun writeCompose(src: Path, color: String) {
    writeSources(src, mapOf("proof/Hello.kt" to helloKt(color)))
  }

  private fun writeSources(src: Path, sources: Map<String, String>) {
    val dir = src.resolve("src")
    dir.deleteRecursively()
    for ((rel, text) in sources) dir.resolve(rel).also { it.parent.createDirectories() }.writeText(text)
  }

  /**
   * Logs an error with a throwable on the root JUL logger at SEVERE, as the IDE's logger does there (the engine's log tap sees it
   * during that call); never rethrows.
   */
  private class SevereToRootLogger : LoggedErrorProcessor() {
    override fun processError(category: String, message: String, details: Array<out String>, t: Throwable?): Set<Action> {
      if (t != null) java.util.logging.Logger.getLogger("").log(LogRecord(Level.SEVERE, message).apply { thrown = t })
      return EnumSet.of(Action.LOG)
    }
  }

  private companion object {
    const val BOOM = "boom from v2"
    const val LOAD_TIME_MARKER = "v2 is loading"
    const val OUR_MARKER = "marker from the customization"
    const val OTHER_MARKER = "warning from another plugin"

    val SAY_KT = """
      package e2e

      import com.intellij.openapi.actionSystem.AnAction
      import com.intellij.openapi.actionSystem.AnActionEvent

      class Say : AnAction() {
        override fun actionPerformed(e: AnActionEvent) {}
      }
    """.trimIndent()

    val BOOM_KT = """
      package e2e

      import com.intellij.ide.plugins.DynamicPluginListener

      class Boom : DynamicPluginListener {
        init {
          com.intellij.openapi.diagnostic.Logger.getInstance(Boom::class.java).warn("$LOAD_TIME_MARKER")
          if (System.nanoTime() != 0L) throw IllegalStateException("$BOOM")
        }
      }
    """.trimIndent()

    val LOGS_KT = """
      package e2e

      import com.intellij.openapi.diagnostic.Logger

      class Logs {
        companion object {
          @JvmStatic
          fun warn() {
            Logger.getInstance(Logs::class.java).warn("$OUR_MARKER")
          }
        }
      }
    """.trimIndent()

    val CALLER_JAVA = """
      package w;

      public class Caller {
        public static void viaWarmUp(java.util.function.Consumer<Class<?>> warmUp, Class<?> c) { warmUp.accept(c); }
        public static void direct(Class<?> c) throws Exception { Class.forName(c.getName(), true, c.getClassLoader()); }
      }
    """.trimIndent()

    fun helloKt(color: String): String = """
      package proof

      import androidx.compose.foundation.background
      import androidx.compose.foundation.layout.Box
      import androidx.compose.foundation.layout.fillMaxSize
      import androidx.compose.runtime.Composable
      import androidx.compose.ui.ImageComposeScene
      import androidx.compose.ui.Modifier
      import androidx.compose.ui.graphics.Color
      import androidx.compose.ui.use
      import org.jetbrains.skia.Bitmap

      private var compositions = 0

      @Composable
      fun Hello() {
        compositions++
        Box(Modifier.fillMaxSize().background(Color.$color))
      }

      /** Composes [Hello] once into a 16 x 16 off-screen image and counts its red pixels. */
      fun renderOnce(): Int {
        val before = compositions
        val image = ImageComposeScene(width = 16, height = 16) { Hello() }.use { it.render() }
        check(compositions > before) { "Hello() was not composed" }
        val bitmap = Bitmap.makeFromImage(image)
        var red = 0
        for (y in 0 until 16) for (x in 0 until 16) if (bitmap.getColor(x, y) == 0xFFFF0000.toInt()) red++
        bitmap.close()
        image.close()
        return red
      }
    """.trimIndent()
  }
}
