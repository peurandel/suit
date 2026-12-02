plugins {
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
