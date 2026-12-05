plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-research")
}

loom {
    mods {
        create("suit-research") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    api(project(":suit-core"))
    api(project(":suit-mothership"))
}
