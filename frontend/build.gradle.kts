dependencies {
    intellijPlatform {
        bundledModule("intellij.platform.frontend")

        // Compose and Jewel, for the customizations tool window (part 2).
        composeUI()

        compileOnly(libs.kotlin.serialization.core.jvm)
        compileOnly(libs.kotlin.serialization.json.jvm)
    }

    implementation(project(":shared"))
}
