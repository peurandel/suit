plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-social")
}

loom {
    mods {
        create("suit-social") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    api(project(":suit-core"))
}
