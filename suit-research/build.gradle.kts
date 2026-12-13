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
    implementation(project(":suit-core"))
    implementation(project(":suit-mothership"))
}
