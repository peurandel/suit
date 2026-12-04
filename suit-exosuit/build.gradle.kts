plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-exosuit")
}

loom {
    mods {
        create("suit-exosuit") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    api(project(":suit-core"))
    api(project(":suit-social"))
    api(project(":suit-zone"))
    api(project(":suit-combat"))
}
