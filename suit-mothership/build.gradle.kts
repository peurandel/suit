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
    implementation(project(":suit-core"))
    implementation(project(":suit-zone"))
    implementation(project(":suit-vessel-core"))
}
