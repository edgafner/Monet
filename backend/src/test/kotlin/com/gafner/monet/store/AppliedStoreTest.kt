package com.gafner.monet.store

import com.gafner.monet.snapshot.Snapshot
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.security.MessageDigest
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class AppliedStoreTest {
  private lateinit var tmp: Path
  private lateinit var paths: MonetPaths
  private lateinit var root: Path
  private lateinit var store: AppliedStore
  private val id = CustomizationId.parse("my-theme")!!

  @BeforeTest
  fun setUp() {
    tmp = Files.createTempDirectory("monet-applied-")
    paths = MonetPaths(tmp.resolve("home"), tmp.resolve("private"), tmp.resolve("config"))
    root = paths.applied
    store = AppliedStore(paths)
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
  fun recommitOfAStoredHashKeepsItsSnapshotAndSwapsOnlyTheJar() {
    val first = snap(1)
    val stored = store.commit(first, jar(1))
    store.setCurrent(id, first.hash)
    val build = stored.parent
    val snapshotDir = store.snapshotDir(id, first.hash)!!
    val buildKey = Files.readAttributes(build, BasicFileAttributes::class.java).fileKey()
    val snapshotKey = Files.readAttributes(snapshotDir, BasicFileAttributes::class.java).fileKey()

    // Same hash again (a re-apply of identical source, or a rebuild): a new staged copy and a new jar.
    val again = snap(1)
    val newJar = jar(99)
    assertEquals(stored, store.commit(again, newJar))

    // By construction the build folder and its snapshot are never removed: they are the same folders (same file keys) as before.
    assertEquals(buildKey, Files.readAttributes(build, BasicFileAttributes::class.java).fileKey())
    assertEquals(snapshotKey, Files.readAttributes(snapshotDir, BasicFileAttributes::class.java).fileKey())
    assertEquals("content 1", snapshotDir.resolve("a.txt").readText())
    assertEquals(sha(newJar), sha(store.currentJar(id)!!))
    // The staged copy is dropped, and no temp file is left in the build folder.
    assertFalse(Files.exists(again.dir))
    assertEquals(setOf(SNAPSHOT_DIR, id.jarName), build.listDirectoryEntries().map { it.name }.toSet())
  }

  @Test
  fun recommitGivenTheStoredSnapshotItselfNeverDeletesIt() {
    val first = snap(1)
    store.commit(first, jar(1))
    val storedDir = store.snapshotDir(id, first.hash)!!
    store.commit(Snapshot(id, storedDir, first.hash, first.files), jar(2))
    assertEquals("content 1", storedDir.resolve("a.txt").readText())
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
    val jar = store.commit(snap(1), jar(1))
    store.markInFlight(id, jar)
    assertEquals(listOf(id to jar), store.inFlight())
    store.clearInFlight(id)
    assertTrue(store.inFlight().isEmpty())
  }

  @Test
  fun pendingIsListedUntilCleared() {
    store.markPending(id, store.commit(snap(1), jar(1)))
    assertEquals(1, store.pending().size)
    store.clearPending(id)
    assertTrue(store.pending().isEmpty())
  }

  /** Final review I1 (spec item #7): [AppliedStore.pendingSince] lists only the pending marks written at or after an instant. */
  @Test
  fun pendingSinceSkipsAMarkWrittenBefore() {
    val jar = store.commit(snap(1), jar(1))
    store.markPending(id, jar)
    val mark = root.resolve(id.hash12).resolve("pending")
    val start = Instant.parse("2026-11-30T10:00:00.700Z")
    Files.setLastModifiedTime(mark, FileTime.from(start.minusSeconds(3600)))
    assertTrue(store.pendingSince(start).isEmpty())
    // Every mark is still pending: only the "since" view leaves it out.
    assertEquals(listOf(id to jar), store.pending())
    Files.setLastModifiedTime(mark, FileTime.from(start.plusMillis(1)))
    assertEquals(listOf(id to jar), store.pendingSince(start))
  }

  /**
   * Some filesystems keep whole seconds: a mark written 100 ms after [start] may read back as the second before it. The instant
   * is compared by its whole second, so that mark is never left out.
   */
  @Test
  fun pendingSinceKeepsAMarkOfTheSameSecond() {
    store.markPending(id, store.commit(snap(1), jar(1)))
    val mark = root.resolve(id.hash12).resolve("pending")
    val start = Instant.parse("2026-11-30T10:00:00.700Z")
    Files.setLastModifiedTime(mark, FileTime.from(Instant.parse("2026-11-30T10:00:00Z")))
    assertEquals(1, store.pendingSince(start).size)
    Files.setLastModifiedTime(mark, FileTime.from(Instant.parse("2026-11-30T09:59:59Z")))
    assertTrue(store.pendingSince(start).isEmpty())
  }

  @Test
  fun aMarkNamesTheBuildByHashNotByPath() {
    val jar = store.commit(snap(1), jar(1))
    store.markInFlight(id, jar)
    val text = Files.readString(root.resolve(id.hash12).resolve("inflight"))
    assertEquals(listOf(id.value, "hash01"), text.trim().lines())
    // Resolved against the root in use: the same store at another place (an IDE config import) names the same build.
    val moved = tmp.resolve("moved-applied")
    Files.move(root, moved)
    assertEquals(
      listOf(id to moved.resolve(id.hash12).resolve("builds").resolve("hash01").resolve(id.jarName)),
      AppliedStore(paths, moved).inFlight(),
    )
  }

  @Test
  fun aMarkRefusesAJarOutsideTheStore() {
    assertFailsWith<IllegalArgumentException> { store.markInFlight(id, jar(1)) }
    assertFailsWith<IllegalArgumentException> { store.markPending(id, root.resolve("elsewhere").resolve("x").resolve(id.jarName)) }
  }

  @Test
  fun pruneKeepsThree() {
    repeat(5) {
      store.commit(snap(it), jar(it))
      store.setCurrent(id, hashOf(it))
    }
    store.prune(id)
    assertEquals(3, buildCount(id))
    assertNotNull(store.currentJar(id))
    assertNotNull(store.lastGoodJar(id))
  }

  private fun fiveBuildsWithOldestMarked(mark: (Path) -> Unit, sameMtime: Boolean) {
    val jars = (0 until 5).map { store.commit(snap(it), jar(it)) }
    store.setCurrent(id, hashOf(3))
    store.setCurrent(id, hashOf(4))
    val base = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"))
    for (i in 0 until 5) {
      Files.setLastModifiedTime(root.resolve(id.hash12).resolve("builds").resolve(hashOf(i)), if (sameMtime) base else FileTime.from(base.toInstant().plusSeconds(i * 100L)))
    }
    mark(jars[0])
  }

  @Test
  fun aMarkedOldestBuildSurvivesPrune() {
    fiveBuildsWithOldestMarked({ store.markPending(id, it) }, sameMtime = false)
    store.prune(id)
    assertEquals(setOf(hashOf(0), hashOf(3), hashOf(4)), builds())
  }

  @Test
  fun anInFlightBuildSurvivesPrune() {
    fiveBuildsWithOldestMarked({ store.markInFlight(id, it) }, sameMtime = false)
    store.prune(id)
    assertEquals(setOf(hashOf(0), hashOf(3), hashOf(4)), builds())
  }

  @Test
  fun anMtimeTieNeverRemovesAProtectedBuild() {
    fiveBuildsWithOldestMarked({ store.markPending(id, it) }, sameMtime = true)
    store.prune(id)
    assertEquals(setOf(hashOf(0), hashOf(3), hashOf(4)), builds())
  }

  @Test
  fun anUnreadableCurrentMarkerDeletesNothing() {
    fiveBuildsWithOldestMarked({ store.markPending(id, it) }, sameMtime = false)
    val marker = root.resolve(id.hash12).resolve("current")
    marker.setPosixFilePermissions(emptySet())
    try {
      store.prune(id)
    }
    finally {
      marker.setPosixFilePermissions(PosixFilePermissions.fromString("rw-------"))
    }
    assertEquals(5, buildCount(id))
  }

  @Test
  fun aGarbledCurrentMarkerDeletesNothing() {
    fiveBuildsWithOldestMarked({ }, sameMtime = false)
    Files.writeString(root.resolve(id.hash12).resolve("current"), "../../etc")
    store.prune(id)
    assertEquals(5, buildCount(id))
  }

  @Test
  fun pruneRemovesLeftoverTmpAndStagingFolders() {
    store.commit(snap(1), jar(1))
    store.setCurrent(id, hashOf(1))
    val leftover = root.resolve(id.hash12).resolve("builds").resolve("hash09.1234.tmp")
    Files.createDirectory(leftover)
    store.newStagingDir(id).let { Files.createDirectory(it) }
    store.prune(id)
    assertFalse(Files.exists(leftover))
    assertFalse(Files.exists(root.resolve(id.hash12).resolve("staging")))
    assertEquals(1, buildCount(id))
  }

  @Test
  fun foldersAreSecureFromTheConfigMonetFolderDown() {
    store.commit(snap(1), jar(1))
    store.setCurrent(id, hashOf(1))
    val dirs = listOf(paths.monetConfig, paths.applied, root.resolve(id.hash12), root.resolve(id.hash12).resolve("builds"), root.resolve(id.hash12).resolve("builds").resolve(hashOf(1)))
    for (d in dirs) assertEquals("rwx------", PosixFilePermissions.toString(d.getPosixFilePermissions()), d.toString())
    assertEquals("rw-------", PosixFilePermissions.toString(root.resolve(id.hash12).resolve("current").getPosixFilePermissions()))
    // The real helper accepts what the store made.
    paths.ensureSecureDir(paths.applied)
    paths.ensureSecureDir(paths.monetConfig)
  }

  @Test
  fun readingAndClearingNeverCreateFolders() {
    assertNull(store.currentJar(id))
    assertNull(store.lastGoodJar(id))
    assertNull(store.currentHash(id))
    assertNull(store.snapshotDir(id, "hash01"))
    assertTrue(store.inFlight().isEmpty())
    assertTrue(store.pending().isEmpty())
    store.clearInFlight(id)
    store.clearPending(id)
    store.prune(id)
    store.drop(id)
    assertFalse(Files.exists(paths.monetConfig))
    assertFalse(Files.exists(root))
  }

  private val SNAPSHOT_DIR = "snapshot"

  private fun hashOf(n: Int) = "hash%02d".format(n)

  private fun builds(): Set<String> = root.resolve(id.hash12).resolve("builds").listDirectoryEntries().map { it.name }.toSet()
}
