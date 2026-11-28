package com.gafner.monet.store

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.getPosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class IdeStateFileTest {
  private lateinit var tmp: Path
  private lateinit var paths: MonetPaths
  private lateinit var dir: Path

  @BeforeTest
  fun setUp() {
    tmp = Files.createTempDirectory("monet-state-")
    paths = MonetPaths(tmp.resolve("home"), tmp.resolve("private"), tmp.resolve("config"))
    dir = paths.state
  }

  @AfterTest
  fun tearDown() {
    tmp.deleteRecursively()
  }

  @Test
  fun otherIdesAreSeen() {
    IdeStateFile(paths, "RustRover2026.3").writeOnIds(setOf("a"))
    assertEquals(listOf("RustRover2026.3"), IdeStateFile(paths, "IntelliJIdea2026.3").othersHaving("a"))
  }

  @Test
  fun foldersAndFileAreSecureFromTheWorkFolderDown() {
    IdeStateFile(paths, "RustRover2026.3").writeOnIds(setOf("a"))
    for (d in listOf(paths.work, paths.state)) assertEquals("rwx------", PosixFilePermissions.toString(d.getPosixFilePermissions()), d.toString())
    assertEquals("rw-------", PosixFilePermissions.toString(paths.state.resolve("RustRover2026.3.json").getPosixFilePermissions()))
    // The real helper accepts what was made.
    paths.ensureSecureDir(paths.work)
    paths.ensureSecureDir(paths.state)
  }

  @Test
  fun readingNeverCreatesFolders() {
    assertTrue(IdeStateFile(paths, "IntelliJIdea2026.3").othersHaving("a").isEmpty())
    assertFalse(Files.exists(paths.work))
  }

  @Test
  fun ownFileAndOtherIdsAreNotListed() {
    IdeStateFile(paths, "RustRover2026.3").writeOnIds(setOf("b"))
    IdeStateFile(paths, "IntelliJIdea2026.3").writeOnIds(setOf("a"))
    assertTrue(IdeStateFile(paths, "IntelliJIdea2026.3").othersHaving("a").isEmpty())
    assertTrue(IdeStateFile(paths, "IntelliJIdea2026.3").othersHaving("b").isNotEmpty())
    assertTrue(IdeStateFile(paths, "IntelliJIdea2026.3").othersHaving("c").isEmpty())
  }

  @Test
  fun aCorruptFileIsIgnored() {
    IdeStateFile(paths, "RustRover2026.3").writeOnIds(setOf("a"))
    Files.writeString(dir.resolve("Broken.json"), "{not json")
    assertEquals(listOf("RustRover2026.3"), IdeStateFile(paths, "IntelliJIdea2026.3").othersHaving("a"))
  }
}
