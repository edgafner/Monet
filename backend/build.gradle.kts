import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

dependencies {
    intellijPlatform {
        bundledModule("intellij.platform.kernel.backend")
        bundledModule("intellij.platform.rpc.backend")
        bundledModule("intellij.platform.backend")

        // Compose and Jewel: the frontend draws with them, and the light tests resolve the same modules.
        composeUI()
    }

    implementation(project(":shared"))

    // The platform ships kotlinx.serialization: compile against it, never bundle it.
    compileOnly(libs.kotlin.serialization.core.jvm)
    compileOnly(libs.kotlin.serialization.json.jvm)

    testImplementation(libs.junit4)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kotlinx.coroutines.test) {
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    }
    testImplementation(libs.kotlin.serialization.json.jvm)
}

// The shared signing test vectors (connector/contract) reach the tests as the system property monet.contractDir; the provider declares them as an input.
class ContractDirProvider(@get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) val dir: Provider<Directory>) : CommandLineArgumentProvider {
  override fun asArguments(): Iterable<String> = listOf("-Dmonet.contractDir=${dir.get().asFile.absolutePath}")
}

tasks.test {
  jvmArgumentProviders += ContractDirProvider(rootProject.layout.projectDirectory.dir("connector/contract").let { d -> provider { d } })
}

// The one tool definition (claude-plugin/tools.json, spec §7.1) is packed into the backend jar as monet/tools.json, so the IDE
// half serves exactly the tools the connector registers.
tasks.processResources {
  from(rootProject.layout.projectDirectory.file("claude-plugin/tools.json")) { into("monet") }
}

// Java default methods (DynamicPluginListener) are inherited as they are: no generated stub per unimplemented listener method.
kotlin {
  compilerOptions {
    jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
  }
}
