pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "PiPilot"

include(":app", ":core", ":domain", ":data", ":testing")
include(
    ":feature-dashboard", ":feature-ai", ":feature-docker", ":feature-services", ":feature-logs",
    ":feature-terminal", ":feature-files", ":feature-deployments", ":feature-backups", ":feature-network",
    ":feature-processes", ":feature-security", ":feature-settings",
)
