package com.gafner.monet.store

import com.gafner.monet.snapshot.Snapshot
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * The applied store: the last good build of every customization, kept outside the source folder and the plugins folder.
 *
 * ```
 * <root>/<hash12>/builds/<treeHash>/snapshot/        the copied source
 * <root>/<hash12>/builds/<treeHash>/monet-<hash12>.jar
 * <root>/<hash12>/{current,lastgood,inflight,pending}   one- or two-line marker files
 * <root>/<hash12>/id                                the customization id, so [ids] can name what is stored
 * <root>/<hash12>/staging/<uuid>/                    where a snapshot is copied before [commit]
 * ```
 *
 * Markers are small files written with `replaceSecureFile` (forced to disk). `current` and `lastgood` hold a tree hash.
 * `inflight` and `pending` hold the customization id on the first line and the tree hash of a stored build on the second
 * (never an absolute path, so the store can move with the IDE config): `inflight` is the build that startup installs after
 * the old plugin was uninstalled for a replace (spec 6.3 step 6), `pending` a build that waits for a restart. [prune] keeps
 * every build a mark names. All folders are 0700 and files 0600; every folder is made through [paths].
 *
 * Only write calls create folders: reading, listing and clearing never do.
 *
 * @param root normally `paths.applied`
 */
class AppliedStore(private val paths: MonetPaths, private val root: Path = paths.applied) {
  private fun idDir(id: CustomizationId): Path = root.resolve(id.hash12)

  private fun buildPath(id: CustomizationId, hash: String): Path = idDir(id).resolve(BUILDS).resolve(checkedHash(hash))

  private fun secureIdDir(id: CustomizationId): Path = paths.ensureSecureDir(idDir(id))

  private fun secureBuildsDir(id: CustomizationId): Path = paths.ensureSecureDir(idDir(id).resolve(BUILDS))

  /** A fresh, not yet existing folder for [SnapshotCopier][com.gafner.monet.snapshot.SnapshotCopier] to copy into; [commit] takes it over. */
  fun newStagingDir(id: CustomizationId): Path = paths.ensureSecureDir(idDir(id).resolve(STAGING)).resolve(UUID.randomUUID().toString())

  /**
   * Stores [snapshot] and [jar] as build `<snapshot.hash>`. The snapshot folder is moved in (copied when it cannot be moved),
   * the jar is copied under the stable name. Returns the stored jar.
   *
   * When a build of the same hash is already stored with its snapshot, that build folder is never removed: the same tree hash
   * means the same content, so its snapshot is kept, [snapshot]'s folder is dropped (unless it is the stored one itself), and only
   * the jar is replaced, atomically (a forced temp file in the build folder, then an atomic move over the jar). There is no moment
   * at which the build, or the only copy of its snapshot, is missing.
   */
  fun commit(snapshot: Snapshot, jar: Path): Path {
    val id = snapshot.id
    writeId(id)
    val build = buildPath(id, snapshot.hash)
    val storedSnapshot = build.resolve(SNAPSHOT)
    if (Files.isDirectory(storedSnapshot, LinkOption.NOFOLLOW_LINKS)) {
      val target = build.resolve(id.jarName)
      paths.replaceSecureFile(target, Files.readAllBytes(jar))
      if (snapshot.dir.toAbsolutePath().normalize() != storedSnapshot.toAbsolutePath().normalize()) deleteTree(snapshot.dir)
      return target
    }
    val tmp = secureBuildsDir(id).resolve("${build.fileName}.${UUID.randomUUID()}.tmp")
    paths.ensureSecureDir(tmp)
    try {
      moveOrCopyTree(snapshot.dir, tmp.resolve(SNAPSHOT))
      paths.createSecureFile(tmp.resolve(id.jarName), Files.readAllBytes(jar))
      deleteTree(build)
      Files.move(tmp, build)
    }
    catch (t: Throwable) {
      // Rethrown: this only removes the half-written build.
      deleteTree(tmp)
      throw t
    }
    return build.resolve(id.jarName)
  }

  /** Makes [hash] the current build; the build that was current becomes the last good one. */
  fun setCurrent(id: CustomizationId, hash: String) {
    val dir = secureIdDir(id)
    writeId(id)
    val old = readMarker(dir.resolve(CURRENT))?.lineSequence()?.firstOrNull()
    if (old != null && old != hash) writeMarker(dir.resolve(LAST_GOOD), old)
    writeMarker(dir.resolve(CURRENT), checkedHash(hash))
  }

  fun currentHash(id: CustomizationId): String? = hashMarker(id, CURRENT)

  fun currentJar(id: CustomizationId): Path? = jarOf(id, currentHash(id))

  fun lastGoodJar(id: CustomizationId): Path? = jarOf(id, hashMarker(id, LAST_GOOD))

  /** The stored snapshot of build [hash], or null when there is none. */
  fun snapshotDir(id: CustomizationId, hash: String): Path? =
    buildPath(id, hash).resolve(SNAPSHOT).takeIf { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }

  /**
   * Marks that the build at [jar] is the one to install after the old plugin was uninstalled for a replace: a crash in between
   * leaves the mark, so startup can install it. [jar] must be a jar this store returned ([commit], [currentJar], [lastGoodJar]);
   * only its tree hash is written.
   */
  fun markInFlight(id: CustomizationId, jar: Path) = writeMark(id, IN_FLIGHT, jar)

  fun inFlight(): List<Pair<CustomizationId, Path>> = listMarks(IN_FLIGHT)

  fun clearInFlight(id: CustomizationId) {
    Files.deleteIfExists(idDir(id).resolve(IN_FLIGHT))
  }

  /** Marks that the build at [jar] (a stored jar, as for [markInFlight]) waits for a restart to take effect. */
  fun markPending(id: CustomizationId, jar: Path) = writeMark(id, PENDING, jar)

  fun pending(): List<Pair<CustomizationId, Path>> = listMarks(PENDING)

  /**
   * The [pending] marks written at or after [since] (by the mark file's last-modified time, which every [markPending] renews).
   * [since] is compared by its whole second, cut down: a filesystem that keeps whole seconds must never leave out a mark written
   * just after [since]. A mark whose time cannot be read is listed.
   */
  fun pendingSince(since: Instant): List<Pair<CustomizationId, Path>> = listMarks(PENDING, since.truncatedTo(ChronoUnit.SECONDS))

  fun clearPending(id: CustomizationId) {
    Files.deleteIfExists(idDir(id).resolve(PENDING))
  }

  /**
   * The customizations this store holds builds of, by their `id` file (written at [commit] and [setCurrent]), sorted. A folder
   * whose `id` file is missing, unreadable, not a customization id, or not the id of that folder's hash is skipped.
   */
  fun ids(): List<CustomizationId> {
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return emptyList()
    val result = ArrayList<CustomizationId>()
    Files.newDirectoryStream(root).use { dirs ->
      for (dir in dirs) {
        val id = readMarker(dir.resolve(ID))?.let { CustomizationId.parse(it) } ?: continue
        if (id.hash12 == dir.fileName.toString()) result += id
      }
    }
    return result.sortedBy { it.value }
  }

  /** Removes everything stored for [id]. */
  fun drop(id: CustomizationId) {
    deleteTree(idDir(id))
  }

  /**
   * Keeps the newest [keep] builds, and always the current one, the last good one and every build an in-flight or pending mark
   * names (so the result can hold more than [keep]). Leftover staging folders and half-written `.tmp` folders under `builds` are
   * removed. When a marker of [id] exists but cannot be read, nothing is deleted. Not to be called while a [commit] for the
   * same id runs (its `.tmp` folder would be taken for a leftover).
   */
  fun prune(id: CustomizationId, keep: Int = 3) {
    val dir = idDir(id)
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
    val protected = HashSet<String>()
    for (name in listOf(CURRENT, LAST_GOOD, IN_FLIGHT, PENDING)) {
      val file = dir.resolve(name)
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) continue
      val text = try {
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.readString(file) else return
      }
      catch (_: IOException) {
        return
      }
      val hash = text.trim().lines().last()
      if (!HASH.matches(hash)) return
      protected += hash
    }
    val buildsDir = dir.resolve(BUILDS)
    if (Files.isDirectory(buildsDir, LinkOption.NOFOLLOW_LINKS)) {
      val all = Files.newDirectoryStream(buildsDir).use { it.toList() }
      for (leftover in all.filter { it.fileName.toString().endsWith(".tmp") }) deleteTree(leftover)
      val builds = all.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) && !it.fileName.toString().endsWith(".tmp") }
      val (kept, others) = builds.partition { it.fileName.toString() in protected }
      val room = (keep - kept.size).coerceAtLeast(0)
      val newestFirst = others.sortedWith(compareByDescending<Path> { Files.getLastModifiedTime(it) }.thenByDescending { it.fileName.toString() })
      for (build in newestFirst.drop(room)) deleteTree(build)
    }
    deleteTree(dir.resolve(STAGING))
  }

  private fun hashMarker(id: CustomizationId, name: String): String? =
    readMarker(idDir(id).resolve(name))?.lineSequence()?.firstOrNull()?.takeIf { HASH.matches(it) }

  private fun jarOf(id: CustomizationId, hash: String?): Path? {
    if (hash == null) return null
    return buildPath(id, hash).resolve(id.jarName).takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
  }

  private fun writeMark(id: CustomizationId, name: String, jar: Path) {
    val hash = jar.parent?.fileName?.toString()
    require(hash != null && HASH.matches(hash) && jar.normalize() == buildPath(id, hash).resolve(id.jarName).normalize()) {
      "not a jar of this store: $jar"
    }
    writeMarker(secureIdDir(id).resolve(name), "$id\n$hash")
  }

  /**
   * The marks named [name], with each jar resolved against this store's root. A mark that is not ours or not readable is skipped,
   * and so is one last modified before [since] (when given).
   */
  private fun listMarks(name: String, since: Instant? = null): List<Pair<CustomizationId, Path>> {
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return emptyList()
    val result = ArrayList<Pair<CustomizationId, Path>>()
    Files.newDirectoryStream(root).use { dirs ->
      for (dir in dirs) {
        val file = dir.resolve(name)
        val lines = readMarker(file)?.lines() ?: continue
        if (since != null && modifiedBefore(file, since)) continue
        val id = lines.getOrNull(0)?.let { CustomizationId.parse(it) } ?: continue
        // The folder name must be the hash of the id inside, else the mark is not ours.
        if (id.hash12 != dir.fileName.toString()) continue
        val hash = lines.getOrNull(1)?.takeIf { HASH.matches(it) } ?: continue
        result += id to buildPath(id, hash).resolve(id.jarName)
      }
    }
    return result.sortedBy { it.first.value }
  }

  private fun modifiedBefore(file: Path, since: Instant): Boolean = try {
    Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(since)
  }
  catch (_: IOException) {
    false
  }

  private fun readMarker(file: Path): String? = try {
    if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.readString(file).trim() else null
  }
  catch (_: IOException) {
    null
  }

  private fun writeId(id: CustomizationId) {
    val file = secureIdDir(id).resolve(ID)
    if (readMarker(file) != id.value) writeMarker(file, id.value)
  }

  private fun writeMarker(file: Path, text: String) = paths.replaceSecureFile(file, text.toByteArray(Charsets.UTF_8))

  private fun checkedHash(hash: String): String {
    require(HASH.matches(hash)) { "not a build hash: $hash" }
    return hash
  }

  private fun moveOrCopyTree(from: Path, to: Path) {
    require(Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) { "snapshot folder is missing: $from" }
    try {
      Files.move(from, to)
    }
    catch (_: IOException) {
      copyTree(from, to)
      deleteTree(from)
    }
  }

  private fun copyTree(from: Path, to: Path) {
    paths.ensureSecureDir(to)
    Files.walk(from).use { walk ->
      for (source in walk) {
        if (source == from) continue
        val target = to.resolve(from.relativize(source).toString())
        when {
          Files.isSymbolicLink(source) -> throw IOException("refusing a link in the snapshot: $source")
          Files.isDirectory(source) -> paths.ensureSecureDir(target)
          else -> paths.createSecureFile(target, Files.readAllBytes(source))
        }
      }
    }
  }

  @OptIn(ExperimentalPathApi::class)
  private fun deleteTree(path: Path) {
    // NOFOLLOW so that a link planted in the store is removed, never followed.
    if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) path.deleteRecursively()
  }

  private companion object {
    const val BUILDS = "builds"
    const val STAGING = "staging"
    const val SNAPSHOT = "snapshot"
    const val CURRENT = "current"
    const val LAST_GOOD = "lastgood"
    const val IN_FLIGHT = "inflight"
    const val PENDING = "pending"
    const val ID = "id"
    val HASH = Regex("[0-9A-Za-z]{1,128}")
  }
}
