plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-planets")
}

loom {
    mods {
        create("suit-planets") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    api(project(":suit-core"))
    api(project(":suit-social"))
    api(project(":suit-zone"))
    api(project(":suit-vessel-core"))
    api(project(":suit-mothership"))
}
