package com.gafner.monet.store

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordStoreUnitTest {
  @Test
  fun recordStoreWorksWithoutAnApplication() {
    val id = CustomizationId.parse("my-theme")!!
    val rec = CustomizationRecord(id = id.value, name = "My theme", wanted = true)
    val s = RecordStore()
    s.put(rec)
    assertEquals(rec, s.get(id))
    assertEquals(1, s.nextVersion(id))
  }

  @Test
  fun putRefusesAnInvalidId() {
    val s = RecordStore()
    assertFailsWith<IllegalArgumentException> { s.put(CustomizationRecord(id = "Not Valid")) }
    assertFailsWith<IllegalArgumentException> { s.put(CustomizationRecord()) }
    assertEquals(emptyList(), s.all())
  }

  @Test
  fun countingNeverCreatesARecordAndSurvivesRemove() {
    val id = CustomizationId.parse("my-theme")!!
    val s = RecordStore()
    assertEquals(1, s.nextVersion(id))
    assertEquals(emptyList(), s.all())
    s.put(CustomizationRecord(id = id.value))
    s.remove(id)
    assertEquals(2, s.nextVersion(id))
    assertEquals(emptyList(), s.all())
  }

  @Test
  fun updateIfChangesOnlyWhenThePredicateHolds() {
    val id = CustomizationId.parse("my-theme")!!
    val s = RecordStore()
    assertFalse(s.updateIf(id.value, { true }, { it.copy(note = "x") }))
    assertEquals(emptyList(), s.all())
    s.put(CustomizationRecord(id = id.value, wanted = true, appliedHash = "h1"))
    assertFalse(s.updateIf(id.value, { it.appliedHash == "h2" }, { it.copy(note = "x") }))
    assertEquals(null, s.get(id)!!.note)
    assertTrue(s.updateIf(id.value, { it.appliedHash == "h1" }, { it.copy(note = "x") }))
    assertEquals(CustomizationRecord(id = id.value, wanted = true, appliedHash = "h1", note = "x"), s.get(id))
    assertFailsWith<IllegalArgumentException> { s.updateIf(id.value, { true }, { it.copy(id = "other") }) }
  }
}
