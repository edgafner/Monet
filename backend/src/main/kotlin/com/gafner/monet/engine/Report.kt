package com.gafner.monet.engine

import com.gafner.monet.compiler.CompileError
import com.gafner.monet.gateway.AttributedError
import kotlinx.serialization.Serializable

/**
 * How an engine job ended (spec 6.3 step 9, 6.4). Task 19 sends the names as they are. [INTERNAL_ERROR] is a job that failed
 * inside the engine (the runner threw), for any job kind; its report carries the message and the stack.
 */
@Serializable
enum class Outcome {
  LOADED, RESTART_NEEDED, BLOCKED, INVALID, COMPILE_FAILED, LOAD_FAILED, REPLACED, DISABLED, ENABLED, REMOVED, NOT_FOUND,
  INTERNAL_ERROR,
}

/**
 * One thing the descriptor registers: [kind] such as "tool window", "action", "settings page", "listener", [name] its shown
 * name or id. [runsOnItsOwn] is true for what runs without anyone clicking (listeners, startup activities).
 */
@Serializable
data class Contribution(val kind: String, val name: String, val runsOnItsOwn: Boolean)

/**
 * The result of one engine job. The field names are the wire names (`connector/contract/`), so renaming one breaks the
 * connector.
 *
 * @property id the customization id, or "" for a job that has none (reconcile)
 * @property errors compile errors; `file` is relativized to the snapshot before the report leaves the engine
 * @property problems the refused descriptor elements of an [Outcome.INVALID] apply, and other plain findings
 * @property waitingPlugins the other plugins a [Outcome.RESTART_NEEDED] swap would have touched
 * @property oldVersionBack for [Outcome.LOAD_FAILED]: whether the last good build is running again
 * @property loadErrors errors the IDE attributed to the new build, read right after its load
 */
@Serializable
data class Report(
  val outcome: Outcome,
  val id: String,
  val message: String,
  val name: String? = null,
  val contributions: List<Contribution> = emptyList(),
  val errors: List<CompileError> = emptyList(),
  val problems: List<String> = emptyList(),
  val waitingPlugins: List<String> = emptyList(),
  val stack: String? = null,
  val oldVersionBack: Boolean? = null,
  val note: String? = null,
  val loadErrors: List<AttributedError> = emptyList(),
)

/** The id of one engine job. In JSON it is the plain string. */
@Serializable
@JvmInline
value class JobId(val value: String) {
  override fun toString(): String = value
}
