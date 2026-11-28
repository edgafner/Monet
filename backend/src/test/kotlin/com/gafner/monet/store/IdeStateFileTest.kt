package com.gafner.monet.store

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class IdeStateFileTest {
  private lateinit var tmp: Path
  private lateinit var dir: Path

  @BeforeTest
  fun setUp() {
    tmp = Files.createTempDirectory("monet-state-")
    dir = tmp.resolve("state")
  }

  @AfterTest
  fun tearDown() {
    tmp.deleteRecursively()
  }

  @Test
  fun otherIdesAreSeen() {
    IdeStateFile(dir, "RustRover2026.3").writeOnIds(setOf("a"))
    assertEquals(listOf("RustRover2026.3"), IdeStateFile(dir, "IntelliJIdea2026.3").othersHaving("a"))
  }

  @Test
  fun ownFileAndOtherIdsAreNotListed() {
    IdeStateFile(dir, "RustRover2026.3").writeOnIds(setOf("b"))
    IdeStateFile(dir, "IntelliJIdea2026.3").writeOnIds(setOf("a"))
    assertTrue(IdeStateFile(dir, "IntelliJIdea2026.3").othersHaving("a").isEmpty())
    assertTrue(IdeStateFile(dir, "IntelliJIdea2026.3").othersHaving("b").isNotEmpty())
    assertTrue(IdeStateFile(dir, "IntelliJIdea2026.3").othersHaving("c").isEmpty())
  }

  @Test
  fun aCorruptFileIsIgnored() {
    IdeStateFile(dir, "RustRover2026.3").writeOnIds(setOf("a"))
    Files.writeString(dir.resolve("Broken.json"), "{not json")
    assertEquals(listOf("RustRover2026.3"), IdeStateFile(dir, "IntelliJIdea2026.3").othersHaving("a"))
  }
}
