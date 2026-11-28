package com.gafner.monet.snapshot

import com.gafner.monet.snapshot.SnapshotResult.Ok
import com.gafner.monet.snapshot.SnapshotResult.Refused
import com.gafner.monet.store.CustomizationId
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.CancellationException
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SnapshotCopierTest {
  private lateinit var root: Path
  private lateinit var src: Path
  private lateinit var dst: Path
  private val id = CustomizationId.parse("health-panel")!!

  @Before
  fun setUp() {
    root = Files.createTempDirectory("monet-snapshot-test")
    src = root.resolve("src-tree").createDirectories()
    dst = root.resolve("snapshot")
  }

  @After
  fun tearDown() {
    Files.walk(root).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
  }

  private fun write(base: Path, rel: String, text: String = "x"): Path {
    val p = base.resolve(rel)
    p.parent.createDirectories()
    p.writeText(text)
    return p
  }

  private fun basicTree() {
    write(src, "plugin.xml", "<idea-plugin/>")
    write(src, "src/A.kt", "original-A")
    write(src, "src/B.kt", "original-B")
  }

  private fun copy(copier: SnapshotCopier = SnapshotCopier()): SnapshotResult = runBlocking { copier.copy(src, dst, id) }

  @Test
  fun copiesRegularTree() {
    write(src, "plugin.xml")
    write(src, "src/A.kt")
    write(src, "resources/icons/a.svg")
    val ok = copy() as Ok
    assertEquals(TreeHash.of(ok.snapshot.dir), ok.snapshot.hash)
    assertEquals(3, ok.snapshot.files.size)
    assertEquals(listOf("plugin.xml", "resources/icons/a.svg", "src/A.kt"), ok.snapshot.files)
    assertEquals(id, ok.snapshot.id)
  }

  @Test
  fun refusesSymlink() {
    basicTree()
    val outside = write(root, "outside.txt")
    Files.createSymbolicLink(src.resolve("src/L.kt"), outside)
    assertEquals("src/L.kt", (copy() as Refused).path)
    assertFalse(Files.exists(dst, LinkOption.NOFOLLOW_LINKS), "a refused copy leaves no target")
  }

  @Test
  fun refusesHardLink() {
    basicTree()
    val outsideFile = write(root, "outside.txt")
    Files.createLink(src.resolve("src/H.kt"), outsideFile)
    assertContains((copy() as Refused).reason, "hard link")
  }

  @Test
  fun refusesFifoWithoutHanging() = runTest(timeout = 5.seconds) {
    basicTree()
    ProcessBuilder("mkfifo", src.resolve("src/p").toString()).start().waitFor()
    assertEquals("src/p", (SnapshotCopier().copy(src, dst, id) as Refused).path)
  }

  @Test
  fun refusesTooManyFiles() {
    for (i in 0..2000) write(src, "src/f$i.kt", "")
    assertContains((copy() as Refused).reason, "2000")
  }

  @Test
  fun refusesTooLarge() {
    basicTree()
    java.io.RandomAccessFile(src.resolve("src/Big.bin").toFile(), "rw").use { it.setLength(21L shl 20) }
    assertContains((copy() as Refused).reason, "20 MB")
  }

  @Test
  fun timesOut() = runBlocking<Unit> {
    // Wall clock: runTest's virtual time never moves during Thread.sleep.
    for (i in 0 until 10) write(src, "src/f$i.kt")
    val copier = SnapshotCopier(timeout = 100.milliseconds, afterEachFile = { Thread.sleep(50) })
    val r = copier.copy(src, dst, id)
    assertContains((r as Refused).reason, "time")
  }

  private fun copyOf(rel: String): SnapshotResult {
    val tree = Files.createTempDirectory(root, "case")
    write(tree, "plugin.xml")
    write(tree, "src/A.kt")
    write(tree, rel)
    return runBlocking { SnapshotCopier().copy(tree, root.resolve("out-${tree.fileName}"), id) }
  }

  @Test
  fun refusesForbiddenResources() {
    listOf(
      "resources/META-INF/plugin.xml",
      "Resources/META-INF/plugin.xml", // the same file on a case-insensitive file system
      "resources/meta-inf/PLUGIN.XML",
      "resources/x/Evil.class",
      "resources/Evil.CLASS",
      "resources/lib/x.jar",
      "resources/META-INF/main.kotlin_module",
      "resources/other.xml",
      "RESOURCES/deep/dir/other.xml",
    ).forEach { rel -> assertEquals(rel, (copyOf(rel) as Refused).path, rel) }
  }

  @Test
  fun allowsThemeAndBundleResources() {
    listOf(
      "resources/META-INF/my.theme.json",
      "resources/messages/B.properties",
      "resources/META-INF/MyScheme.xml",
      "resources/messages/x.xml",
      "resources/icons/a.svg",
    ).forEach { rel -> assertIs<Ok>(copyOf(rel), rel) }
  }

  @Test
  fun refusesNamesThatFileSystemFoldingCouldAlias() {
    // U+017F (long s) folds to "s" on APFS, so this is resources/META-INF/plugin.xml to the file system.
    val aliased = "re\u017Fources/META-INF/plugin.xml"
    val r = copyOf(aliased) as Refused
    assertEquals("re\u017Fources", r.path)
    assertContains(r.reason, "names")
    // Ä written as one NFC character
    assertEquals("src/\u00C4.kt", (copyOf("src/\u00C4.kt") as Refused).path)
    assertIs<Ok>(copyOf("src/My File-1_a.kt"))
  }

  @Test
  fun xmlOutsideResourcesIsNotRestricted() {
    assertIs<Ok>(copyOf("src/config.xml"))
  }

  @Test
  fun existingTargetIsRefusedAndNeverDeleted() {
    basicTree()
    Files.createDirectory(dst)
    val marker = write(dst, "keep.txt", "mine")
    assertEquals(".", (copy() as Refused).path)
    assertEquals("mine", marker.readText())
  }

  @Test
  fun anyFailureRemovesTheTargetAndPropagates() {
    basicTree()
    assertFailsWith<IllegalStateException> { copy(SnapshotCopier(afterEachFile = { error("boom") })) }
    assertFalse(Files.exists(dst))
    assertFailsWith<CancellationException> { copy(SnapshotCopier(afterEachFile = { throw CancellationException("cancelled") })) }
    assertFalse(Files.exists(dst))
  }

  @Test
  fun hashDiffersWhenPathDiffers() {
    val t1 = root.resolve("t1")
    val t2 = root.resolve("t2")
    write(t1, "a/b", "x")
    write(t2, "ab", "x")
    assertNotEquals(TreeHash.of(t1), TreeHash.of(t2))
  }

  @Test
  fun hashMatchesCopiedTreeNotLiveTree() {
    basicTree()
    val copier = SnapshotCopier(afterEachFile = { rel ->
      if (rel == "src/A.kt") {
        src.resolve("src/B.kt").writeText("changed-before")
        src.resolve("src/A.kt").writeText("changed-after")
      }
    })
    val ok = copy(copier) as Ok
    assertEquals(TreeHash.of(ok.snapshot.dir), ok.snapshot.hash)
    assertNotEquals(TreeHash.of(src), ok.snapshot.hash)
    assertEquals("original-A", ok.snapshot.dir.resolve("src/A.kt").readText())
  }
}
