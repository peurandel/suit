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
    implementation(project(":suit-core"))
    implementation(project(":suit-social"))
    implementation(project(":suit-zone"))
    implementation(project(":suit-vessel-core"))
}
