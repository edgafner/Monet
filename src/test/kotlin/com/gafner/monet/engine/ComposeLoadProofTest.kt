package com.gafner.monet.engine

import com.gafner.monet.compiler.CompileRequest
import com.gafner.monet.compiler.CompileResult
import com.gafner.monet.compiler.CompilerLocator
import com.gafner.monet.compiler.KotlinCompilerRunner
import com.gafner.monet.descriptor.COMPOSE_MODULES
import com.gafner.monet.descriptor.DescriptorContext
import com.gafner.monet.descriptor.DescriptorResult
import com.gafner.monet.descriptor.DescriptorRules
import com.gafner.monet.gateway.InstallResult
import com.gafner.monet.gateway.UninstallResult
import com.gafner.monet.snapshot.SnapshotCopier
import com.gafner.monet.snapshot.SnapshotResult
import com.gafner.monet.store.CustomizationId
import com.gafner.monet.testing.MonetLightTestCase
import com.intellij.diagnostic.hprof.action.SystemTempFilenameSupplier
import com.intellij.diagnostic.hprof.analysis.AnalyzeClassloaderReferencesGraph
import com.intellij.diagnostic.hprof.analysis.HProfAnalysis
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.util.MemoryDumpHelper
import com.intellij.util.ref.GCWatcher
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertIs

/**
 * Spec §11's Compose load proof: a customization compiled by our compiler with the Compose compiler plugin, against the
 * declared-only classpath of the fixed Compose/Jewel block (§6.2), packed by [PluginPackager], loads live, its composable really
 * composes and draws (off screen, `ImageComposeScene` of the IDE's bundled Compose), and after the uninstall its class loader is
 * collected. If this cannot pass, the light tier cannot cover Compose recipes (stop and decide).
 *
 * The collection needs two pieces of Compose housekeeping outside the customization, which the engine has to do as well
 * ([initComposeStaticsOutsideTheCustomization], [sendComposeApplyNotifications]); without either, the loader stays reachable
 * (findings §18.21 has both paths from the GC roots).
 */
class ComposeLoadProofTest : MonetLightTestCase() {
  /** The IDE's class loader of Compose (not the customization's). */
  private lateinit var composeLoader: ClassLoader

  override fun setUp() {
    super.setUp()
    testPluginIds += ID
  }

  fun testComposeCustomizationLoadsRendersAndIsCollected() {
    run {
      val jar = buildCompose()
      assertEquals(InstallResult.Loaded, gw.installAndLoad(jar))
      assertComposeComesFromTheIde()
      initComposeStaticsOutsideTheCustomization()
      val red = callRenderOnce()
      println("compose proof: renderOnce() drew $red red pixels of ${SIZE * SIZE}")
      assertTrue("renderOnce() drew nothing", red > 0)

      val loader = GCWatcher.tracking(gw.classLoaderOf(ID)!!)
      assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
      assertNull(gw.loaded(ID))
      sendComposeApplyNotifications()
      if (!loader.tryCollect(10_000)) fail("the customization's class loader was not collected; what holds it:\n" + leakReport())
    }
  }

  /** Snapshot → descriptor rules → declared-only classpath → our compiler with Compose → packager, as the engine will do it. */
  private suspend fun buildCompose(): Path {
    val source = tmpHome.resolve("customizations/${CID.value}").createDirectories()
    source.resolve("plugin.xml").writeText(RAW_XML)
    source.resolve("src/proof/Hello.kt").also { it.parent.createDirectories() }.writeText(HELLO_KT)
    val snapshot = assertIs<SnapshotResult.Ok>(SnapshotCopier().copy(source, tmpHome.resolve("staging/${CID.value}"), CID)).snapshot

    val ctx = DescriptorContext(CID, 1, gw.ideBranch(), gw.availablePluginIds(), gw.availableModuleNames(), gw.composeEnabled())
    val descriptor = DescriptorRules.apply(snapshot.dir.resolve("plugin.xml").readText(), ctx)
    assertIs<DescriptorResult.Ok>(descriptor, descriptor.toString())
    assertEquals(COMPOSE_MODULES, descriptor.declaredModules)

    val cp = gw.compileClasspath(descriptor.declaredPlugins, descriptor.declaredModules)
    assertTrue(cp.unresolved.toString(), cp.unresolved.isEmpty())
    val compiled = KotlinCompilerRunner(CompilerLocator(ourPluginPath()))
      .compile(CompileRequest(snapshot.dir.resolve("src"), cp.jars, tmpHome.resolve("classes"), compose = true))
    assertIs<CompileResult.Ok>(compiled, compiled.toString())
    println("compose proof: compiled in ${compiled.millis} ms")

    val packed = PluginPackager(gw).pack(CID, descriptor, compiled.classesDir, snapshot, tmpHome.resolve("applied"))
    return assertIs<PackResult.Ok>(packed, packed.toString()).jar
  }

  /** Our class is in the customization's loader; Compose itself is the IDE's (the jar does not carry it). No reference is kept. */
  private fun assertComposeComesFromTheIde() {
    val loader = gw.classLoaderOf(ID)!!
    assertSame(loader, loader.loadClass("proof.HelloKt").classLoader)
    val scene = loader.loadClass("androidx.compose.ui.ImageComposeScene")
    assertNotSame(loader, scene.classLoader)
    println("compose proof: ImageComposeScene from ${scene.classLoader}")
  }

  /**
   * Compose's `androidx.compose.ui.Actuals_skikoKt` creates `CancellationException("PostDelayedCancellationException")` in its
   * class initializer and keeps it in a static field. An exception's stack trace holds the classes of its frames, so the code that
   * first touches it stays reachable for the life of the IDE: when that is a customization (here `renderOnce` is the first code in
   * this JVM to draw Compose), its class loader is never collected (findings §18.21). So the class is initialized first, from a
   * stack that holds no customization frame (here the test's own), as the engine has to do before the first Compose customization
   * runs (from a stack with none of our frames either, or our own plugin would be the one pinned).
   */
  private fun initComposeStaticsOutsideTheCustomization() {
    // loadClass does not initialize: it only finds the IDE's loader of Compose through the customization's.
    composeLoader = gw.classLoaderOf(ID)!!.loadClass("androidx.compose.ui.Actuals_skikoKt").classLoader
    Class.forName("androidx.compose.ui.Actuals_skikoKt", true, composeLoader)
  }

  /**
   * `Snapshot.sendApplyNotifications()`, which Compose's `GlobalSnapshotManager` calls after global state writes only while some
   * Compose UI is registered with it. Closing the last scene writes global state (its semantics owners) after its own registration
   * is gone, so those writes stay in the global snapshot's `modified` set, and through the scene's cancelled job (whose
   * `JobCancellationException` stack trace has `renderOnce` in it) they hold the customization's class loader (findings §18.21).
   * The engine has to call it after unloading a Compose customization. Through reflection: the test classpath has no Compose.
   */
  private fun sendComposeApplyNotifications() {
    val companion = Class.forName("androidx.compose.runtime.snapshots.Snapshot", true, composeLoader).getField("Companion").get(null)
    companion.javaClass.getMethod("sendApplyNotifications").invoke(companion)
  }

  /** The IDE's own class loader reference analysis of a fresh heap dump: the paths from GC roots to the customization's loader. */
  private fun leakReport(): String {
    val hprof = tmpHome.resolve("leak.hprof")
    MemoryDumpHelper.captureMemoryDump(hprof.toString())
    return FileChannel.open(hprof, StandardOpenOption.READ).use { channel ->
      val analysis = HProfAnalysis(channel, SystemTempFilenameSupplier()) { context, lists, indicator ->
        AnalyzeClassloaderReferencesGraph(context, lists, ID).analyze(indicator).mainReport.toString()
      }
      analysis.onlyStrongReferences = true
      analysis.includeClassesAsRoots = false
      analysis.setIncludeMetaInfo(false)
      analysis.analyze(EmptyProgressIndicator())
    }
  }

  /** Not suspend and keeps nothing: the class and the loader must not stay reachable from the test's coroutine frame. */
  private fun callRenderOnce(): Int =
    gw.classLoaderOf(ID)!!.loadClass("proof.HelloKt").getMethod("renderOnce").invoke(null) as Int

  private companion object {
    val CID: CustomizationId = CustomizationId.parse("compose-proof")!!
    val ID: String = CID.pluginId
    const val SIZE = 16

    val RAW_XML: String = """
      <idea-plugin>
        <name>Compose proof</name>
        <dependencies>
          <plugin id="com.intellij.modules.platform"/>
          ${COMPOSE_MODULES.joinToString("\n          ") { "<module name=\"$it\"/>" }}
        </dependencies>
      </idea-plugin>
    """.trimIndent()

    val HELLO_KT: String = """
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
        Box(Modifier.fillMaxSize().background(Color.Red))
      }

      /** Composes [Hello] once into a $SIZE x $SIZE off-screen image and counts its red pixels (0 when nothing was drawn). */
      fun renderOnce(): Int {
        val before = compositions
        val image = ImageComposeScene(width = $SIZE, height = $SIZE) { Hello() }.use { it.render() }
        check(compositions > before) { "Hello() was not composed" }
        val bitmap = Bitmap.makeFromImage(image)
        var red = 0
        for (y in 0 until $SIZE) for (x in 0 until $SIZE) if (bitmap.getColor(x, y) == 0xFFFF0000.toInt()) red++
        bitmap.close()
        image.close()
        return red
      }
    """.trimIndent()
  }
}
