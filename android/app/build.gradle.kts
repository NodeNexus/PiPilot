plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}
import java.util.Properties

// Release numbering for the in-app update channel: bump versionCode for every published APK.
val versionProps = Properties().apply { rootProject.file("version.properties").takeIf { it.exists() }?.inputStream()?.use(::load) }
// Signing key shared by every update (keystore.properties is local and git-ignored).
val signingProps = Properties().apply { rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use(::load) }

android {
    namespace = "ai.pipilot.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "ai.pipilot.app"
        minSdk = 26
        targetSdk = 36
        versionCode = (versionProps["versionCode"] as String?)?.toInt() ?: 1
        versionName = (versionProps["versionName"] as String?) ?: "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        if (signingProps.isNotEmpty()) create("updates") {
            storeFile = rootProject.file(signingProps["storeFile"] as String)
            storePassword = signingProps["storePassword"] as String
            keyAlias = signingProps["keyAlias"] as String
            keyPassword = signingProps["keyPassword"] as String
        }
    }
    buildTypes {
        debug { signingConfigs.findByName("updates")?.let { signingConfig = it } }
        release {
            signingConfigs.findByName("updates")?.let { signingConfig = it }
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    // Lint's artifacts are not available offline; the release build must not depend on them.
    lint { checkReleaseBuilds = false }
    testOptions.unitTests.isIncludeAndroidResources = true
}
dependencies {
    implementation(project(":core"))
    implementation(project(":data"))
    listOf("dashboard", "ai", "docker", "services", "logs", "terminal", "files", "deployments",
        "backups", "network", "processes", "security", "settings").forEach { implementation(project(":feature-$it")) }
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.splashscreen)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.lifecycle.process)
    testImplementation(libs.junit)
    testImplementation(project(":testing"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.navigation.compose)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}
