package com.gafner.monet.store

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID

/** A folder that is not what Monet requires (a link, someone else's, or not mode 0700). Monet refuses to use it. */
class InsecureFolderException(val path: Path, val reason: String) : IOException("Refusing to use $path: $reason")

/**
 * Every folder Monet reads or writes. Folders are 0700 and files 0600, set at creation.
 *
 * @param home the user's home; the work folder is `<home>/.monet`
 * @param privateRoot the private folder (run file, seen IDEs), per OS, see [privateRootFor]
 * @param ideConfig the IDE's config folder; Monet's folder there is `<ideConfig>/monet`, the applied store `<ideConfig>/monet/applied`
 */
class MonetPaths(home: Path, privateRoot: Path, ideConfig: Path) {
  val work: Path = home.resolve(".monet")
  val customizations: Path = work.resolve("customizations")
  val trash: Path = work.resolve("trash")
  val screenshots: Path = work.resolve("screenshots")
  val state: Path = work.resolve("state")
  val privateDir: Path = privateRoot
  val run: Path = privateRoot.resolve("run")
  val seenIdes: Path = privateRoot.resolve("seen-ides")
  /** `<ideConfig>/monet`: Monet's own folder in the IDE config, a managed root. */
  val monetConfig: Path = ideConfig.resolve("monet")
  val applied: Path = monetConfig.resolve("applied")

  private val managedRoots: List<Path> = listOf(work, privateRoot, monetConfig).map { it.normalize() }

  /**
   * Makes [dir] a secure folder and returns it. When [dir] is a managed root ([work], [privateDir], [monetConfig]) or below
   * one, every component from that root down to [dir] is created with mode 0700 when absent and checked without following
   * links: a real directory, owned by the current user, mode exactly 0700. Ancestors of the managed root are only created
   * when missing (default mode) and never changed or checked. A [dir] outside every managed root gets the same treatment
   * for the leaf only. Throws [InsecureFolderException] when any checked component fails.
   */
  fun ensureSecureDir(dir: Path): Path {
    val target = dir.normalize()
    val root = managedRoots.firstOrNull { target.startsWith(it) }
    if (root == null) {
      target.parent?.let { Files.createDirectories(it) }
      secureOne(target)
      return dir
    }
    root.parent?.let { Files.createDirectories(it) }
    var current: Path = root
    secureOne(current)
    for (name in root.relativize(target)) {
      if (name.toString().isEmpty()) continue
      current = current.resolve(name)
      secureOne(current)
    }
    return dir
  }

  private fun secureOne(dir: Path) {
    try {
      // The 0700 attribute is applied at creation (umask only removes bits); an existing folder is only checked, never chmod-ed.
      Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(DIR_PERMISSIONS))
    }
    catch (_: FileAlreadyExistsException) {
      // Already there (or a link): the checks below decide.
    }
    val attrs = Files.readAttributes(dir, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (attrs.isSymbolicLink) throw InsecureFolderException(dir, "it is a symbolic link")
    if (!attrs.isDirectory) throw InsecureFolderException(dir, "it is not a directory")
    val user = System.getProperty("user.name")
    if (attrs.owner().name != user) throw InsecureFolderException(dir, "owned by ${attrs.owner().name}, not $user")
    if (attrs.permissions() != DIR_PERMISSIONS) {
      throw InsecureFolderException(dir, "mode is ${PosixFilePermissions.toString(attrs.permissions())}, not rwx------")
    }
  }

  /** Creates [file] with [bytes], mode 0600 from the first byte. Throws [FileAlreadyExistsException] when it exists. */
  fun createSecureFile(file: Path, bytes: ByteArray) {
    Files.newByteChannel(
      file,
      setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
      PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS),
    ).use { channel ->
      val buffer = ByteBuffer.wrap(bytes)
      while (buffer.hasRemaining()) channel.write(buffer)
    }
  }

  /**
   * Writes [bytes] to a new 0600 temp file next to [file], forces it to disk, then moves it over [file] (and, best effort,
   * forces the folder). No temp file is left behind.
   */
  fun replaceSecureFile(file: Path, bytes: ByteArray) {
    val temp = file.resolveSibling("${file.fileName}.${UUID.randomUUID()}.tmp")
    var moved = false
    try {
      writeAndForce(temp, bytes)
      try {
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      }
      catch (_: AtomicMoveNotSupportedException) {
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
      }
      moved = true
      forceFolder(file.parent)
    }
    finally {
      if (!moved) Files.deleteIfExists(temp)
    }
  }

  private fun writeAndForce(file: Path, bytes: ByteArray) {
    Files.newByteChannel(
      file,
      setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
      PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS),
    ).use { channel ->
      val buffer = ByteBuffer.wrap(bytes)
      while (buffer.hasRemaining()) channel.write(buffer)
      (channel as? FileChannel)?.force(true)
    }
  }

  /** Best effort: makes the rename durable. Some platforms cannot open a folder for reading; then the rename is still atomic. */
  private fun forceFolder(dir: Path?) {
    if (dir == null) return
    try {
      FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
    }
    catch (_: IOException) {
      // Not supported here: nothing more to do.
    }
  }

  /**
   * What the user should do about [e]: the folder must be a real folder of theirs with mode 700, and the `chmod` that sets the
   * mode (the usual cause). The work folder itself is named `~/.monet`.
   */
  fun adviceFor(e: InsecureFolderException): String {
    val shown = if (e.path.normalize() == work.normalize()) "~/.monet" else e.path.toString()
    val arg = if (shown.any { it.isWhitespace() || it == '\'' }) "'" + shown.replace("'", "'\\''") + "'" else shown
    return "$shown must be mode 700: run chmod 700 $arg (Monet refuses it: ${e.reason})"
  }

  /** The source folder of [id]: a real folder directly under [customizations] (not a link, not a file), else null. */
  fun sourceDirOf(id: CustomizationId): Path? {
    val dir = customizations.resolve(id.value)
    return if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) dir else null
  }

  /** The ids of the source folders under [customizations] (real folders with a valid id as name), sorted; empty when unreadable. */
  fun sourceIds(): List<CustomizationId> {
    val dir = customizations
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
    return try {
      Files.newDirectoryStream(dir).use { entries ->
        entries.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.mapNotNull { CustomizationId.parse(it.fileName.toString()) }
      }.sortedBy { it.value }
    }
    catch (_: IOException) {
      emptyList()
    }
  }

  companion object {
    private val DIR_PERMISSIONS: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")
    private val FILE_PERMISSIONS: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")

    /** The private folder for [os] (`os.name`): macOS Application Support, Linux XDG data home, Windows APPDATA. */
    fun privateRootFor(os: String, env: Map<String, String>, home: Path): Path = when {
      os.startsWith("Mac") -> home.resolve("Library").resolve("Application Support").resolve("Monet")
      os.startsWith("Windows") -> (env["APPDATA"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: home.resolve("AppData").resolve("Roaming")).resolve("Monet")
      else -> (env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: home.resolve(".local").resolve("share")).resolve("monet")
    }
  }
}
