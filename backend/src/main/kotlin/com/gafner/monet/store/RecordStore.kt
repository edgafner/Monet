package com.gafner.monet.store

import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.util.xmlb.annotations.OptionTag

/** One kind of thing a customization contributes (an action, a theme, ...) and whether it works without the rest. */
data class ContributionState(@JvmField @OptionTag val kind: String = "", @JvmField @OptionTag val name: String = "", @JvmField @OptionTag val runsOnItsOwn: Boolean = false)

/**
 * What this IDE knows about one customization: whether it is wanted, which build is applied and for which IDE branch,
 * and whether it was seen installed at the last look. Every property has a default so the platform can rebuild it.
 */
data class CustomizationRecord(
  @JvmField @OptionTag val id: String = "",
  @JvmField @OptionTag val name: String? = null,
  @JvmField @OptionTag val wanted: Boolean = false,
  @JvmField @OptionTag val appliedHash: String? = null,
  @JvmField @OptionTag val builtForBranch: String? = null,
  @JvmField @OptionTag val lastSeenInstalled: Boolean = false,
  @JvmField @OptionTag val version: Int = 0,
  @JvmField val contributions: List<ContributionState> = emptyList(),
  @JvmField @OptionTag val note: String? = null,
  @JvmField @OptionTag val lastLoadedAt: Long = 0,
  @JvmField @OptionTag val reconcileState: String? = null,
)

/**
 * The per-IDE records, kept in the IDE's non-roamable file (each IDE has its own: another IDE's customizations are not this one's).
 *
 * Every change goes through `updateState` so concurrent writers never lose an update. Works without an Application
 * (plain unit tests build it with `RecordStore()`).
 */
@Service(Service.Level.APP)
@State(name = "MonetRecords", storages = [Storage(StoragePathMacros.NON_ROAMABLE_FILE)])
class RecordStore : SerializablePersistentStateComponent<RecordStore.State>(State()) {
  /**
   * @property versions the last version handed out per customization id; separate from [records] so counting never creates
   *   a record and removing a record never makes a version go backwards.
   * @property linkAllowed `null`: never asked, or "Not now" (serve `/v1/state` only); `false`: switched off (server stopped,
   *   run file removed); `true`: allowed.
   */
  data class State(
    @JvmField val records: Map<String, CustomizationRecord> = emptyMap(),
    @JvmField val versions: Map<String, Int> = emptyMap(),
    @JvmField @OptionTag val linkAllowed: Boolean? = null,
  )

  fun get(id: CustomizationId): CustomizationRecord? = state.records[id.value]

  /** Stores [r] under its id. Throws [IllegalArgumentException] when that id is not a valid customization id. */
  fun put(r: CustomizationRecord) {
    require(CustomizationId.parse(r.id) != null) { "not a customization id: '${r.id}'" }
    updateState { it.copy(records = it.records + (r.id to r)) }
  }

  /**
   * Atomically replaces the record of [id] with [transform] of it, only when it exists and [predicate] holds for it as it is at
   * that moment. Returns whether it changed. Both functions may run more than once (the update retries on a concurrent change),
   * so they must be pure. [transform] must keep the id.
   */
  fun updateIf(id: String, predicate: (CustomizationRecord) -> Boolean, transform: (CustomizationRecord) -> CustomizationRecord): Boolean {
    var changed = false
    updateState { state ->
      val current = state.records[id]
      if (current == null || !predicate(current)) {
        changed = false
        state
      }
      else {
        val next = transform(current)
        require(next.id == id) { "updateIf must keep the id '$id', not '${next.id}'" }
        changed = true
        state.copy(records = state.records + (id to next))
      }
    }
    return changed
  }

  fun remove(id: CustomizationId) {
    updateState { it.copy(records = it.records - id.value) }
  }

  fun all(): List<CustomizationRecord> = state.records.values.toList()

  /** Raises the version counter of [id] by one and returns it (1 for an id never counted). Never creates or changes a record. */
  fun nextVersion(id: CustomizationId): Int {
    var next = 0
    updateState {
      next = (it.versions[id.value] ?: 0) + 1
      it.copy(versions = it.versions + (id.value to next))
    }
    return next
  }

  var linkAllowed: Boolean?
    get() = state.linkAllowed
    set(value) {
      updateState { it.copy(linkAllowed = value) }
    }

  companion object {
    fun getInstance(): RecordStore = service()
  }
}
