package com.gafner.monet.store

import com.gafner.monet.testing.MonetLightTestCase
import com.intellij.openapi.components.service
import com.intellij.util.xmlb.XmlSerializer

class RecordStoreTest : MonetLightTestCase() {
  private val id = CustomizationId.parse("my-theme")!!
  private val records: RecordStore get() = service<RecordStore>()

  private val saved: RecordStore.State by lazy { records.state }

  override fun setUp() {
    super.setUp()
    // The app service outlives the test (and the counter survives remove): start from an empty state, restore the old one after.
    saved
    records.loadState(RecordStore.State())
  }

  override fun tearDown() {
    try {
      records.loadState(saved)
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
      records.nextVersion(id)
      records.nextVersion(id)
      val xml2 = XmlSerializer.serialize(records.state)
      val fromXml = RecordStore().also { it.loadState(XmlSerializer.deserialize(xml2, RecordStore.State::class.java)) }
      assertEquals(rec, fromXml.get(id))
      assertEquals(3, fromXml.nextVersion(id))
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

  fun testVersionCounterIncreasesWithoutCreatingARecord() {
    run {
      assertEquals(1, records.nextVersion(id))
      assertEquals(2, records.nextVersion(id))
      assertTrue(records.all().isEmpty())
      records.put(CustomizationRecord(id = id.value))
      records.remove(id)
      assertEquals(3, records.nextVersion(id))
      assertTrue(records.all().isEmpty())
    }
  }
}
