plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

// Resolved versions are pinned in gradle.lockfile (check ages with scripts/maven-ages.py).
buildscript {
    configurations.classpath { resolutionStrategy.activateDependencyLocking() }
}
allprojects {
    dependencyLocking { lockAllConfigurations() }
}
