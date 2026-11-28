package com.gafner.monet.compiler

import kotlinx.serialization.Serializable
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Compiles a customization's sources (spec §6.2). The implementation is [KotlinCompilerRunner]. */
fun interface Compiler {
  suspend fun compile(req: CompileRequest): CompileResult
}

/**
 * One compile: the Kotlin [sources] (a folder or a file) against [classpath] (the gateway's declared-only compile classpath, core
 * first), classes into [out]. [compose] runs the Compose compiler plugin. The compile is stopped after [timeout] (spec: 120 s).
 */
data class CompileRequest(
  val sources: Path,
  val classpath: List<Path>,
  val out: Path,
  val compose: Boolean,
  val timeout: Duration = 120.seconds,
)

sealed interface CompileResult {
  /** Compiled; the classes are in [classesDir]. [millis] is the wall time of the compiler process. */
  data class Ok(val classesDir: Path, val millis: Long) : CompileResult

  /** The compiler refused the sources (or failed itself); [errors] is never empty. */
  data class Failed(val errors: List<CompileError>) : CompileResult

  /** The compiler was still running [after] the request's time limit and was killed. */
  data class TimedOut(val after: Duration) : CompileResult
}

/**
 * One compiler error. [file] is the path the compiler printed (absolute, as it was given); [line] and [column] are 1-based. An
 * error the compiler reports without a location (an internal failure, a bad argument) has an empty [file] and 0 for both.
 */
@Serializable
data class CompileError(val file: String, val line: Int, val column: Int, val message: String)
