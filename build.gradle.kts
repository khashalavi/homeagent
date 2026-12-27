plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// iCloud syncs ~/Documents and leaves "File 2.class" conflict copies in busy folders, which breaks
// the build. It skips names that end in .nosync. Gradle's own folder is moved in gradle.properties.
allprojects {
    layout.buildDirectory = layout.projectDirectory.dir("build.nosync")
}
