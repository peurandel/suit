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
    implementation(project(":suit-core"))
    implementation(project(":suit-social"))
    implementation(project(":suit-zone"))
    implementation(project(":suit-combat"))
}
