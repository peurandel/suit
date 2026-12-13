plugins {
    `java-library`
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

base {
    archivesName.set("suit-discord")
}

loom {
    mods {
        create("suit-discord") {
            sourceSet(sourceSets["main"])
        }
    }
}

dependencies {
    // Zero external Discord/JDA/Netty dependencies: pure Java 25 HttpClient + :suit-core Jackson JiJ (ADR-021)
    implementation(project(":suit-core"))
}
