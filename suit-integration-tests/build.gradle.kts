plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

// Test-only cross-module integration & ADR-017 modular verification harness.
// Not distributed as a runtime Fabric mod JAR.
tasks.named("jar") {
    enabled = false
}

dependencies {
    testImplementation(project(":suit-core"))
    testImplementation(project(":suit-social"))
    testImplementation(project(":suit-zone"))
    testImplementation(project(":suit-combat"))
    testImplementation(project(":suit-economy"))
    testImplementation(project(":suit-vessel-core"))
    testImplementation(project(":suit-mothership"))
    testImplementation(project(":suit-exosuit"))
}
