plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-core-design")
}

loom {
    mods {
        create("suit-core-design") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    // Shared PostgreSQL + Exposed ORM + Flyway + HikariCP foundation (ADR-007, ADR-014)
    val exposedVersion = providers.gradleProperty("exposed_version").get()
    val flywayVersion = providers.gradleProperty("flyway_version").get()
    api("org.jetbrains.exposed:exposed-core:$exposedVersion")
    api("org.jetbrains.exposed:exposed-jdbc:$exposedVersion")
    api("org.jetbrains.exposed:exposed-java-time:$exposedVersion")
    api("org.postgresql:postgresql:${providers.gradleProperty("postgresql_version").get()}")
    api("org.flywaydb:flyway-core:$flywayVersion")
    api("org.flywaydb:flyway-database-postgresql:$flywayVersion")
    api("com.zaxxer:HikariCP:${providers.gradleProperty("hikari_version").get()}")
}
