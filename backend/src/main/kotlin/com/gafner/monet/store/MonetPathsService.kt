package com.gafner.monet.store

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.util.Disposer
import org.jetbrains.annotations.TestOnly
import java.nio.file.Path

/**
 * Holds the real [MonetPaths]. Light tests swap in temp roots with [useForTests].
 * Consumers read [paths] on every use and never cache it: an app service outlives a light test.
 */
@Service(Service.Level.APP)
class MonetPathsService {
  @Volatile
  private var override: MonetPaths? = null

  private val real: MonetPaths by lazy {
    val home = Path.of(System.getProperty("user.home"))
    MonetPaths(home, MonetPaths.privateRootFor(System.getProperty("os.name"), System.getenv(), home), PathManager.getConfigDir())
  }

  val paths: MonetPaths get() = override ?: real

  /** Uses [paths] until [parent] is disposed. */
  @TestOnly
  fun useForTests(paths: MonetPaths, parent: Disposable) {
    override = paths
    Disposer.register(parent) { override = null }
  }
}
