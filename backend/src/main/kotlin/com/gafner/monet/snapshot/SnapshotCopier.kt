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

  /** The tree was refused at [path] (relative to the source, `.` for the source folder itself) for [reason]. Nothing is left in the target. */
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
      createPrivateDir(target)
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
  }

  private fun walk(srcDir: Path, dstDir: Path, prefix: String, run: Run) {
    val entries = Files.newDirectoryStream(srcDir).use { it.toList() }.sortedBy { it.fileName.toString() }
    for (entry in entries) {
      run.job.ensureActive()
      val name = entry.fileName.toString()
      val rel = prefix + name
      if (run.started.elapsedNow() > timeout) refuse(rel, "the copy took longer than the time limit of $timeout")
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

  /** Files under `resources/` that could change what the generated plugin is or does beyond its own code and assets. */
  private fun checkResource(rel: String) {
    if (!rel.startsWith("resources/")) return
    val lower = rel.lowercase()
    val forbidden = lower.endsWith(".xml") || lower.endsWith(".class") || lower.endsWith(".jar") || lower.endsWith(".kotlin_module")
    if (forbidden) refuse(rel, "this kind of file is not allowed under resources/ (no .xml, .class, .jar or .kotlin_module)")
  }

  private fun attributes(p: Path, rel: String): PosixFileAttributes = try {
    Files.readAttributes(p, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
  }
  catch (e: IOException) {
    refuse(rel, "cannot read it: ${e.javaClass.simpleName}")
  }

  private fun createPrivateDir(dir: Path) {
    val perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    try {
      Files.createDirectories(dir.parent)
      Files.createDirectory(dir, perms)
    }
    catch (_: FileAlreadyExistsException) {
      if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw IOException("target exists and is not a folder: $dir")
    }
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
}
