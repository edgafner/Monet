package com.gafner.monet.compiler

/**
 * Reads the compiler's default plain output. Each error starts with a line `path:line:column: error: message`; the compiler
 * follows it with the source line and a caret line, which are skipped. Warnings and every other line are ignored.
 */
object CompilerMessages {
  // Lazy path: a Windows path (`C:\s\A.kt`) has a colon of its own; the first `:<digits>:<digits>: error: ` ends it.
  private val ERROR = Regex("""^(.+?):(\d+):(\d+): error: (.*)$""")

  fun parse(output: String): List<CompileError> =
    output.lineSequence()
      .map { it.trimEnd('\r') }
      .mapNotNull { line ->
        ERROR.matchEntire(line)?.destructured?.let { (file, row, column, message) ->
          CompileError(file, row.toInt(), column.toInt(), message.trim())
        }
      }
      .toList()
}
