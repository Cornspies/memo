plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing config (see android/README.md).
val keystore = providers.environmentVariable("MEMO_KEYSTORE").orNull

android {
    namespace = "memo.app"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    // Required for stripping; libmemo.so is built by build-rust.sh.
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "memo.app"
        minSdk = 30
        targetSdk = 36
        versionCode = 10
        versionName = "0.2.7"
    }

    if (keystore != null) {
        signingConfigs {
            create("release") {
                storeFile = file(keystore)
                storePassword = providers.environmentVariable("MEMO_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("MEMO_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("MEMO_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
}

val buildRust = tasks.register<Exec>("buildRust") {
    workingDir = rootDir
    commandLine("sh", "build-rust.sh")
}
tasks.named("preBuild") { dependsOn(buildRust) }

dependencies {
    implementation(project(":shared"))
    implementation(libs.activity.compose)
    implementation(libs.work.runtime)
}
