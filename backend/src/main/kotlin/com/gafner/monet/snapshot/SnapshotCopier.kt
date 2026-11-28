package com.gafner.monet.snapshot

import com.gafner.monet.store.CustomizationId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A private, immutable copy of a customization's source folder, and the hash of that copy. [files] are relative, `/`-separated, sorted. */
data class Snapshot(val id: CustomizationId, val dir: Path, val hash: String, val files: List<String>)

sealed interface SnapshotResult {
  data class Ok(val snapshot: Snapshot) : SnapshotResult

  /** The tree was refused at [path] (relative to the source, `.` for the source folder itself) for [reason]. Whatever this call created is removed. */
  data class Refused(val path: String, val reason: String) : SnapshotResult
}

/**
 * Copies a customization's source folder (which Claude edits) into [target], so that what gets compiled cannot change mid-apply.
 *
 * Never follows a link: a symbolic link, a hard link (link count above 1) and any file that is not a plain file or folder
 * (FIFO, socket, device) is refused, and only plain files are ever opened, with `NOFOLLOW_LINKS`. The hash is computed over the
 * **copied** tree after the copy, so it describes exactly what was copied.
 *
 * Limits: [maxFiles] files, [maxBytes] bytes, [timeout] of wall clock (checked before each file; `withTimeout` would run on
 * virtual time in tests and cannot interrupt a blocking read anyway). [afterEachFile] is a test hook, called with the relative
 * path after each file is copied.
 *
 * [target] must not exist: it is created here (0700) and removed again on any failure. A concurrent swap by the same user
 * (folder to link, file to FIFO) while the copy runs is out of scope.
 */
class SnapshotCopier(
  private val maxFiles: Int = 2000,
  private val maxBytes: Long = 20L shl 20,
  private val timeout: Duration = 30.seconds,
  private val afterEachFile: (String) -> Unit = {},
) {
  private class RefusedException(val path: String, val reason: String) : Exception(null, null, false, false)

  private class Run(val job: Job, val target: Path) {
    val started = TimeSource.Monotonic.markNow()
    val files = ArrayList<String>()
    var bytes = 0L
  }

  suspend fun copy(source: Path, target: Path, id: CustomizationId): SnapshotResult = withContext(Dispatchers.IO) {
    val run = Run(currentCoroutineContext().job, target)
    try {
      val rootAttrs = attributes(source, ".")
      if (!rootAttrs.isDirectory) refuse(".", "the source is not a folder")
      // Strict: a target that already exists is an error, and is never deleted by us (only what this call created is).
      try {
        Files.createDirectories(target.parent)
        Files.createDirectory(target, PRIVATE_DIR)
      }
      catch (_: FileAlreadyExistsException) {
        return@withContext SnapshotResult.Refused(".", "the target already exists")
      }
    }
    catch (e: RefusedException) {
      return@withContext SnapshotResult.Refused(e.path, e.reason)
    }
    catch (e: IOException) {
      return@withContext SnapshotResult.Refused(".", "could not copy: ${e.javaClass.simpleName}: ${e.message}")
    }
    // From here the target is ours: on any failure it is removed, and anything but a refusal propagates unchanged.
    try {
      walk(source, target, "", run)
      run.files.sort()
      SnapshotResult.Ok(Snapshot(id, target, TreeHash.of(target), run.files.toList()))
    }
    catch (e: RefusedException) {
      deleteQuietly(target)
      SnapshotResult.Refused(e.path, e.reason)
    }
    catch (e: IOException) {
      deleteQuietly(target)
      SnapshotResult.Refused(".", "could not copy: ${e.javaClass.simpleName}: ${e.message}")
    }
    catch (t: Throwable) {
      deleteQuietly(target) // includes CancellationException: cleaned up, then rethrown
      throw t
    }
  }

  private fun walk(srcDir: Path, dstDir: Path, prefix: String, run: Run) {
    val entries = Files.newDirectoryStream(srcDir).use { it.toList() }.sortedBy { it.fileName.toString() }
    for (entry in entries) {
      run.job.ensureActive()
      val name = entry.fileName.toString()
      val rel = prefix + name
      if (run.started.elapsedNow() > timeout) refuse(rel, "the copy took longer than the time limit of $timeout")
      checkName(name, rel)
      val attrs = attributes(entry, rel)
      when {
        attrs.isSymbolicLink -> refuse(rel, "a symbolic link is not allowed")
        attrs.isDirectory -> {
          val sub = dstDir.resolve(name)
          createPrivateDir(sub)
          walk(entry, sub, "$rel/", run)
        }
        attrs.isRegularFile -> {
          if ((Files.getAttribute(entry, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as Int) > 1) refuse(rel, "a hard link is not allowed")
          checkResource(rel)
          if (run.files.size >= maxFiles) refuse(rel, "more than $maxFiles files")
          if (run.bytes + attrs.size() > maxBytes) refuse(rel, "more than ${maxBytes shr 20} MB in total")
          copyFile(entry, dstDir.resolve(name), rel, run)
          run.files += rel
          afterEachFile(rel)
        }
        else -> refuse(rel, "not a regular file or folder")
      }
    }
  }

  private fun copyFile(from: Path, to: Path, rel: String, run: Run) {
    val perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    Files.newInputStream(from, LinkOption.NOFOLLOW_LINKS).use { input ->
      Files.newByteChannel(to, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), perms).use { ch ->
        val buf = java.nio.ByteBuffer.allocate(64 * 1024)
        while (true) {
          val n = input.read(buf.array())
          if (n < 0) break
          run.bytes += n
          if (run.bytes > maxBytes) refuse(rel, "more than ${maxBytes shr 20} MB in total")
          buf.limit(n).position(0)
          while (buf.hasRemaining()) ch.write(buf)
          buf.clear()
        }
      }
    }
  }

  /**
   * Every file and folder name is ASCII letters, digits, `.`, `_`, `-` and space. File systems (APFS, NTFS) fold case with full
   * Unicode and normalize, so `re\u017Fources` (long s) or an NFD name would alias `resources` after the rules below ran on the
   * copied name. Refusing everything else leaves only ASCII case to fold, which the resource rules compare case-insensitively.
   */
  private fun checkName(name: String, rel: String) {
    if (!NAME.matches(name)) refuse(rel, "refused: file names may use only ASCII letters, digits, '.', '_', '-' and space")
  }

  /**
   * The rules for `resources/` (spec 6.3): no `META-INF/plugin.xml`, no `.class`, `.jar` or `.kotlin_module`, and `.xml` only
   * under `META-INF/` (theme files) and `messages/`. Segments are compared case-insensitively: on a case-insensitive file
   * system (macOS, Windows) `Resources/META-INF/plugin.xml` is the same file as `resources/META-INF/plugin.xml`.
   */
  private fun checkResource(rel: String) {
    val segments = rel.split('/')
    if (!segments[0].equals("resources", ignoreCase = true)) return
    val name = segments.last().lowercase()
    val area = segments.getOrNull(1)?.takeIf { segments.size > 2 }?.lowercase()
    val pluginXml = area == "meta-inf" && name == "plugin.xml"
    val binary = name.endsWith(".class") || name.endsWith(".jar") || name.endsWith(".kotlin_module")
    val strayXml = name.endsWith(".xml") && area != "meta-inf" && area != "messages"
    if (pluginXml || binary || strayXml) {
      refuse(rel, "not allowed under resources/: META-INF/plugin.xml, .class, .jar, .kotlin_module, and .xml outside META-INF/ and messages/")
    }
  }

  private fun attributes(p: Path, rel: String): PosixFileAttributes = try {
    Files.readAttributes(p, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
  }
  catch (e: IOException) {
    refuse(rel, "cannot read it: ${e.javaClass.simpleName}")
  }

  private fun createPrivateDir(dir: Path) {
    Files.createDirectory(dir, PRIVATE_DIR)
  }

  /** Removes what this copy created. Only plain files and folders are in there, and links are never followed. */
  private fun deleteQuietly(dir: Path) {
    try {
      if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
      Files.newDirectoryStream(dir).use { s ->
        for (e in s) {
          if (Files.isDirectory(e, LinkOption.NOFOLLOW_LINKS)) deleteQuietly(e) else Files.deleteIfExists(e)
        }
      }
      Files.deleteIfExists(dir)
    }
    catch (_: IOException) {
    }
  }

  private fun refuse(path: String, reason: String): Nothing = throw RefusedException(path, reason)

  private companion object {
    val NAME = Regex("[A-Za-z0-9._ -]+")
    val PRIVATE_DIR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
  }
}
