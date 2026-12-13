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

// A-09: Separate opt-in scale benchmark source set (src/scaleTest/kotlin).
// Kept outside src/test so CI's RS-001 static @Test guard and default `./gradlew test` / `check` stay unaffected.
val testSourceSet = sourceSets.named("test")
val scaleTest = sourceSets.register("scaleTest") {
    compileClasspath += testSourceSet.get().output + testSourceSet.get().compileClasspath
    runtimeClasspath += output + testSourceSet.get().output + testSourceSet.get().runtimeClasspath
}

tasks.register<Test>("scaleBenchmark") {
    group = "verification"
    description = "Opt-in synthetic PostgreSQL scale benchmark (default: 10k zones, 50k bazaar orders, 1k guilds). Requires SUIT_TEST_DB_*; excluded from check/test."
    testClassesDirs = scaleTest.get().output.classesDirs
    classpath = scaleTest.get().runtimeClasspath
    maxHeapSize = "2g"
    useJUnitPlatform()
    listOf("suit.scale.zones", "suit.scale.orders", "suit.scale.guilds").forEach { prop ->
        val value = System.getProperty(prop) ?: findProperty(prop)?.toString()
        if (value != null) {
            systemProperty(prop, value)
        }
    }
}
