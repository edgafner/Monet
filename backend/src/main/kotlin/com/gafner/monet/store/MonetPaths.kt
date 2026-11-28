package com.gafner.monet.store

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.ByteBuffer
import java.util.UUID

/** A folder that is not what Monet requires (a link, someone else's, or not mode 0700). Monet refuses to use it. */
class InsecureFolderException(val path: Path, val reason: String) : IOException("Refusing to use $path: $reason")

/**
 * Every folder Monet reads or writes. Folders are 0700 and files 0600, set at creation.
 *
 * @param home the user's home; the work folder is `<home>/.monet`
 * @param privateRoot the private folder (run file, seen IDEs), per OS, see [privateRootFor]
 * @param ideConfig the IDE's config folder; the applied store is `<ideConfig>/monet/applied`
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
  val applied: Path = ideConfig.resolve("monet").resolve("applied")

  /**
   * Creates [dir] (and missing parents) when absent, mode 0700, then checks it without following links: a real directory,
   * owned by the current user, mode exactly 0700. Throws [InsecureFolderException] otherwise.
   */
  fun ensureSecureDir(dir: Path): Path {
    dir.parent?.let { Files.createDirectories(it) }
    try {
      Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(DIR_PERMISSIONS))
      // The umask may have removed bits at creation; the folder is ours, so make the mode exact.
      Files.setPosixFilePermissions(dir, DIR_PERMISSIONS)
    }
    catch (_: FileAlreadyExistsException) {
      // Already there (or a link): the checks below decide.
    }
    val attrs = Files.readAttributes(dir, java.nio.file.attribute.PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (attrs.isSymbolicLink) throw InsecureFolderException(dir, "it is a symbolic link")
    if (!attrs.isDirectory) throw InsecureFolderException(dir, "it is not a directory")
    val user = System.getProperty("user.name")
    if (attrs.owner().name != user) throw InsecureFolderException(dir, "owned by ${attrs.owner().name}, not $user")
    if (attrs.permissions() != DIR_PERMISSIONS) {
      throw InsecureFolderException(dir, "mode is ${PosixFilePermissions.toString(attrs.permissions())}, not rwx------")
    }
    return dir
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

  /** Writes [bytes] to a new 0600 temp file next to [file], then moves it over [file]. No temp file is left behind. */
  fun replaceSecureFile(file: Path, bytes: ByteArray) {
    val temp = file.resolveSibling("${file.fileName}.${UUID.randomUUID()}.tmp")
    var moved = false
    try {
      createSecureFile(temp, bytes)
      try {
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      }
      catch (_: AtomicMoveNotSupportedException) {
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
      }
      moved = true
    }
    finally {
      if (!moved) Files.deleteIfExists(temp)
    }
  }

  /** The source folder of [id]: a real folder directly under [customizations] (not a link, not a file), else null. */
  fun sourceDirOf(id: CustomizationId): Path? {
    val dir = customizations.resolve(id.value)
    return if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) dir else null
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
