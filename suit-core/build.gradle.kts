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

// Single source for every shared runtime library: exposed as `api` to all Service/Feature modules and bundled
// via Fabric Jar-in-Jar inside suit-core so module JARs stay lean (ADR-017, C-03). verifyCoreJarInJar checks the same list.
val coreJarInJarLibs: List<Pair<String, String>> = listOf(
    "org.postgresql:postgresql" to "postgresql_version",
    "org.flywaydb:flyway-core" to "flyway_version",
    "org.flywaydb:flyway-database-postgresql" to "flyway_version",
    "com.fasterxml.jackson.core:jackson-databind" to "jackson_version",
    "com.fasterxml.jackson.core:jackson-core" to "jackson_version",
    "com.fasterxml.jackson.core:jackson-annotations" to "jackson_version",
    "com.zaxxer:HikariCP" to "hikari_version",
    "eu.pb4:polymer-core" to "polymer_version",
    "eu.pb4:sgui" to "sgui_version",
    "me.lucko:fabric-permissions-api" to "fabric_permissions_api_version"
)

dependencies {
    for ((coordinate, versionProperty) in coreJarInJarLibs) {
        val notation = "$coordinate:${providers.gradleProperty(versionProperty).get()}"
        api(notation)
        include(notation)
    }
}

val verifyCoreJarInJar = tasks.register("verifyCoreJarInJar") {
    group = "verification"
    description = "Verifies that suit-core JAR bundles all required PostgreSQL/Flyway/HikariCP/Jackson/Polymer/sgui/fabric-permissions-api JiJ dependencies (ADR-017, C-03)."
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
        val requiredPrefixes = coreJarInJarLibs.map { (coordinate, _) -> "META-INF/jars/${coordinate.substringAfter(':')}-" }
        val missing = requiredPrefixes.filter { prefix -> nestedJars.none { it.startsWith(prefix) } }
        val unexpected = nestedJars.filter { jar -> requiredPrefixes.none { prefix -> jar.startsWith(prefix) } }
        if (missing.isNotEmpty() || unexpected.isNotEmpty()) {
            throw GradleException(
                "suit-core JAR Jar-in-Jar mismatch (ADR-017/C-03/ADR-025): missing=$missing, unexpected=$unexpected\nFound: $nestedJars"
            )
        }
        logger.lifecycle("verifyCoreJarInJar PASSED: ${nestedJars.size} nested JARs verified in ${jarFile.name}")
    }
}

tasks.named("check") {
    dependsOn(verifyCoreJarInJar)
}
