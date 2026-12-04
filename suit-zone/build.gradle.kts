plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-zone")
}

loom {
    mods {
        create("suit-zone") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    api(project(":suit-core"))
    api(project(":suit-social"))
}
