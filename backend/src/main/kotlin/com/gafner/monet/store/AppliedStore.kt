package com.gafner.monet.store

import com.gafner.monet.snapshot.Snapshot
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * The applied store: the last good build of every customization, kept outside the source folder and the plugins folder.
 *
 * ```
 * <root>/<hash12>/builds/<treeHash>/snapshot/        the copied source
 * <root>/<hash12>/builds/<treeHash>/monet-<hash12>.jar
 * <root>/<hash12>/{current,lastgood,inflight,pending}   one-line marker files
 * <root>/<hash12>/staging/<uuid>/                    where a snapshot is copied before [commit]
 * ```
 *
 * Markers are small files written with `replaceSecureFile`. `current` and `lastgood` hold a tree hash; `inflight` (an
 * uninstall for a replace is under way) and `pending` (an install waits for a restart) hold the customization id on the first
 * line and the jar path on the second, since the folder name is only the hash of the id. All folders are 0700, files 0600.
 */
class AppliedStore(private val root: Path) {
  // [root] is a managed root of this helper: every folder from it down is created 0700 and checked, links refused.
  private val paths = MonetPaths(root, root, root)

  private fun idDir(id: CustomizationId): Path = paths.ensureSecureDir(root.resolve(id.hash12))

  private fun buildsDir(id: CustomizationId): Path = paths.ensureSecureDir(idDir(id).resolve(BUILDS))

  private fun buildDir(id: CustomizationId, hash: String): Path = buildsDir(id).resolve(checkedHash(hash))

  /** A fresh, not yet existing folder for [SnapshotCopier][com.gafner.monet.snapshot.SnapshotCopier] to copy into; [commit] takes it over. */
  fun newStagingDir(id: CustomizationId): Path = paths.ensureSecureDir(idDir(id).resolve(STAGING)).resolve(UUID.randomUUID().toString())

  /**
   * Stores [snapshot] and [jar] as build `<snapshot.hash>`. The snapshot folder is moved in (copied when it cannot be moved),
   * the jar is copied under the stable name. An already stored build of the same hash is replaced. Returns the stored jar.
   */
  fun commit(snapshot: Snapshot, jar: Path): Path {
    val id = snapshot.id
    val build = buildDir(id, snapshot.hash)
    val tmp = buildsDir(id).resolve("${build.fileName}.${UUID.randomUUID()}.tmp")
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
    val dir = idDir(id)
    val old = readMarker(dir.resolve(CURRENT))?.lineSequence()?.firstOrNull()
    if (old != null && old != hash) writeMarker(dir.resolve(LAST_GOOD), old)
    writeMarker(dir.resolve(CURRENT), checkedHash(hash))
  }

  fun currentHash(id: CustomizationId): String? = hashMarker(id, CURRENT)

  fun currentJar(id: CustomizationId): Path? = jarOf(id, currentHash(id))

  fun lastGoodJar(id: CustomizationId): Path? = jarOf(id, hashMarker(id, LAST_GOOD))

  /** The stored snapshot of build [hash], or null when there is none. */
  fun snapshotDir(id: CustomizationId, hash: String): Path? =
    buildDir(id, hash).resolve(SNAPSHOT).takeIf { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }

  /** Marks that the plugin at [jar] is being uninstalled for a replace: a crash now leaves the mark, so startup can put it back. */
  fun markInFlight(id: CustomizationId, jar: Path) = writeMarker(idDir(id).resolve(IN_FLIGHT), "$id\n$jar")

  fun inFlight(): List<Pair<CustomizationId, Path>> = listMarks(IN_FLIGHT)

  fun clearInFlight(id: CustomizationId) = Files.deleteIfExists(idDir(id).resolve(IN_FLIGHT)).let { }

  /** Marks that the plugin at [jar] is waiting for a restart to take effect. */
  fun markPending(id: CustomizationId, jar: Path) = writeMarker(idDir(id).resolve(PENDING), "$id\n$jar")

  fun pending(): List<Pair<CustomizationId, Path>> = listMarks(PENDING)

  fun clearPending(id: CustomizationId) = Files.deleteIfExists(idDir(id).resolve(PENDING)).let { }

  /** Removes everything stored for [id]. */
  fun drop(id: CustomizationId) {
    deleteTree(root.resolve(id.hash12))
  }

  /**
   * Keeps the newest [keep] builds, and always the current and the last good one (so the result can hold more than [keep]
   * when those are old). Leftover staging folders are removed as well.
   */
  fun prune(id: CustomizationId, keep: Int = 3) {
    val dir = root.resolve(id.hash12)
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
    val protected = setOfNotNull(currentHash(id), hashMarker(id, LAST_GOOD))
    val builds = Files.newDirectoryStream(buildsDir(id)).use { entries ->
      entries.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) && !it.fileName.toString().endsWith(".tmp") }
    }
    val (kept, others) = builds.partition { it.fileName.toString() in protected }
    val room = (keep - kept.size).coerceAtLeast(0)
    val newestFirst = others.sortedWith(compareByDescending<Path> { Files.getLastModifiedTime(it) }.thenByDescending { it.fileName.toString() })
    for (build in newestFirst.drop(room)) deleteTree(build)
    deleteTree(dir.resolve(STAGING))
  }

  private fun hashMarker(id: CustomizationId, name: String): String? =
    readMarker(root.resolve(id.hash12).resolve(name))?.lineSequence()?.firstOrNull()?.takeIf { HASH.matches(it) }

  private fun jarOf(id: CustomizationId, hash: String?): Path? {
    if (hash == null) return null
    return root.resolve(id.hash12).resolve(BUILDS).resolve(hash).resolve(id.jarName).takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
  }

  private fun listMarks(name: String): List<Pair<CustomizationId, Path>> {
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return emptyList()
    val result = ArrayList<Pair<CustomizationId, Path>>()
    Files.newDirectoryStream(root).use { dirs ->
      for (dir in dirs) {
        val lines = readMarker(dir.resolve(name))?.lines() ?: continue
        val id = lines.getOrNull(0)?.let { CustomizationId.parse(it) } ?: continue
        // The folder name must be the hash of the id inside, else the mark is not ours.
        if (id.hash12 != dir.fileName.toString()) continue
        val jar = lines.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: continue
        result += id to Path.of(jar)
      }
    }
    return result.sortedBy { it.first.value }
  }

  private fun readMarker(file: Path): String? = try {
    if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.readString(file).trim() else null
  }
  catch (_: IOException) {
    null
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
    val HASH = Regex("[0-9A-Za-z]{1,128}")
  }
}
