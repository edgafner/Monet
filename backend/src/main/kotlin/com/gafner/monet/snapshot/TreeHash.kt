package com.gafner.monet.snapshot

import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.DigestOutputStream
import java.security.MessageDigest

/**
 * A hash of a folder tree that depends on every file's relative path and content, and on nothing else.
 *
 * SHA-256 over one record per regular file, sorted by relative path (`/`-separated):
 * `(path length, path bytes, content length, content bytes)`. Every field is length-prefixed, so moving
 * a byte between a path and a content (`a/b` holding "x" versus `ab` holding "x") changes the hash.
 * Links and other special files are skipped: a snapshot never holds any.
 */
object TreeHash {
  fun of(root: Path): String {
    val files = ArrayList<Pair<String, Path>>()
    collect(root, "", files)
    files.sortBy { it.first }
    val digest = MessageDigest.getInstance("SHA-256")
    val out = DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest))
    val buf = ByteArray(64 * 1024)
    for ((rel, path) in files) {
      val relBytes = rel.toByteArray(Charsets.UTF_8)
      out.writeInt(relBytes.size)
      out.write(relBytes)
      out.writeLong(Files.size(path))
      Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
        while (true) {
          val n = input.read(buf)
          if (n < 0) break
          out.write(buf, 0, n)
        }
      }
    }
    out.flush()
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  private fun collect(dir: Path, prefix: String, into: MutableList<Pair<String, Path>>) {
    Files.newDirectoryStream(dir).use { entries ->
      for (entry in entries) {
        val rel = prefix + entry.fileName.toString()
        when {
          Files.isSymbolicLink(entry) -> Unit
          Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) -> collect(entry, "$rel/", into)
          Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) -> into += rel to entry
        }
      }
    }
  }
}
