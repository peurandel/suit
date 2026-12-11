plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

// Test-only cross-module integration, ADR-017 modular verification, and ADR-020 Headless Server GameTest harness.
// Not distributed as a runtime Fabric mod JAR.
tasks.named("jar") {
    enabled = false
}

fabricApi {
    configureTests {
        createSourceSet.set(true)
        modId.set("suit-gametest")
        enableGameTests.set(true)
        enableClientGameTests.set(false)
        eula.set(true)
        clearRunDirectory.set(true)
    }
}

dependencies {
    implementation(project(":suit-core"))
    implementation(project(":suit-social"))
    implementation(project(":suit-zone"))
    implementation(project(":suit-combat"))
    implementation(project(":suit-economy"))
    implementation(project(":suit-storage"))
    implementation(project(":suit-vessel-core"))
    implementation(project(":suit-mothership"))
    implementation(project(":suit-research"))
    implementation(project(":suit-news-quest"))
    implementation(project(":suit-ops"))
    implementation(project(":suit-discord"))
    implementation(project(":suit-exosuit"))
    implementation(project(":suit-guild-ships"))
    implementation(project(":suit-planets"))
}
