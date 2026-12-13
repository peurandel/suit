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
    implementation(project(":suit-core"))
    implementation(project(":suit-social"))
    implementation(project(":suit-zone"))
    implementation(project(":suit-vessel-core"))
    implementation(project(":suit-mothership"))
}
