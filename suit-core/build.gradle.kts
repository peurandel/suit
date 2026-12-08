import java.util.zip.ZipFile

plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-core")
}

loom {
    mods {
        create("suit-core") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    val exposedVersion = providers.gradleProperty("exposed_version").get()
    val postgresqlVersion = providers.gradleProperty("postgresql_version").get()
    val flywayVersion = providers.gradleProperty("flyway_version").get()
    val jacksonVersion = providers.gradleProperty("jackson_version").get()
    val hikariVersion = providers.gradleProperty("hikari_version").get()
    val polymerVersion = providers.gradleProperty("polymer_version").get()
    val sguiVersion = providers.gradleProperty("sgui_version").get()
    val fabricPermissionsApiVersion = providers.gradleProperty("fabric_permissions_api_version").get()

    // Core shared libraries exposed to all Service and Feature modules (ADR-017)
    api("org.jetbrains.exposed:exposed-core:$exposedVersion")
    api("org.jetbrains.exposed:exposed-jdbc:$exposedVersion")
    api("org.jetbrains.exposed:exposed-java-time:$exposedVersion")
    api("org.postgresql:postgresql:$postgresqlVersion")
    api("org.flywaydb:flyway-core:$flywayVersion")
    api("org.flywaydb:flyway-database-postgresql:$flywayVersion")
    api("com.fasterxml.jackson.core:jackson-databind:$jacksonVersion")
    api("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
    api("com.fasterxml.jackson.core:jackson-annotations:$jacksonVersion")
    api("com.zaxxer:HikariCP:$hikariVersion")
    api("eu.pb4:polymer-core:$polymerVersion")
    api("eu.pb4:sgui:$sguiVersion")
    api("me.lucko:fabric-permissions-api:$fabricPermissionsApiVersion")

    // Bundle shared runtime dependencies via Fabric Jar-in-Jar inside suit-core so all
    // Service and Feature module JARs stay lean and independently deployable (ADR-017, C-03).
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
    include("eu.pb4:polymer-core:$polymerVersion")
    include("eu.pb4:sgui:$sguiVersion")
    include("me.lucko:fabric-permissions-api:$fabricPermissionsApiVersion")
}

val verifyCoreJarInJar = tasks.register("verifyCoreJarInJar") {
    group = "verification"
    description = "Verifies that suit-core JAR bundles all required PostgreSQL/Exposed/Flyway/HikariCP/Jackson/Polymer/sgui/fabric-permissions-api JiJ dependencies (ADR-017, C-03)."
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
            "META-INF/jars/exposed-core-",
            "META-INF/jars/exposed-jdbc-",
            "META-INF/jars/exposed-java-time-",
            "META-INF/jars/postgresql-",
            "META-INF/jars/flyway-core-",
            "META-INF/jars/flyway-database-postgresql-",
            "META-INF/jars/jackson-databind-",
            "META-INF/jars/jackson-core-",
            "META-INF/jars/jackson-annotations-",
            "META-INF/jars/HikariCP-",
            "META-INF/jars/polymer-core-",
            "META-INF/jars/sgui-",
            "META-INF/jars/fabric-permissions-api-"
        )
        val missing = requiredPrefixes.filter { prefix -> nestedJars.none { it.startsWith(prefix) } }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "suit-core JAR is missing required Jar-in-Jar entries (ADR-017/C-03): $missing\nFound: $nestedJars"
            )
        }
        logger.lifecycle("verifyCoreJarInJar PASSED: ${nestedJars.size} nested JARs verified in ${jarFile.name}")
    }
}

tasks.named("check") {
    dependsOn(verifyCoreJarInJar)
}
