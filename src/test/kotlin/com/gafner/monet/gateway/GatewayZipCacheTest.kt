package com.gafner.monet.gateway

import com.gafner.monet.store.CustomizationId
import com.gafner.monet.testing.MonetLightTestCase
import com.gafner.monet.testing.TestPluginJars
import com.intellij.platform.ide.bootstrap.ZipFilePoolImpl
import com.intellij.util.lang.ZipFilePool
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.assertIs

/**
 * Findings §18.23: in the IDE every plugin class loader reads its jars through `ZipFilePool.PATH_CLASSLOADER_POOL`, a
 * `ZipFilePoolImpl` that keeps each jar by its path for the session, so a customization replaced under the same `monet-<hash12>.jar`
 * ran its old classes until the gateway dropped the jar from that cache. Light tests run without that cache, and their plugin class
 * loaders do not read through it even when it is set, so these tests pin the dependency on the cache itself: the IDE's own class
 * serves a replaced jar stale until [dropFromClassLoaderPool] drops it; its private shape is still the one the gateway knows; and a
 * cache of an unknown shape makes `installAndLoad` refuse the live load instead of loading stale classes. The end-to-end proof is
 * tier b (every changed apply asserts the new marker).
 */
class GatewayZipCacheTest : MonetLightTestCase() {
  private lateinit var jars: TestPluginJars
  private lateinit var v1: Path
  private lateinit var v2: Path

  override fun setUp() {
    super.setUp()
    testPluginIds += ID
    jars = TestPluginJars(tmpHome.resolve("jars"))
    v1 = jars.customization(CID, "1")
    v2 = jars.customization(CID, "2")
  }

  /**
   * The mechanism and the fix, on the IDE's own cache class: a jar read once through it is served from memory after the file is
   * replaced under the same path (the stale build), and [dropFromClassLoaderPool] makes the next read see the new file. Light tests'
   * plugin class loaders do not read through the cache at all (checked: replacing a build through the gateway runs the new classes
   * here with or without the drop), so the cache is exercised directly.
   */
  fun testDroppedJarIsReadAgainFromDisk() {
    run {
      val pool = ZipFilePoolImpl()
      try {
        val installed = Files.createDirectories(tmpHome.resolve("plugins-cache")).resolve(CID.jarName)
        Files.copy(v1, installed)
        val first = pool.load(installed).loadZipEntry(CLASS)
        assertNotNull(first)
        // Replaced as the platform's install does it: the old file is deleted and a new one copied to the same path.
        Files.delete(installed)
        Files.copy(v2, installed)
        val fromDisk = jarEntry(installed, CLASS)
        assertFalse("v1 and v2 compile to the same bytes: the test cannot tell them apart", first.contentEquals(fromDisk))
        assertTrue("the cache should still serve the old build (otherwise this test proves nothing)", pool.load(installed).loadZipEntry(CLASS).contentEquals(first))

        assertTrue(dropFromClassLoaderPool(pool, installed))
        assertTrue("after the drop the cache must read the new file", pool.load(installed).loadZipEntry(CLASS).contentEquals(fromDisk))
      }
      finally {
        pool.close()
      }
    }
  }

  /** The gateway's replace with the IDE's cache class installed as the class-loader cache: the new build runs. */
  fun testReplacedBuildRunsNewClassesWithTheIdesZipCacheSet() {
    withPool(ZipFilePoolImpl()) {
      run {
        assertEquals(InstallResult.Loaded, gw.installAndLoad(v1))
        assertEquals("1", callV())
        assertEquals(UninstallResult.UNINSTALLED, gw.uninstall(ID))
        assertEquals(InstallResult.Loaded, gw.installAndLoad(v2))
        assertEquals("2", callV())
      }
    }
  }

  fun testZipFilePoolImplStillHasItsPoolMap() {
    run {
      assertNotNull(
        "ZipFilePoolImpl has no Map field 'pool' any more: Platform263Gateway.evictFromClassLoaderPool cannot drop a replaced jar",
        poolMapField(ZipFilePoolImpl::class.java),
      )
    }
  }

  fun testUnknownCacheShapeRefusesTheLiveLoad() {
    withPool(CacheWithoutPoolField()) {
      run {
        val result = gw.installAndLoad(v1)
        assertIs<InstallResult.NeedsRestart>(result)
        assertTrue(result.reason, "restart to load the new version" in result.reason)
        assertNull(gw.loaded(ID))
      }
    }
  }

  private fun jarEntry(jar: Path, name: String): ByteArray = ZipFile(jar.toFile()).use { z -> z.getInputStream(z.getEntry(name)).use { it.readBytes() } }

  private fun callV(): String = gw.classLoaderOf(ID)!!.loadClass("t.V").getMethod("v").invoke(null) as String

  /** Runs [body] with [pool] as the IDE's class-loader zip cache, then puts the previous one (null in light tests) back. */
  private fun withPool(pool: ZipFilePool, body: () -> Unit) {
    val previous = ZipFilePool.PATH_CLASSLOADER_POOL
    ZipFilePool.PATH_CLASSLOADER_POOL = pool
    try {
      body()
    }
    finally {
      ZipFilePool.PATH_CLASSLOADER_POOL = previous
      pool.close()
    }
  }

  /** A working cache whose private shape the gateway does not know. */
  private class CacheWithoutPoolField : ZipFilePool() {
    private val delegate = ZipFilePoolImpl()

    override fun load(file: Path): EntryResolver = delegate.load(file)

    override fun loadZipFile(file: Path): Any = delegate.loadZipFile(file)

    override fun close() = delegate.close()
  }

  private companion object {
    val CID: CustomizationId = CustomizationId.parse("gateway-zip-cache")!!
    val ID: String = CID.pluginId
    const val CLASS = "t/V.class"
  }
}
