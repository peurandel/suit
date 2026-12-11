pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/") {
            name = "Fabric"
        }
        mavenCentral()
        gradlePluginPortal()
    }

    val loomVersion = providers.gradleProperty("loom_version").get()
    val kotlinVersion = providers.gradleProperty("kotlin_version").get()

    plugins {
        id("net.fabricmc.fabric-loom") version loomVersion
        kotlin("jvm") version kotlinVersion
    }
}

rootProject.name = "suit"

include(
    // Core Tier (1 JAR)
    "suit-core",
    // Service Tier (11 JARs)
    "suit-social",
    "suit-zone",
    "suit-combat",
    "suit-economy",
    "suit-storage",
    "suit-vessel-core",
    "suit-mothership",
    "suit-research",
    "suit-news-quest",
    "suit-ops",
    "suit-discord",
    // Feature Tier (3 JARs)
    "suit-exosuit",
    "suit-guild-ships",
    "suit-planets",
    // Test-only Cross-Module Integration Harness (not distributed)
    "suit-integration-tests"
)
