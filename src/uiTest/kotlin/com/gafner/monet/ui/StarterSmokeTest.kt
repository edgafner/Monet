package com.gafner.monet.ui

import com.intellij.driver.client.utility
import com.intellij.driver.sdk.PluginId
import com.intellij.driver.sdk.PluginManagerCore
import com.intellij.driver.sdk.getPlugin
import com.intellij.driver.sdk.waitForProjectOpen
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.ide.IDETestContext
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.models.TestCase
import com.intellij.ide.starter.plugins.PluginConfigurator
import com.intellij.ide.starter.project.LocalProjectInfo
import com.intellij.ide.starter.runner.Starter
import com.intellij.tools.ide.starter.product.idea.ultimate.IdeaUltimate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.time.Duration.Companion.minutes

/**
 * Tier b canary: the built Monet zip installs into a real, sandboxed IDE that Starter launches itself, and our plugin is loaded
 * there. The IDE is a separate process in Starter's own folders: it never touches a running IDE of the user.
 *
 * Run: `./gradlew uiTest --no-scan --tests '*StarterSmokeTest*'`. Never put the folder name Starter keeps its IDEs in on that
 * command line: Starter's KillOutdatedProcesses SIGTERMs every process with it in its arguments, the invoking shell included.
 */
@Tag("ui")
class StarterSmokeTest {
  @Test
  fun ourPluginIsLoadedInTheLaunchedIde() {
    // An empty folder outside the repo, so the IDE never sees this checkout's .git as a parent VCS root.
    val projectDir = Files.createTempDirectory("monet-uitest-project-")
    try {
      val context = newContext("StarterSmokeTest", LocalProjectInfo(projectDir))
      context.runIdeWithDriver(runTimeout = 20.minutes).useDriverAndCloseIde {
        waitForProjectOpen(3.minutes)
        val pluginId = "com.gafner.monet"
        val descriptor = getPlugin(pluginId) ?: error("$pluginId is not installed in the launched IDE")
        assertEquals(pluginId, descriptor.getPluginId().getIdString())
        assertTrue(utility(PluginManagerCore::class).isLoaded(utility(PluginId::class).getId(pluginId)), "$pluginId is installed but not loaded")
      }
    }
    finally {
      projectDir.toFile().deleteRecursively()
    }
  }

  private fun newContext(testName: String, projectInfo: LocalProjectInfo): IDETestContext {
    val pluginZip = Paths.get(System.getProperty("path.to.build.plugin") ?: error("path.to.build.plugin is not set: run through `./gradlew uiTest`"))
    check(Files.isRegularFile(pluginZip)) { "path.to.build.plugin points at $pluginZip, which is not a file" }
    // gradle.properties `platformVersion`, passed in by the uiTest task: the IDE launched is the build the Driver jars were resolved for.
    val platformVersion = System.getProperty("monet.uiTest.platformVersion") ?: error("monet.uiTest.platformVersion is not set: run through `./gradlew uiTest`")

    // An existing `.idea` folder makes the empty directory open as a project at once, with no import step.
    projectInfo.projectDir.resolve(".idea").let(Files::createDirectories)

    // 263.8311.100 is the 2026.3.1 release candidate: it is in JetBrains' `rc` feed, in neither `release` nor `eap`. `useRC()` takes
    // no build and would float to the newest RC, so the build goes on its IdeInfo, which makes Starter pick exactly that one.
    // When platformVersion moves to a final release, switch this to `useRelease(<marketing version>)`. Starter also stops
    // provisioning a pre-release build some weeks after its date: re-pin before then.
    val testCase = TestCase(ideInfo = IdeInfo.IdeaUltimate, projectInfo = projectInfo).useRC().let {
      it.copy(ideInfo = it.ideInfo.copy(buildNumber = platformVersion))
    }
    val context = Starter.newContext(testName = testName, testCase = testCase)
      .disableAutoSetupJavaProject()
    PluginConfigurator(context).installPluginFromPath(pluginZip)
    return context
  }
}
