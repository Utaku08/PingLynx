pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "PingLynx"
include(
    ":app",
    ":core:core-model",
    ":core:core-system",
    ":core:core-storage",
    ":core:core-ui",
    ":engines:engine-bus",
    ":engines:engine-radio",
    ":engines:engine-network",
    ":engines:engine-tracking",
    ":engines:engine-spatial-rf",
    ":engines:engine-security",
    ":engines:engine-export",
    ":engines:engine-ai",
    ":features:feature-mapper",
    ":features:feature-settings",
    ":features:feature-dashboard",
    ":features:feature-speedtest",
    ":features:feature-analyzer",
    ":features:feature-net-diag",
    ":features:feature-projects-esx",
    ":features:feature-privacy-shield",
    ":features:feature-lan-discovery",
    ":features:feature-sysadmin-tools",
    ":features:feature-ai-assistant",
)
