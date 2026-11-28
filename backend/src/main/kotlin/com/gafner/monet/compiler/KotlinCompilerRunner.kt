package com.gafner.monet.compiler

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.diagnostic.debug
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.io.path.createDirectories
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Runs the bundled Kotlin compiler (`K2JVMCompiler`) in its own process on the IDE's JBR (spec §6.2), so the compiler never
 * shares a class loader with the IDE. The Compose compiler plugin is passed only as `-Xplugin=`, never on `-cp`.
 *
 * The child process and its descendants are destroyed when the time limit passes and when the calling coroutine is cancelled:
 * `destroy()` first, then `destroyForcibly()` after a grace period. Cancellation is always rethrown.
 */
class KotlinCompilerRunner(private val locator: CompilerLocator) : Compiler {
  override suspend fun compile(req: CompileRequest): CompileResult {
    val command = commandLine(req)
    return withContext(Dispatchers.IO) {
      req.out.createDirectories()
      LOG.debug { "compiling: ${command.commandLineString}" }
      val started = TimeSource.Monotonic.markNow()
      val process = command.createProcess()
      try {
        process.outputStream.close()
        // stderr is merged into stdout (the compiler prints its messages to stderr). Read until EOF, which a killed process gives.
        val output = async { process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } }
        val exitCode = withTimeoutOrNull(req.timeout) { process.onExit().await().exitValue() }
        if (exitCode == null) {
          withContext(NonCancellable) { destroyTree(process) }
          output.await()
          return@withContext CompileResult.TimedOut(req.timeout)
        }
        val millis = started.elapsedNow().inWholeMilliseconds
        val text = output.await()
        if (exitCode == 0) {
          CompileResult.Ok(req.out, millis)
        }
        else {
          LOG.info("compiler exited with $exitCode")
          CompileResult.Failed(CompilerMessages.parse(text).ifEmpty { listOf(unlocatedFailure(text, exitCode)) })
        }
      }
      finally {
        // Cancellation (and any failure) lands here: the compiler must not outlive the request. Nothing is caught, so a
        // CancellationException propagates unchanged after the kill.
        withContext(NonCancellable) { destroyTree(process) }
      }
    }
  }

  /** The compiler command line (spec §6.2; the spike's `build.sh.txt`). */
  internal fun commandLine(req: CompileRequest): GeneralCommandLine {
    val javaHome = locator.javaHome()
    val java = javaHome.resolve("bin").resolve(if (SystemInfo.isWindows) "java.exe" else "java")
    val args = buildList {
      add("-Xmx2g")
      add("-Djava.awt.headless=true")
      // The output is read as UTF-8 whatever the platform's default.
      add("-Dstdout.encoding=UTF-8")
      add("-Dstderr.encoding=UTF-8")
      add("-cp")
      add(locator.compilerJars().joinToString(File.pathSeparator))
      add("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
      add("-no-stdlib")
      add("-no-reflect")
      add("-jdk-home")
      add(javaHome.toString())
      add("-jvm-target")
      add("21")
      if (req.compose) add("-Xplugin=" + locator.composePluginJar())
      if (req.classpath.isNotEmpty()) {
        add("-classpath")
        add(req.classpath.joinToString(File.pathSeparator))
      }
      add("-d")
      add(req.out.toString())
      add(req.sources.toString())
    }
    return GeneralCommandLine(java.toString())
      .withParameters(args)
      .withWorkingDirectory(req.out)
      .withRedirectErrorStream(true)
      // The IDE's own environment, without the variables that would inject JVM options or agents into the compiler's JVM.
      .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
      .withEnvironment(System.getenv().filterKeys { it.uppercase() !in JVM_OPTION_VARIABLES })
  }

  private fun unlocatedFailure(output: String, exitCode: Int): CompileError {
    val lines = output.lines().map { it.trimEnd() }
    val reported = lines.filter { it.startsWith("error: ") || it.startsWith("exception: ") }
    val message = when {
      reported.isNotEmpty() -> reported.joinToString("\n")
      lines.any { it.isNotBlank() } -> lines.filter { it.isNotBlank() }.takeLast(20).joinToString("\n")
      else -> "the compiler exited with code $exitCode"
    }
    return CompileError("", 0, 0, message)
  }

  private companion object {
    val LOG = logger<KotlinCompilerRunner>()
    val GRACE = 3.seconds
    val JVM_OPTION_VARIABLES = setOf("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS")

    /**
     * Destroys [process] and every process below it (listed before the parent goes, since its children are re-parented once it
     * is gone): `destroy()`, then `destroyForcibly()` for whatever is still alive after [GRACE]. Waits for the exit, so the
     * process is reaped when this returns. A process that already exited is left alone. Call in [NonCancellable].
     */
    suspend fun destroyTree(process: Process) {
      val root = process.toHandle()
      val tree = (root.descendants().toList() + root).filter { it.isAlive }
      if (tree.isEmpty()) return
      tree.forEach { it.destroy() }
      val exited = withTimeoutOrNull(GRACE) { tree.forEach { it.onExit().await() } } != null
      if (!exited) {
        tree.filter { it.isAlive }.forEach { it.destroyForcibly() }
        withTimeoutOrNull(GRACE) { tree.forEach { it.onExit().await() } }
      }
      withTimeoutOrNull(GRACE) { process.onExit().await() }
    }
  }
}
