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
