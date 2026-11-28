package com.gafner.monet.store

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
}
