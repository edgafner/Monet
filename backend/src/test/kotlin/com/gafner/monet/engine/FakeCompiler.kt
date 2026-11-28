package com.gafner.monet.engine

import com.gafner.monet.compiler.CompileRequest
import com.gafner.monet.compiler.CompileResult
import com.gafner.monet.compiler.Compiler
import java.nio.file.Files

/** A [Compiler] that runs nothing. By default it answers [CompileResult.Ok] with an empty classes folder. */
class FakeCompiler : Compiler {
  var calls: Int = 0
  /** Returned (once) by the next compile. */
  var next: CompileResult? = null
  /** Answers (once) the next compile, before [next]. */
  var respond: ((CompileRequest) -> CompileResult)? = null
  /** Thrown (once) by the next compile. */
  var throwNext: Exception? = null

  val lastRequest: CompileRequest? get() = _lastRequest
  private var _lastRequest: CompileRequest? = null

  override suspend fun compile(req: CompileRequest): CompileResult {
    calls++
    _lastRequest = req
    throwNext?.let { throwNext = null; throw it }
    respond?.let { respond = null; return it(req) }
    next?.let { next = null; return it }
    Files.createDirectories(req.out)
    return CompileResult.Ok(req.out, 1)
  }
}
