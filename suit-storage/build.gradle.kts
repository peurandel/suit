plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-storage")
}

loom {
    mods {
        create("suit-storage") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    implementation(project(":suit-core"))
}
