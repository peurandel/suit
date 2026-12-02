plugins {
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-zone-protection")
}

loom {
    mods {
        create("suit-zone-protection") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    implementation(project(":core-design"))
    implementation(project(":social"))
}
