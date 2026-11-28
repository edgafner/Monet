package com.gafner.monet.link

import com.gafner.monet.store.MonetPaths
import com.intellij.openapi.diagnostic.logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

private val LOG = logger<RunFile>()

/** The IDE half of a run file: which IDE this is and where its folders are. [startedAt] is epoch milliseconds. */
@Serializable
data class IdeInfo(
  val name: String,
  val version: String,
  val build: String,
  val pid: Long,
  val startedAt: Long,
  val configDir: String,
  val pluginsDir: String,
)

/**
 * What the connector reads to reach this IDE (spec §7.2): the loopback address and port, the link's token (32 random bytes as
 * lowercase hex), the IDE, our plugin's version and the open project folders. [toString] leaves the token out, so a log line
 * or an assertion message that prints one never shows it.
 */
@Serializable
data class RunInfo(
  val protocol: Int,
  val host: String,
  val port: Int,
  val token: String,
  val ide: IdeInfo,
  val pluginVersion: String,
  val projects: List<String>,
) {
  override fun toString(): String =
    "RunInfo(protocol=$protocol, host=$host, port=$port, token=<hidden>, ide=$ide, pluginVersion=$pluginVersion, projects=$projects)"
}

/**
 * The run file `ide-<pid>.json` in the private folder's `run/` (spec §7.2, §5). [write] creates it new with mode 0600 in one step
 * and fails when a file of that name is there; [rewrite] writes a new file beside it and moves it over; [remove] deletes it.
 * [sweepStale] removes the run files of IDEs that are no longer running. Never logs the file's content (it holds the token).
 */
class RunFile(private val paths: MonetPaths, private val ownPid: Long = ProcessHandle.current().pid()) {
  /** The pid whose file this instance wrote last; [remove] deletes that one (this process's file when nothing was written). */
  @Volatile
  private var writtenPid: Long? = null

  /** @throws java.nio.file.FileAlreadyExistsException when the file is there already (even as a link) */
  fun write(info: RunInfo) {
    paths.ensureSecureDir(paths.run)
    paths.createSecureFile(fileOf(info.ide.pid), encode(info))
    writtenPid = info.ide.pid
  }

  fun rewrite(info: RunInfo) {
    paths.ensureSecureDir(paths.run)
    paths.replaceSecureFile(fileOf(info.ide.pid), encode(info))
    writtenPid = info.ide.pid
  }

  fun remove() {
    Files.deleteIfExists(fileOf(writtenPid ?: ownPid))
  }

  /**
   * Removes every `ide-<digits>.json` in `run/` whose IDE is gone: [isAlive] (pid, its start time) is false. A link with such a
   * name is removed itself (its target is never read or touched); a file that cannot be read as a run file, a folder, and any
   * other name are left alone. The file named for this process ([ownPid]) is always removed, readable or not: no other live IDE
   * can have our pid, and the link calls this before it writes its own file, so a leftover must not block that write. Does
   * nothing when `run/` is not there.
   */
  fun sweepStale(isAlive: (pid: Long, startedAt: Long) -> Boolean) {
    val dir = paths.run
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
    val entries = Files.newDirectoryStream(dir).use { stream -> stream.filter { NAME.matches(it.fileName.toString()) } }
    for (entry in entries) {
      try {
        val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        when {
          attrs.isSymbolicLink -> Files.deleteIfExists(entry)
          attrs.isRegularFile && entry.fileName.toString() == "ide-$ownPid.json" -> Files.deleteIfExists(entry)
          attrs.isRegularFile -> {
            val info = readOrNull(entry) ?: continue
            if (!isAlive(info.ide.pid, info.ide.startedAt)) Files.deleteIfExists(entry)
          }
        }
      }
      catch (e: IOException) {
        LOG.info("cannot sweep ${entry.fileName}", e)
      }
    }
  }

  private fun fileOf(pid: Long): Path = paths.run.resolve("ide-$pid.json")

  private fun readOrNull(file: Path): RunInfo? {
    val bytes = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
    if (bytes.size > MAX_BYTES) return null
    return try {
      JSON.decodeFromString(RunInfo.serializer(), bytes.toString(Charsets.UTF_8))
    }
    catch (_: IllegalArgumentException) {
      // SerializationException is one: not a run file we can read.
      null
    }
  }

  private fun encode(info: RunInfo): ByteArray = JSON.encodeToString(RunInfo.serializer(), info).toByteArray(Charsets.UTF_8)

  companion object {
    private val NAME = Regex("^ide-[0-9]{1,19}\\.json$")
    private const val MAX_BYTES = 1 shl 20
    private val JSON = Json {
      ignoreUnknownKeys = true
      prettyPrint = true
    }

    /**
     * Whether the process [pid] runs and started at [startedAt] (within a second; another start time means the pid was reused).
     * When its start time cannot be read, a live pid counts as alive.
     */
    fun processAlive(pid: Long, startedAt: Long): Boolean {
      val handle = ProcessHandle.of(pid).orElse(null) ?: return false
      if (!handle.isAlive) return false
      val start = handle.info().startInstant().orElse(null) ?: return true
      return kotlin.math.abs(start.toEpochMilli() - startedAt) <= 1_000
    }
  }
}
