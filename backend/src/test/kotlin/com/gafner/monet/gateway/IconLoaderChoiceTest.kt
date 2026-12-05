package com.gafner.monet.gateway

import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which class loaders `Platform263Gateway` asks for a reflective icon: only declared ones (plugins or modules) that have the
 * icon's class file, so a loader without it never logs the platform's WARN; all of them when none has it; the core loader when
 * nothing is declared. Class files are empty: only their names are looked up.
 */
class IconLoaderChoiceTest {
  private fun loader(vararg classFiles: String): ClassLoader {
    val dir: Path = Files.createTempDirectory("monet-icon-loader")
    for (rel in classFiles) dir.resolve(rel).also { it.parent.createDirectories() }.writeBytes(ByteArray(0))
    return URLClassLoader(arrayOf(dir.toUri().toURL()), null)
  }

  @Test
  fun topLevelIconClass() {
    assertTrue(hasIconClass("com.x.FooIcons.Bar", loader("com/x/FooIcons.class")))
    assertFalse(hasIconClass("com.x.FooIcons.Bar", loader("com/x/Other.class")))
  }

  @Test
  fun nestedIconClassesAreTriedFromTheEnd() {
    assertTrue(hasIconClass("com.x.FooIcons.Nodes.Bar", loader("com/x/FooIcons\$Nodes.class")))
    assertTrue(hasIconClass("com.x.FooIcons.Nodes.Deep.Bar", loader("com/x/FooIcons\$Nodes\$Deep.class")))
  }

  @Test
  fun referenceWithoutAClassPart() {
    assertFalse(hasIconClass("Bar", loader("Bar.class")))
    assertFalse(hasIconClass("", loader()))
  }

  @Test
  fun onlyTheDeclaredLoaderWithTheClassIsAsked() {
    val without = loader("com/x/Other.class")
    val with = loader("com/x/FooIcons.class")
    val asked = mutableListOf<ClassLoader>()
    assertTrue(iconInLoaders("com.x.FooIcons.Bar", listOf(without, with), core = loader()) { asked += it; true })
    assertEquals(listOf(with), asked)
  }

  @Test
  fun everyDeclaredLoaderIsAskedWhenNoneHasTheClass() {
    val a = loader()
    val b = loader()
    val asked = mutableListOf<ClassLoader>()
    assertFalse(iconInLoaders("com.x.FooIcons.Bar", listOf(a, b), core = loader()) { asked += it; false })
    assertEquals(listOf(a, b), asked)
  }

  @Test
  fun coreLoaderWhenNothingIsDeclared() {
    val core = loader()
    val asked = mutableListOf<ClassLoader>()
    assertTrue(iconInLoaders("com.x.FooIcons.Bar", emptyList(), core) { asked += it; true })
    assertEquals(listOf(core), asked)
  }
}
