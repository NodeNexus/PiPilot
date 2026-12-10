plugins {
    alias(libs.plugins.android.library)
}
android { namespace = "ai.pipilot.testing" }
dependencies {
    api(project(":domain"))
    api(libs.junit)
    api(libs.kotlinx.coroutines.test)
}
