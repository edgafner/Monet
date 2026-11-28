package com.gafner.monet.engine

import com.gafner.monet.gateway.AttributedError
import com.gafner.monet.store.CustomizationId
import com.intellij.openapi.progress.ProcessCanceledException
import java.lang.ref.WeakReference
import java.text.MessageFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.coroutines.cancellation.CancellationException

/**
 * A handler on the root `java.util.logging` logger (installed by the engine, removed when it is disposed) that keeps the last
 * [KEEP] records of each customization: those whose logger name, without a leading `#` (the platform's `Logger.getInstance(X::class.java)`
 * names its logger `#X`), names a class that the customization's class loader defined. `CustomizationEngine.errors` returns them.
 *
 * Only strings are kept (message, time, stack text, each cut at [MAX_TEXT] characters): never a record, a throwable or a class,
 * which would hold the customization's class loader. The loaders themselves are held weakly. Which logger names belong to whom is
 * cached until the owners change. Logging done while a name is being looked up is ignored.
 *
 * Records written while a build loads come before the engine knows its loader: while a job runs ([startJob] to [endJob]) the
 * last [RECENT] records that had no owner are kept as well, and [addOwner] (the engine calls it when the IDE says the build is
 * loaded) takes the new build's out of them. So a build that is rolled back right after its load still has its load-time
 * records. Outside a job no unowned record is kept, and a record is dropped before any name check or formatting when there are
 * no owners: the handler sees every record the IDE logs.
 *
 * In 263 the platform's `JulLogger` hands records to the root handlers on its own log thread (`AsyncLogKt.log`), in order: a
 * record shows up here shortly after the `warn` call returned, not during it.
 */
class CustomizationLogTap : Handler() {
  private class Owner(val id: String, val loader: WeakReference<ClassLoader>)

  /** A record nobody owned when it came, by its logger name without `#`. */
  private class Unowned(val name: String, val error: AttributedError)

  @Volatile
  private var owners: List<Owner> = emptyList()

  /** Logger name (without `#`) to the customization id that owns its class, or "" for none. */
  private val ownerOfName = ConcurrentHashMap<String, String>()
  private val kept = ConcurrentHashMap<String, ArrayDeque<AttributedError>>()
  /** Guarded by itself. */
  private val recent = ArrayDeque<Unowned>()
  private val looking = ThreadLocal.withInitial { false }

  /** Whether a job runs, so unowned records are kept in [recent]. */
  @Volatile
  private var collectingRecent = false

  fun install() {
    Logger.getLogger("").addHandler(this)
  }

  fun uninstall() {
    Logger.getLogger("").removeHandler(this)
    owners = emptyList()
    ownerOfName.clear()
    kept.clear()
    synchronized(recent) { recent.clear() }
  }

  /**
   * The class loaders of the customizations that are loaded now, by customization id; the kept records of every id not in
   * [known] (the customizations this IDE still has) are dropped.
   */
  fun setOwners(loaders: Map<CustomizationId, ClassLoader>, known: Set<CustomizationId>) {
    owners = loaders.map { (id, loader) -> Owner(id.value, WeakReference(loader)) }
    ownerOfName.clear()
    val keep = known.mapTo(HashSet()) { it.value }
    kept.keys.retainAll(keep)
  }

  /**
   * Adds [loader] (a build of [id] that the IDE has just loaded) to the owners, and moves the recent unowned records whose class
   * it defined to [id]'s records. Does class lookups: not on the EDT.
   */
  fun addOwner(id: CustomizationId, loader: ClassLoader) {
    owners = owners.filterNot { it.id == id.value } + Owner(id.value, WeakReference(loader))
    ownerOfName.clear()
    val candidates = synchronized(recent) { recent.toList() }
    val ours = candidates.map { it.name }.distinct().filterTo(HashSet()) { definedBy(it, loader) }
    if (ours.isEmpty()) return
    val moved = synchronized(recent) {
      val taken = recent.filter { it.name in ours }
      recent.removeAll { it.name in ours }
      taken
    }
    for (record in moved) keep(id.value, record.error)
  }

  /**
   * A job starts: unowned records are kept from now on. What an earlier job left in [recent] is dropped (its [addOwner], which
   * the engine launches when the IDE says a build loaded, has had the whole of that job to take its records).
   */
  fun startJob() {
    synchronized(recent) { recent.clear() }
    collectingRecent = true
  }

  /** The job ended: no more unowned records are kept (those kept stay until the next [startJob], for a late [addOwner]). */
  fun endJob() {
    collectingRecent = false
  }

  /** The kept records of [id], oldest first. */
  fun recordsOf(id: CustomizationId): List<AttributedError> {
    val queue = kept[id.value] ?: return emptyList()
    return synchronized(queue) { queue.toList() }
  }

  override fun publish(record: LogRecord?) {
    if (record == null || looking.get()) return
    val current = owners
    val collecting = collectingRecent
    // Nothing could keep it: no name check, no formatting (this runs for every record the IDE logs).
    if (current.isEmpty() && !collecting) return
    val name = record.loggerName?.removePrefix("#")?.takeIf { CLASS_NAME.matches(it) } ?: return
    val owner = if (current.isEmpty()) "" else ownerOfName[name] ?: lookUp(name, current)
    if (owner.isEmpty() && !collecting) return
    val error = AttributedError(
      record.instant.toEpochMilli(),
      messageOf(record).take(MAX_TEXT),
      (record.thrown?.stackTraceToString() ?: "").take(MAX_TEXT),
    )
    if (owner.isNotEmpty()) {
      keep(owner, error)
      return
    }
    synchronized(recent) {
      recent.addLast(Unowned(name, error))
      while (recent.size > RECENT) recent.removeFirst()
    }
  }

  override fun flush() {}

  override fun close() {}

  private fun keep(owner: String, error: AttributedError) {
    val queue = kept.computeIfAbsent(owner) { ArrayDeque() }
    synchronized(queue) {
      queue.addLast(error)
      while (queue.size > KEEP) queue.removeFirst()
    }
  }

  private fun lookUp(name: String, current: List<Owner>): String {
    looking.set(true)
    try {
      val owner = current.firstOrNull { definedBy(name, it.loader.get()) }?.id ?: ""
      if (ownerOfName.size >= MAX_NAMES) ownerOfName.clear()
      ownerOfName[name] = owner
      return owner
    }
    finally {
      looking.set(false)
    }
  }

  /**
   * Whether [loader] itself defined the class [name] (not a parent it delegates to). Never initializes the class. A handler must
   * not throw: a lookup that fails in any way (a loader of a build unloaded meanwhile may refuse) is "no".
   */
  private fun definedBy(name: String, loader: ClassLoader?): Boolean {
    if (loader == null) return false
    return try {
      Class.forName(name, false, loader).classLoader === loader
    }
    catch (_: ClassNotFoundException) {
      false
    }
    catch (_: LinkageError) {
      false
    }
    catch (e: RuntimeException) {
      if (e is ProcessCanceledException || e is CancellationException) throw e
      false
    }
  }

  private fun messageOf(record: LogRecord): String {
    val message = record.message ?: return ""
    val params = record.parameters
    if (params.isNullOrEmpty()) return message
    return try {
      MessageFormat.format(message, *params)
    }
    catch (_: IllegalArgumentException) {
      message
    }
  }

  private companion object {
    const val KEEP = 200
    const val RECENT = 500
    const val MAX_NAMES = 10_000
    /** Characters kept of a message and of a stack text. */
    const val MAX_TEXT = 8 * 1024
    val CLASS_NAME = Regex("[A-Za-z_$][\\w$]*(\\.[A-Za-z_$][\\w$]*)*")
  }
}
