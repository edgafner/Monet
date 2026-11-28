package com.gafner.monet.store

import kotlin.test.Test
import kotlin.test.assertEquals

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
}
