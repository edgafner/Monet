package com.gafner.monet.store

import com.gafner.monet.snapshot.Snapshot
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class AppliedStoreTest {
  private lateinit var tmp: Path
  private lateinit var root: Path
  private lateinit var store: AppliedStore
  private val id = CustomizationId.parse("my-theme")!!

  @BeforeTest
  fun setUp() {
    tmp = Files.createTempDirectory("monet-applied-")
    root = tmp.resolve("applied")
    store = AppliedStore(root)
  }

  @AfterTest
  fun tearDown() {
    tmp.deleteRecursively()
  }

  private fun snap(n: Int): Snapshot {
    val dir = store.newStagingDir(id)
    Files.createDirectories(dir)
    dir.resolve("a.txt").writeText("content $n")
    return Snapshot(id, dir, "hash%02d".format(n), listOf("a.txt"))
  }

  private fun jar(n: Int): Path = Files.createTempFile(tmp, "jar", ".jar").also { it.writeText("jar $n") }

  private fun sha(p: Path): String = MessageDigest.getInstance("SHA-256").digest(p.readBytes()).joinToString("") { "%02x".format(it) }

  private fun buildCount(id: CustomizationId): Int = root.resolve(id.hash12).resolve("builds").listDirectoryEntries().size

  @Test
  fun commitKeepsPreviousAsLastGood() {
    val s1 = snap(1)
    val jar1 = jar(1)
    val s2 = snap(2)
    val jar2 = jar(2)
    store.commit(s1, jar1)
    store.setCurrent(id, s1.hash)
    store.commit(s2, jar2)
    store.setCurrent(id, s2.hash)
    assertEquals(s2.hash, store.currentHash(id))
    assertEquals(sha(jar1), sha(store.lastGoodJar(id)!!))
    assertEquals(sha(jar2), sha(store.currentJar(id)!!))
  }

  @Test
  fun storedJarKeepsTheStableName() {
    assertEquals(id.jarName, store.commit(snap(1), jar(1)).name)
  }

  @Test
  fun snapshotIsKeptUnderTheStoreRoot() {
    val s = snap(1)
    store.commit(s, jar(1))
    val dir = store.snapshotDir(id, s.hash)!!
    assertTrue(dir.startsWith(root))
    assertEquals("content 1", Files.readString(dir.resolve("a.txt")))
    assertNull(store.snapshotDir(id, "nothere"))
  }

  @Test
  fun inFlightIsListedUntilCleared() {
    val jar = jar(1)
    store.markInFlight(id, jar)
    assertEquals(listOf(id to jar), store.inFlight())
    store.clearInFlight(id)
    assertTrue(store.inFlight().isEmpty())
  }

  @Test
  fun pendingIsListedUntilCleared() {
    store.markPending(id, jar(1))
    assertEquals(1, store.pending().size)
    store.clearPending(id)
    assertTrue(store.pending().isEmpty())
  }

  @Test
  fun pruneKeepsThree() {
    repeat(5) {
      store.commit(snap(it), jar(it))
      store.setCurrent(id, snap0(it))
    }
    store.prune(id)
    assertEquals(3, buildCount(id))
    assertNotNull(store.currentJar(id))
    assertNotNull(store.lastGoodJar(id))
  }

  private fun snap0(n: Int) = "hash%02d".format(n)
}
