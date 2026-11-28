package com.gafner.monet

import kotlin.test.Test
import kotlin.test.assertFalse

class OwnDescriptorRulesTest {
  // The platform test classpath holds many META-INF/plugin.xml: ours is taken by its id. Several classpath entries can hold a copy of the same descriptor (the sandbox jar and the module's own jar or
  // resources folder), so every copy of ours is checked and at least one must exist.
  private fun res(p: String) = javaClass.classLoader.getResources(p).toList().map { it.readText() }
    .filter { p != "META-INF/plugin.xml" || "<id>com.gafner.monet</id>" in it }
    .also { check(it.isNotEmpty()) { "no $p on the test classpath" } }
  private val descriptors = listOf("META-INF/plugin.xml", "Monet.backend.xml", "Monet.frontend.xml", "Monet.shared.xml").flatMap(::res)
  @Test fun noRestartAndNoComponents() = descriptors.forEach { assertFalse(it.contains("require-restart")); assertFalse(it.contains("-components>")) }
  @Test fun noJavaOrKotlinPluginDependency() = descriptors.forEach { assertFalse(it.contains("org.jetbrains.kotlin")); assertFalse(it.contains("intellij.java")) }
  @Test fun noMarketplaceErrorReporter() = descriptors.forEach { assertFalse(it.contains("JetBrainsMarketplaceErrorReportSubmitter")) }
  @Test fun noApplicationInitializedListener() = descriptors.forEach { assertFalse(it.contains("applicationInitializedListener")) }
}
