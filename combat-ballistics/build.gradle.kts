plugins {
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-combat-ballistics")
}

loom {
    mods {
        create("suit-combat-ballistics") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    implementation(project(":core-design"))
    implementation(project(":social"))
    implementation(project(":zone-protection"))
}
