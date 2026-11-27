plugins {
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

version = providers.gradleProperty("mod_version").get()
group = providers.gradleProperty("maven_group").get()

base {
    archivesName.set(providers.gradleProperty("archives_base_name").get())
}

repositories {
    mavenCentral()
    maven("https://maven.nucleoid.xyz")
}

loom {
    serverOnlyMinecraftJar()

    mods {
        create("suit") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${providers.gradleProperty("minecraft_version").get()}")
    implementation("net.fabricmc:fabric-loader:${providers.gradleProperty("loader_version").get()}")
    implementation("net.fabricmc.fabric-api:fabric-api:${providers.gradleProperty("fabric_api_version").get()}")
    implementation("net.fabricmc:fabric-language-kotlin:${providers.gradleProperty("fabric_kotlin_version").get()}")
    implementation("eu.pb4:sgui:${providers.gradleProperty("sgui_version").get()}")
    include("eu.pb4:sgui:${providers.gradleProperty("sgui_version").get()}")
    implementation("eu.pb4:polymer-core:${providers.gradleProperty("polymer_version").get()}")
    include("eu.pb4:polymer-core:${providers.gradleProperty("polymer_version").get()}")

    // PostgreSQL + Exposed ORM + Flyway + HikariCP
    val exposedVersion = providers.gradleProperty("exposed_version").get()
    val flywayVersion = providers.gradleProperty("flyway_version").get()
    implementation("org.jetbrains.exposed:exposed-core:$exposedVersion")
    implementation("org.jetbrains.exposed:exposed-jdbc:$exposedVersion")
    implementation("org.jetbrains.exposed:exposed-java-time:$exposedVersion")
    implementation("org.postgresql:postgresql:${providers.gradleProperty("postgresql_version").get()}")
    implementation("org.flywaydb:flyway-core:$flywayVersion")
    implementation("org.flywaydb:flyway-database-postgresql:$flywayVersion")
    implementation("com.zaxxer:HikariCP:${providers.gradleProperty("hikari_version").get()}")

    // Unit & Integration Testing (JUnit Platform)
    val junitVersion = providers.gradleProperty("junit_version").get()
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.processResources {
    val props = mapOf(
        "version" to project.version.toString(),
        "minecraft_version" to providers.gradleProperty("minecraft_version").get(),
        "loader_version" to providers.gradleProperty("loader_version").get(),
        "fabric_kotlin_version" to providers.gradleProperty("fabric_kotlin_version").get()
    )
    inputs.properties(props)

    filesMatching("fabric.mod.json") {
        expand(props)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
}

java {
    withSourcesJar()
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
    jvmToolchain(25)
}

tasks.test {
    useJUnitPlatform()
}

