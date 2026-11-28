package com.gafner.monet.ui

import com.intellij.driver.sdk.isPluginLoaded
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Spec §10.2, the last tier-b row: the bundled compiler and one Compose recipe in RustRover (no Java plugin, no Kotlin plugin).
 * Runs only in `uiTestRustRover`, which launches a RustRover that Starter downloads into its own folders.
 */
@Tag("ui")
class RustRoverCompileTest {
  @Test
  fun rustRoverCompilesAndLoadsCompose() {
    check(MonetStarterSupport.product == "RR") { "run through `./gradlew uiTestRustRover`" }
    val ide = MonetStarterSupport.newIde("RustRoverCompileTest")
    val id = "uitest-rustrover-compose"
    try {
      ide.run {
        bridge().createFromFixture(id, ide.fixture("compose-tool-window").toString())
        val report = bridge().applyAndWait(id, 240_000)
        println("RustRoverCompileTest: $report")
        assertEquals("LOADED", outcomeOf(report), report)
        assertTrue(isPluginLoaded(MonetStarterSupport.pluginIdOf(id)))
        assertEquals("v1", bridge().callStatic(id, "uitest.ctw.Marker", "text"))
        assertTrue(bridge().showToolWindow("Monet Compose UI Test"), "the Compose tool window is not registered")
        waitUntil("the Compose tool window is visible", kotlin.time.Duration.parse("30s")) { bridge().toolWindowVisible("Monet Compose UI Test") }
      }
    }
    finally {
      ide.projectDir.toFile().deleteRecursively()
    }
  }
}
