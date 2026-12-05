plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-news-quest")
}

loom {
    mods {
        create("suit-news-quest") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    api(project(":suit-core"))
}
