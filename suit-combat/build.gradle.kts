plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-combat")
}

loom {
    mods {
        create("suit-combat") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    api(project(":suit-core"))
    api(project(":suit-social"))
    api(project(":suit-zone"))
}
