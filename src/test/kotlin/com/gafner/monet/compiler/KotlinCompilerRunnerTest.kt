package com.gafner.monet.compiler

import com.gafner.monet.testing.MonetLightTestCase
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The bundled compiler in its own process on the IDE's JBR (spec §6.2): plain Kotlin, errors with file and line, the Compose
 * transform only through `-Xplugin=`, the declared-only classpath, and the child process killed on cancel and on timeout.
 */
class KotlinCompilerRunnerTest : MonetLightTestCase() {
  private lateinit var locator: CompilerLocator
  private lateinit var runner: KotlinCompilerRunner
  private var requests = 0

  override fun setUp() {
    super.setUp()
    locator = CompilerLocator(ourPluginPath())
    runner = KotlinCompilerRunner(locator)
  }

  fun testLocatorFindsBundledCompiler() {
    val jars = locator.compilerJars()
    assertTrue(jars.isNotEmpty())
    assertTrue(jars.toString(), jars.any { it.name == "kotlin-compiler-embeddable-2.4.21.jar" })
    assertTrue(jars.toString(), jars.all { it.startsWith(ourPluginPath()) })
    assertTrue(jars.toString(), jars.none { it.name.startsWith("kotlin-compose-compiler") })
    assertEquals("kotlin-compose-compiler-plugin-embeddable-2.4.21.jar", locator.composePluginJar().name)
  }

  fun testLocatorThrowsWhenCompilerFolderEmpty() {
    val empty = Files.createTempDirectory(tmpHome, "p").also { it.resolve("compiler").createDirectories() }
    assertContains(assertFailsWith<IllegalStateException> { CompilerLocator(empty).compilerJars() }.message!!, "compiler")
  }

  fun testCompilerNotLoadableFromOurClassloader() {
    assertTrue(ourPluginPath().resolve("compiler/kotlin-compiler-embeddable-2.4.21.jar").exists())
    assertFailsWith<ClassNotFoundException> { ourPluginClassLoader().loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler") }
  }

  fun testCompilesPlainKotlin() {
    run {
      val ok = assertIs<CompileResult.Ok>(runner.compile(req("class A { fun f() = 1 }")))
      assertTrue(ok.classesDir.resolve("A.class").exists())
      println("plain compile: ${ok.millis} ms")
    }
  }

  fun testErrorCarriesFileAndLine() {
    run {
      val e = assertIs<CompileResult.Failed>(runner.compile(req("class A {\n  fun f(): Int = \"x\"\n}"))).errors.single()
      assertEquals("A.kt", Path(e.file).name)
      assertEquals(2, e.line)
    }
  }

  fun testComposeTransformRuns() {
    run {
      val ok = assertIs<CompileResult.Ok>(runner.compile(composeReq()))
      assertTrue(ok.classesDir.walk().any { it.name.startsWith("ComposableSingletons") })
      println("compose compile: ${ok.millis} ms")
    }
  }

  fun testNonComposeCompileDoesNotRunComposePlugin() {
    run {
      // The same Compose sources, with the Compose runtime on the classpath, but compose = false: no -Xplugin, no transform.
      val ok = assertIs<CompileResult.Ok>(runner.compile(composeReq().copy(compose = false)))
      assertTrue(ok.classesDir.walk().any { it.name == "UiKt.class" })
      assertFalse(ok.classesDir.walk().any { it.name.startsWith("ComposableSingletons") })
    }
  }

  /**
   * `SeTargetItemsProvider` lives only in `lib/intellij.platform.searchEverywhere.jar` (module `intellij.platform.searchEverywhere`)
   * of 263.8311.100, in no core jar: it compiles only when the descriptor declares that module.
   */
  fun testUndeclaredOptionalModuleDoesNotCompile() {
    run {
      val src = "import com.intellij.platform.searchEverywhere.providers.target.SeTargetItemsProvider\n" +
                "class A(val p: SeTargetItemsProvider<*>? = null)"
      val undeclared = gw.compileClasspath(listOf("com.intellij.modules.platform"), emptyList())
      val failed = assertIs<CompileResult.Failed>(runner.compile(req(src, undeclared.jars)))
      assertTrue(failed.errors.toString(), failed.errors.any { it.message.contains("SeTargetItemsProvider") })

      val declared = gw.compileClasspath(listOf("com.intellij.modules.platform"), listOf("intellij.platform.searchEverywhere"))
      assertTrue(declared.unresolved.toString(), declared.unresolved.isEmpty())
      assertIs<CompileResult.Ok>(runner.compile(req(src, declared.jars)))
    }
  }

  fun testCancelKillsProcess() {
    run {
      val job = launch { runner.compile(slowReq()) }
      waitUntil(5.seconds) { childJavaWithK2JVMCompilerAlive() }
      job.cancelAndJoin()
      waitUntil(5.seconds) { !childJavaWithK2JVMCompilerAlive() }
    }
  }

  fun testTimeoutKillsAndReportsTimedOut() {
    run {
      val result = runner.compile(slowReq().copy(timeout = 2.seconds))
      assertEquals(CompileResult.TimedOut(2.seconds), result)
      assertFalse(childJavaWithK2JVMCompilerAlive())
    }
  }

  private fun req(source: String, classpath: List<Path> = platformClasspath()): CompileRequest {
    val n = ++requests
    val sources = tmpHome.resolve("src-$n").createDirectories()
    sources.resolve("A.kt").writeText(source)
    return CompileRequest(sources, classpath, tmpHome.resolve("out-$n"), compose = false)
  }

  private fun composeReq(): CompileRequest {
    val n = ++requests
    val sources = tmpHome.resolve("src-$n").createDirectories()
    sources.resolve("Ui.kt").writeText(
      """
      package ui

      import androidx.compose.runtime.Composable

      @Composable
      fun Hello() {}

      // A composable lambda that captures nothing: the Compose transform moves it into ComposableSingletons${'$'}UiKt.
      fun content(): @Composable () -> Unit = { Hello() }
      """.trimIndent()
    )
    val cp = gw.compileClasspath(listOf("com.intellij.modules.platform"), listOf("intellij.libraries.compose.runtime.desktop"))
    assertTrue(cp.unresolved.toString(), cp.unresolved.isEmpty())
    return CompileRequest(sources, cp.jars, tmpHome.resolve("out-$n"), compose = true)
  }

  /** A source big enough that compiling it takes far longer than the 2 s and 5 s the tests wait (about 30 s on an M-series Mac). */
  private fun slowReq(): CompileRequest {
    val n = ++requests
    val sources = tmpHome.resolve("src-$n").createDirectories()
    sources.resolve("Slow.kt").writeText(buildString {
      append("package slow\n")
      repeat(15_000) { i ->
        append("fun f$i(x: Int): List<String> = listOf(x, x + 1, x + 2).map { it * $i }.filter { it % 3 == 0 }")
        append(".map { \"v\" + it }.sortedBy { it.length }\n")
      }
    })
    return CompileRequest(sources, platformClasspath(), tmpHome.resolve("out-$n"), compose = false)
  }

  private fun platformClasspath(): List<Path> = gw.compileClasspath(listOf("com.intellij.modules.platform"), emptyList()).jars
}
