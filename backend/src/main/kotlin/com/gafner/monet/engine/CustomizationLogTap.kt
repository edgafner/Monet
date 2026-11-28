package com.gafner.monet.engine

import com.gafner.monet.gateway.AttributedError
import com.gafner.monet.store.CustomizationId
import java.lang.ref.WeakReference
import java.text.MessageFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * A handler on the root `java.util.logging` logger (installed by the engine, removed when it is disposed) that keeps the last
 * [KEEP] records of each customization: those whose logger name, without a leading `#` (the platform's `Logger.getInstance(X::class.java)`
 * names its logger `#X`), names a class that the customization's class loader defined. `CustomizationEngine.errors` returns them.
 *
 * Only strings are kept (message, time, stack text): never a record, a throwable or a class, which would hold the customization's
 * class loader. The loaders themselves are held weakly ([setOwners]). Which logger names belong to whom is cached until the next
 * [setOwners] (the engine calls it after every job). Logging done while a name is being looked up is ignored.
 *
 * In 263 the platform's `JulLogger` hands records to the root handlers on its own log thread (`AsyncLogKt.log`), in order: a
 * record shows up here shortly after the `warn` call returned, not during it.
 */
class CustomizationLogTap : Handler() {
  private class Owner(val id: String, val loader: WeakReference<ClassLoader>)

  @Volatile
  private var owners: List<Owner> = emptyList()

  /** Logger name (without `#`) to the customization id that owns its class, or "" for none. */
  private val ownerOfName = ConcurrentHashMap<String, String>()
  private val kept = ConcurrentHashMap<String, ArrayDeque<AttributedError>>()
  private val looking = ThreadLocal.withInitial { false }

  fun install() {
    Logger.getLogger("").addHandler(this)
  }

  fun uninstall() {
    Logger.getLogger("").removeHandler(this)
    owners = emptyList()
    ownerOfName.clear()
    kept.clear()
  }

  /** The class loaders of the customizations that are loaded now, by customization id. */
  fun setOwners(loaders: Map<CustomizationId, ClassLoader>) {
    owners = loaders.map { (id, loader) -> Owner(id.value, WeakReference(loader)) }
    ownerOfName.clear()
  }

  /** The kept records of [id], oldest first. */
  fun recordsOf(id: CustomizationId): List<AttributedError> {
    val queue = kept[id.value] ?: return emptyList()
    return synchronized(queue) { queue.toList() }
  }

  override fun publish(record: LogRecord?) {
    if (record == null) return
    val current = owners
    if (current.isEmpty() || looking.get()) return
    val name = record.loggerName?.removePrefix("#")?.takeIf { CLASS_NAME.matches(it) } ?: return
    val owner = ownerOfName[name] ?: lookUp(name, current)
    if (owner.isEmpty()) return
    val error = AttributedError(record.instant.toEpochMilli(), messageOf(record), record.thrown?.stackTraceToString() ?: "")
    val queue = kept.computeIfAbsent(owner) { ArrayDeque() }
    synchronized(queue) {
      queue.addLast(error)
      while (queue.size > KEEP) queue.removeFirst()
    }
  }

  override fun flush() {}

  override fun close() {}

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

  /** Whether [loader] itself defined the class [name] (not a parent it delegates to). Never initializes the class. */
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
    const val MAX_NAMES = 10_000
    val CLASS_NAME = Regex("[A-Za-z_$][\\w$]*(\\.[A-Za-z_$][\\w$]*)*")
  }
}
