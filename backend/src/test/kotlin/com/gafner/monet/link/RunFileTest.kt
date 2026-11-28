package com.gafner.monet.link

import com.gafner.monet.store.MonetPaths
import kotlinx.serialization.json.Json
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class RunFileTest {
  private lateinit var tmp: Path
  private lateinit var paths: MonetPaths
  private lateinit var rf: RunFile
  private val dir: Path get() = paths.run

  private val info = RunInfo(
    protocol = 1, host = "127.0.0.1", port = 41234, token = "00".repeat(32),
    ide = IdeInfo(
      name = "IntelliJ IDEA", version = "2026.3.1", build = "IU-263.8311.100", pid = 4242, startedAt = 1_790_000_000_000,
      configDir = "/c", pluginsDir = "/p",
    ),
    pluginVersion = "1.0.0", projects = emptyList(),
  )
  private val file: Path get() = dir.resolve("ide-4242.json")

  @BeforeTest
  fun setUp() {
    tmp = Files.createTempDirectory("monet-runfile-")
    paths = MonetPaths(tmp.resolve("home"), tmp.resolve("private"), tmp.resolve("config"))
    rf = RunFile(paths, ownPid = OWN_PID)
  }

  @AfterTest
  fun tearDown() {
    tmp.deleteRecursively()
  }

  /** Final review minor: printing a RunInfo (a log line, an assertion message) never shows the token. */
  @Test
  fun toStringHidesTheToken() {
    val secret = "ab".repeat(32)
    val text = info.copy(token = secret).toString()
    assertFalse(secret in text, text)
    assertTrue("token=<hidden>" in text, text)
    assertTrue("port=41234" in text, text)
  }

  @Test
  fun writeIsCreateNew0600() {
    rf.write(info)
    assertEquals("rw-------", perms(file))
    assertEquals(info, read(file))
    assertFailsWith<FileAlreadyExistsException> { rf.write(info) }
    rf.remove()
    assertFalse(file.exists(LinkOption.NOFOLLOW_LINKS))
  }

  @Test
  fun rewriteReplacesAtomically() {
    rf.write(info)
    rf.rewrite(info.copy(projects = listOf("/p")))
    assertEquals(listOf("/p"), read(file).projects)
    assertEquals("rw-------", perms(file))
    assertTrue(dir.listDirectoryEntries("*.tmp").isEmpty())
  }

  @Test
  fun sweepRemovesDeadAndReusedPidsOnly() {
    paths.ensureSecureDir(dir)
    val alive = write(pid = 1, startedAt = 100)
    val dead = write(pid = 2, startedAt = 200)
    val reused = write(pid = 3, startedAt = 300)
    val other = dir.resolve("notes.json").also { it.writeText("{}") }
    val notOurs = dir.resolve("ide-4.json.bak").also { it.writeText("{}") }
    // pid 1 is alive with the same start; pid 2 is gone; pid 3 is alive but started at another time (the pid was reused).
    rf.sweepStale { pid, startedAt -> (pid == 1L && startedAt == 100L) || (pid == 3L && startedAt == 999L) }
    assertTrue(alive.exists())
    assertFalse(dead.exists())
    assertFalse(reused.exists())
    assertTrue(other.exists())
    assertTrue(notOurs.exists())
  }

  @Test
  fun sweepDoesNotFollowLinks() {
    paths.ensureSecureDir(dir)
    val target = tmp.resolve("target.json").also { it.writeText(Json.encodeToString(RunInfo.serializer(), info)) }
    val link = Files.createSymbolicLink(dir.resolve("ide-1.json"), target)
    rf.sweepStale { _, _ -> true }
    assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
    assertTrue(target.exists())
    assertEquals(info, Json.decodeFromString(RunInfo.serializer(), target.readText()))
  }

  @Test
  fun sweepReplacesALeftoverOfOurOwnPidReadableOrNot() {
    paths.ensureSecureDir(dir)
    val own = dir.resolve("ide-$OWN_PID.json")
    val ours = info.copy(ide = info.ide.copy(pid = OWN_PID))
    for (leftover in listOf("not json", "{}", Json.encodeToString(RunInfo.serializer(), ours))) {
      own.writeText(leftover)
      // Even when every IDE counts as alive (our own process is), a file named for our pid is ours and stale.
      rf.sweepStale { _, _ -> true }
      assertFalse(own.exists(LinkOption.NOFOLLOW_LINKS), leftover)
      rf.write(ours)
      assertEquals(ours, read(own))
      rf.remove()
    }
    // Other IDEs' unreadable files are still left alone.
    val other = dir.resolve("ide-7.json").also { it.writeText("not json") }
    rf.sweepStale { _, _ -> false }
    assertTrue(other.exists())
  }

  private fun write(pid: Long, startedAt: Long): Path {
    val f = dir.resolve("ide-$pid.json")
    f.writeText(Json.encodeToString(RunInfo.serializer(), info.copy(ide = info.ide.copy(pid = pid, startedAt = startedAt))))
    return f
  }

  private companion object {
    const val OWN_PID = 9_999L
  }

  private fun perms(p: Path): String = PosixFilePermissions.toString(p.getPosixFilePermissions(LinkOption.NOFOLLOW_LINKS))

  private fun read(p: Path): RunInfo = Json.decodeFromString(RunInfo.serializer(), p.readText())
}
