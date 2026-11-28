package com.gafner.monet.store

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class MonetPathsTest {
  private lateinit var tmp: Path
  private lateinit var paths: MonetPaths

  @BeforeTest
  fun setUp() {
    tmp = Files.createTempDirectory("monet-paths-")
    paths = MonetPaths(tmp.resolve("home"), tmp.resolve("private"), tmp.resolve("config"))
  }

  @AfterTest
  fun tearDown() {
    tmp.deleteRecursively()
  }

  @Test
  fun secureDirIsCreated0700() {
    assertEquals("rwx------", PosixFilePermissions.toString(paths.ensureSecureDir(tmp.resolve("x")).getPosixFilePermissions()))
  }

  @Test
  fun secureDirRefusesSymlink() {
    Files.createSymbolicLink(tmp.resolve("l"), tmp)
    assertFailsWith<InsecureFolderException> { paths.ensureSecureDir(tmp.resolve("l")) }
  }

  @Test
  fun secureDirRefusesWrongMode() {
    val d = tmp.resolve("open").createDirectories()
    d.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
    assertFailsWith<InsecureFolderException> { paths.ensureSecureDir(d) }
  }

  private fun mode(p: Path) = PosixFilePermissions.toString(p.getPosixFilePermissions())

  @Test
  fun everyCreatedComponentFromTheManagedRootIsSecure() {
    paths.ensureSecureDir(paths.applied)
    assertEquals("rwx------", mode(paths.monetConfig))
    assertEquals("rwx------", mode(paths.applied))
    paths.ensureSecureDir(paths.customizations)
    assertEquals("rwx------", mode(paths.work))
    assertEquals("rwx------", mode(paths.customizations))
    paths.ensureSecureDir(paths.run)
    assertEquals("rwx------", mode(paths.privateDir))
    assertEquals("rwx------", mode(paths.run))
  }

  @Test
  fun symlinkedManagedRootIsRefused() {
    val elsewhere = tmp.resolve("elsewhere").createDirectories()
    paths.work.parent.createDirectories()
    Files.createSymbolicLink(paths.work, elsewhere)
    assertFailsWith<InsecureFolderException> { paths.ensureSecureDir(paths.customizations) }
    assertTrue(elsewhere.listDirectoryEntries().isEmpty())
  }

  @Test
  fun symlinkedIntermediateComponentIsRefused() {
    paths.ensureSecureDir(paths.monetConfig)
    Files.createSymbolicLink(paths.monetConfig.resolve("mid"), tmp)
    assertFailsWith<InsecureFolderException> { paths.ensureSecureDir(paths.monetConfig.resolve("mid").resolve("leaf")) }
  }

  @Test
  fun looseIntermediateMonetFolderIsRefused() {
    paths.ensureSecureDir(paths.monetConfig)
    val mid = paths.monetConfig.resolve("mid").createDirectories()
    mid.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
    assertFailsWith<InsecureFolderException> { paths.ensureSecureDir(mid.resolve("leaf")) }
    assertFalse(Files.exists(mid.resolve("leaf")))
  }

  @Test
  fun secureFileIsCreateNew0600() {
    val f = tmp.resolve("f")
    paths.createSecureFile(f, byteArrayOf(1))
    assertEquals("rw-------", PosixFilePermissions.toString(f.getPosixFilePermissions()))
    assertFailsWith<FileAlreadyExistsException> { paths.createSecureFile(f, byteArrayOf(2)) }
  }

  @Test
  fun replaceSecureFileGoesThroughTempAndMove() {
    val f = tmp.resolve("r")
    paths.createSecureFile(f, byteArrayOf(1))
    paths.replaceSecureFile(f, byteArrayOf(7, 8))
    assertContentEquals(byteArrayOf(7, 8), f.readBytes())
    assertEquals("rw-------", PosixFilePermissions.toString(f.getPosixFilePermissions()))
    assertTrue(tmp.listDirectoryEntries("*.tmp").isEmpty())
    // also works when the file does not exist yet
    val g = tmp.resolve("g")
    paths.replaceSecureFile(g, byteArrayOf(3))
    assertContentEquals(byteArrayOf(3), g.readBytes())
  }

  @Test
  fun sourceDirMustBeARealFolderDirectlyUnderCustomizations() {
    val id = CustomizationId.parse("one")!!
    assertNull(paths.sourceDirOf(id)) // missing
    paths.customizations.createDirectories()
    paths.customizations.resolve("one").writeBytes(byteArrayOf(1)) // a file
    assertNull(paths.sourceDirOf(id))
    Files.delete(paths.customizations.resolve("one"))
    Files.createSymbolicLink(paths.customizations.resolve("one"), tmp) // a link
    assertNull(paths.sourceDirOf(id))
    Files.delete(paths.customizations.resolve("one"))
    paths.customizations.resolve("one").createDirectories() // a real folder
    assertEquals(paths.customizations.resolve("one"), assertNotNull(paths.sourceDirOf(id)))
  }

  @Test
  fun privateRootPerOs() {
    val home = tmp.resolve("home")
    assertEquals(home.resolve("Library/Application Support/Monet"), MonetPaths.privateRootFor("Mac OS X", emptyMap(), home))
    assertEquals(Path("/x/monet"), MonetPaths.privateRootFor("Linux", mapOf("XDG_DATA_HOME" to "/x"), home))
    assertEquals(home.resolve(".local/share/monet"), MonetPaths.privateRootFor("Linux", emptyMap(), home))
    assertEquals(Path("C:/u/AppData/Roaming/Monet"), MonetPaths.privateRootFor("Windows 11", mapOf("APPDATA" to "C:/u/AppData/Roaming"), home))
  }
}
