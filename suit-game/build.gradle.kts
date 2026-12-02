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
}
