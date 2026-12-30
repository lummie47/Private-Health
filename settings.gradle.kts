pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "PrivateHealth"
include(":phone", ":watch", ":core:model", ":core:analytics", ":core:protocol", ":core:storage", ":core:vault")
include(":checks:local-link")
include(":core:transport")
include(":core:direct")
include(":core:round-ui")
