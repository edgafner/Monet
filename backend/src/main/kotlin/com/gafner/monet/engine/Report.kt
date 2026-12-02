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

/** How many errors `customization_errors` answers with at most (the newest), and how many characters of each text it keeps. */
const val MAX_ERRORS: Int = 20
const val MAX_ERROR_TEXT: Int = 8 * 1024

/** The most UTF-8 bytes the texts of one answer may add up to: half of the link's 1 MiB limit, room for JSON escaping. */
const val MAX_ERRORS_BYTES: Int = 512 * 1024

/**
 * [errors] cut for one `customization_errors` answer: the newest [MAX_ERRORS] (oldest first) with each message and stack cut to
 * [MAX_ERROR_TEXT] characters, then, while their texts add up to more than [MAX_ERRORS_BYTES] of UTF-8, without the oldest. A
 * long text keeps its start and its end (a stack's root cause, the last "Caused by:", is at its end), with a note of what was cut.
 */
fun capErrors(errors: List<AttributedError>): List<AttributedError> {
  val cut = errors.sortedBy { it.timeMillis }.takeLast(MAX_ERRORS).mapTo(ArrayDeque()) { e ->
    if (e.message.length <= MAX_ERROR_TEXT && e.stack.length <= MAX_ERROR_TEXT) e
    else e.copy(message = headAndTail(e.message), stack = headAndTail(e.stack))
  }
  fun bytes(e: AttributedError) = e.message.toByteArray(Charsets.UTF_8).size + e.stack.toByteArray(Charsets.UTF_8).size
  var total = cut.sumOf(::bytes)
  while (total > MAX_ERRORS_BYTES && cut.size > 1) total -= bytes(cut.removeFirst())
  return cut.toList()
}

/** [text] when it fits [MAX_ERROR_TEXT]; otherwise its start and its end around a note of how much was cut, [MAX_ERROR_TEXT] in all. */
internal fun headAndTail(text: String): String {
  if (text.length <= MAX_ERROR_TEXT) return text
  val note = "\n\t... ${text.length - MAX_ERROR_TEXT + CUT_NOTE_ROOM} characters cut ...\n"
  val room = MAX_ERROR_TEXT - CUT_NOTE_ROOM
  val head = room / 2
  return text.take(head) + note.take(CUT_NOTE_ROOM) + text.takeLast(room - head)
}

/** Characters [headAndTail] keeps for its note. */
private const val CUT_NOTE_ROOM = 48
