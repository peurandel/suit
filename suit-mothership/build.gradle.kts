plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-mothership")
}

loom {
    mods {
        create("suit-mothership") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    api(project(":suit-core"))
    api(project(":suit-zone"))
    api(project(":suit-vessel-core"))
}
