plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}
android {
    namespace = "ai.pipilot.feature.deployments"
    buildFeatures { compose = true }
}
dependencies {
    implementation(project(":core"))
    testImplementation(libs.junit)
    testImplementation(project(":testing"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
}
