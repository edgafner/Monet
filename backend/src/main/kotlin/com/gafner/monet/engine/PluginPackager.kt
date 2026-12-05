package com.gafner.monet.engine

import com.gafner.monet.descriptor.DescriptorResult
import com.gafner.monet.gateway.PlatformGateway
import com.gafner.monet.snapshot.Snapshot
import com.gafner.monet.store.CustomizationId
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile
import kotlin.streams.asSequence

sealed interface PackResult {
  /** The finished jar, `outDir/monet-<hash12>.jar`, read back and checked. */
  data class Ok(val jar: Path) : PackResult

  /** Nothing was written (no jar, no temporary file): the jar would not have been what the engine computed, for [reason]. */
  data class Mismatch(val reason: String) : PackResult
}

/**
 * Packs one customization into one jar (spec §6.1): `META-INF/plugin.xml` (the rewritten descriptor), every file the compiler
 * produced under [pack]'s `classes`, and the snapshot's `resources/` files at their path relative to `resources/`. Nothing else.
 *
 * The jar is written to `outDir/monet-<hash12>.tmp.jar` (the IDE's loader reads a descriptor only from a file named `*.jar`; a
 * `<jarName>.tmp` comes back unreadable, null with nothing logged, checked on 263.8311.100), then read back: the descriptor with
 * the IDE's own loader
 * ([PlatformGateway.readDescriptor]) must carry the id the engine computed, and the jar's entries must be exactly the ones
 * intended. Only then is it moved, atomically, to `outDir/<jarName>`, replacing an earlier one.
 */
class PluginPackager(private val gw: PlatformGateway) {
  fun pack(id: CustomizationId, descriptor: DescriptorResult.Ok, classes: Path, snapshot: Snapshot, outDir: Path): PackResult {
    if (snapshot.id != id) return PackResult.Mismatch("the snapshot is of customization ${snapshot.id}, not $id")
    val entries = LinkedHashMap<String, Source>()
    entries[PLUGIN_XML] = Source.Bytes(descriptor.xml.toByteArray(Charsets.UTF_8))
    notPlainOutput(classes)?.let { return it }
    for ((name, file) in compiled(classes)) {
      if (entries.put(name, Source.File(file)) != null) return PackResult.Mismatch("duplicate entry $name: the compiler output has a file at the descriptor's path")
    }
    for (rel in snapshot.files) {
      val name = packedResourceName(rel) ?: continue
      val file = snapshot.dir.resolve(rel)
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return PackResult.Mismatch("the snapshot's $rel is not a plain file")
      if (entries.put(name, Source.File(file)) != null) {
        return PackResult.Mismatch("duplicate entry $name: resource $rel has the same path in the jar as a file already packed")
      }
    }

    Files.createDirectories(outDir)
    val jar = outDir.resolve(id.jarName)
    val tmp = outDir.resolve(id.jarName.removeSuffix(".jar") + ".tmp.jar")
    var moved = false
    try {
      write(tmp, entries)
      check(tmp, id, entries.keys)?.let { return it }
      Files.move(tmp, jar, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      moved = true
      return PackResult.Ok(jar)
    }
    finally {
      if (!moved) Files.deleteIfExists(tmp)
    }
  }

  /** Reads [tmp] back: the IDE's loader must see [id], and the entries must be exactly [expected]. */
  private fun check(tmp: Path, id: CustomizationId, expected: Set<String>): PackResult.Mismatch? {
    val info = gw.readDescriptor(tmp) ?: return PackResult.Mismatch("the IDE cannot read the plugin descriptor in the packed jar")
    if (info.id != id.pluginId) {
      return PackResult.Mismatch("the packed jar's descriptor has id ${info.id}, not ${id.pluginId}")
    }
    val actual = ZipFile(tmp.toFile()).use { zip -> zip.stream().asSequence().map { it.name }.toList() }
    if (actual.size != actual.toSet().size) return PackResult.Mismatch("the packed jar has duplicate entries")
    if (actual.toSet() != expected) {
      val extra = (actual.toSet() - expected).sorted()
      val missing = (expected - actual.toSet()).sorted()
      return PackResult.Mismatch("the packed jar's entries are not the intended ones: extra $extra, missing $missing")
    }
    return null
  }

  /** Every file under [classes] by its `/`-separated path, sorted. Anything but a plain file or folder is a mismatch. */
  private fun compiled(classes: Path): List<Pair<String, Path>> =
    Files.walk(classes).use { stream ->
      stream.asSequence()
        .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
        .map { classes.relativize(it).joinToString("/") to it }
        .sortedBy { it.first }
        .toList()
    }

  /** A mismatch unless [classes] is a folder of plain files and folders only (the compiler's output). */
  private fun notPlainOutput(classes: Path): PackResult.Mismatch? {
    if (!Files.isDirectory(classes, LinkOption.NOFOLLOW_LINKS)) return PackResult.Mismatch("the compiler output $classes is not a folder")
    val odd = Files.walk(classes).use { stream ->
      stream.asSequence().firstOrNull { !Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
    }
    return odd?.let { PackResult.Mismatch("the compiler output has ${classes.relativize(it)}, which is not a plain file") }
  }

  private fun write(tmp: Path, entries: Map<String, Source>) {
    Files.deleteIfExists(tmp)
    Files.newOutputStream(Files.createFile(tmp, *privateFile()), StandardOpenOption.WRITE).use { raw ->
      JarOutputStream(raw).use { out ->
        for ((name, source) in entries) {
          // A fixed time: the same input gives the same bytes.
          out.putNextEntry(JarEntry(name).apply { time = FIXED_TIME })
          when (source) {
            is Source.Bytes -> out.write(source.bytes)
            is Source.File -> Files.newInputStream(source.path, LinkOption.NOFOLLOW_LINKS).use { it.transferTo(out) }
          }
          out.closeEntry()
        }
      }
    }
  }

  private sealed interface Source {
    class Bytes(val bytes: ByteArray) : Source
    class File(val path: Path) : Source
  }

  private companion object {
    const val PLUGIN_XML = "META-INF/plugin.xml"

    /** 2000-01-01T00:00:00Z: a jar entry time inside the DOS date range. */
    const val FIXED_TIME = 946_684_800_000L

    fun privateFile(): Array<FileAttribute<*>> =
      if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
        arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
      }
      else emptyArray()
  }
}

/**
 * The jar path of snapshot file [rel] when it is a resource (`resources/<path>` → `<path>`), else null. The first segment is
 * compared case-insensitively, as the copier's resource rules compare it, so every file those rules checked is packed. The
 * Apply's icon check asks the same question.
 */
internal fun packedResourceName(rel: String): String? {
  val slash = rel.indexOf('/')
  if (slash <= 0 || !rel.substring(0, slash).equals("resources", ignoreCase = true)) return null
  return rel.substring(slash + 1).takeIf { it.isNotEmpty() }
}
