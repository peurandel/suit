plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-guild-ships")
}

loom {
    mods {
        create("suit-guild-ships") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    api(project(":suit-core"))
    api(project(":suit-social"))
    api(project(":suit-zone"))
    api(project(":suit-vessel-core"))
}
