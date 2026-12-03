import java.util.zip.ZipFile

plugins {
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set(providers.gradleProperty("archives_base_name").get())
}

loom {
    mods {
        create("suit") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    // Platform Foundation modules (ADR-014 unidirectional DAG + Fabric Jar-in-Jar)
    val platformModules = listOf(
        ":core-design",
        ":social",
        ":zone-protection",
        ":combat-ballistics"
    )
    platformModules.forEach { mod ->
        implementation(project(mod))
        include(project(mod))
    }

    implementation("eu.pb4:sgui:${providers.gradleProperty("sgui_version").get()}")
    include("eu.pb4:sgui:${providers.gradleProperty("sgui_version").get()}")
    implementation("eu.pb4:polymer-core:${providers.gradleProperty("polymer_version").get()}")
    include("eu.pb4:polymer-core:${providers.gradleProperty("polymer_version").get()}")

    // Audit C-03: Fabric Loom include(project(":core-design")) is non-transitive over api(...).
    // Explicitly bundle the PostgreSQL / Exposed / Flyway / Jackson / HikariCP runtime stack via Jar-in-Jar
    // (Kotlin stdlib/reflect/coroutines/datetime are provided by fabric-language-kotlin; SLF4J by Fabric Loader).
    val exposedVersion = providers.gradleProperty("exposed_version").get()
    val postgresqlVersion = providers.gradleProperty("postgresql_version").get()
    val flywayVersion = providers.gradleProperty("flyway_version").get()
    val jacksonVersion = providers.gradleProperty("jackson_version").get()
    val hikariVersion = providers.gradleProperty("hikari_version").get()

    include("org.jetbrains.exposed:exposed-core:$exposedVersion")
    include("org.jetbrains.exposed:exposed-jdbc:$exposedVersion")
    include("org.jetbrains.exposed:exposed-java-time:$exposedVersion")
    include("org.postgresql:postgresql:$postgresqlVersion")
    include("org.flywaydb:flyway-core:$flywayVersion")
    include("org.flywaydb:flyway-database-postgresql:$flywayVersion")
    include("com.fasterxml.jackson.core:jackson-databind:$jacksonVersion")
    include("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
    include("com.fasterxml.jackson.core:jackson-annotations:$jacksonVersion")
    include("com.zaxxer:HikariCP:$hikariVersion")
}

val verifyJarInJar = tasks.register("verifyJarInJar") {
    group = "verification"
    description = "Verifies that the built Suit mod JAR bundles all platform modules and PostgreSQL runtime JARs in META-INF/jars/ (Audit C-03)."
    dependsOn(tasks.named("jar"))
    doLast {
        val jarFile = tasks.named<org.gradle.jvm.tasks.Jar>("jar").get().archiveFile.get().asFile
        require(jarFile.exists()) { "Mod JAR not found: ${jarFile.absolutePath}" }
        val nestedJars = ZipFile(jarFile).use { zip ->
            zip.entries().asSequence()
                .map { it.name }
                .filter { it.startsWith("META-INF/jars/") && it.endsWith(".jar") }
                .toList()
        }
        val requiredPrefixes = listOf(
            "META-INF/jars/suit-core-design-",
            "META-INF/jars/suit-social-",
            "META-INF/jars/suit-zone-protection-",
            "META-INF/jars/suit-combat-ballistics-",
            "META-INF/jars/exposed-core-",
            "META-INF/jars/exposed-jdbc-",
            "META-INF/jars/exposed-java-time-",
            "META-INF/jars/postgresql-",
            "META-INF/jars/flyway-core-",
            "META-INF/jars/flyway-database-postgresql-",
            "META-INF/jars/jackson-databind-",
            "META-INF/jars/jackson-core-",
            "META-INF/jars/jackson-annotations-",
            "META-INF/jars/HikariCP-"
        )
        val missing = requiredPrefixes.filter { prefix -> nestedJars.none { it.startsWith(prefix) } }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Suit mod JAR is missing required Jar-in-Jar entries (C-03): $missing\nFound: $nestedJars"
            )
        }
        logger.lifecycle("verifyJarInJar PASSED: ${nestedJars.size} nested JARs verified in ${jarFile.name}")
    }
}

tasks.named("check") {
    dependsOn(verifyJarInJar)
}
