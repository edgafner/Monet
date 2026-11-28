package com.gafner.monet.store

import com.gafner.monet.testing.MonetLightTestCase
import com.intellij.openapi.components.service
import com.intellij.util.xmlb.XmlSerializer

class RecordStoreTest : MonetLightTestCase() {
  private val id = CustomizationId.parse("my-theme")!!
  private val records: RecordStore get() = service<RecordStore>()

  override fun tearDown() {
    try {
      records.remove(id)
    }
    finally {
      super.tearDown()
    }
  }

  fun testRecordRoundTripsThroughState() {
    run {
      val rec = CustomizationRecord(
        id = id.value, name = "My theme", wanted = true, appliedHash = "abc", builtForBranch = "263", lastSeenInstalled = true, version = 3,
        contributions = listOf(ContributionState("editorTheme", "Dark", runsOnItsOwn = true)), note = "n", lastLoadedAt = 42L, reconcileState = "x",
      )
      records.put(rec)
      val copy = RecordStore().also { it.loadState(records.state) }
      assertEquals(rec, copy.get(id))
      // And through the XML the platform writes to disk, which is what really has to survive.
      val xml = XmlSerializer.serialize(records.state)
      val fromXml = RecordStore().also { it.loadState(XmlSerializer.deserialize(xml, RecordStore.State::class.java)) }
      assertEquals(rec, fromXml.get(id))
    }
  }

  fun testLinkAllowedSurvivesTheXmlInAllThreeStates() {
    run {
      try {
        for (value in listOf(true, false, null)) {
          records.linkAllowed = value
          val xml = XmlSerializer.serialize(records.state)
          val copy = RecordStore().also { it.loadState(XmlSerializer.deserialize(xml, RecordStore.State::class.java)) }
          assertEquals(value, copy.linkAllowed)
        }
      }
      finally {
        records.linkAllowed = null
      }
    }
  }

  fun testVersionCounterIncreases() {
    run {
      assertEquals(1, records.nextVersion(id))
      assertEquals(2, records.nextVersion(id))
    }
  }
}
