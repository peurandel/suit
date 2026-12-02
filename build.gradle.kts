import net.fabricmc.loom.api.LoomGradleExtensionAPI
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    id("net.fabricmc.fabric-loom") apply false
    kotlin("jvm") apply false
}

val modVersion = providers.gradleProperty("mod_version").get()
val mavenGroup = providers.gradleProperty("maven_group").get()
val minecraftVersion = providers.gradleProperty("minecraft_version").get()
val loaderVersion = providers.gradleProperty("loader_version").get()
val fabricApiVersion = providers.gradleProperty("fabric_api_version").get()
val fabricKotlinVersion = providers.gradleProperty("fabric_kotlin_version").get()
val kotlinVersion = providers.gradleProperty("kotlin_version").get()
val junitVersion = providers.gradleProperty("junit_version").get()

subprojects {
    version = modVersion
    group = mavenGroup

    repositories {
        mavenCentral()
        maven("https://maven.nucleoid.xyz")
    }

    pluginManager.withPlugin("net.fabricmc.fabric-loom") {
        extensions.configure<LoomGradleExtensionAPI> {
            serverOnlyMinecraftJar()
        }

        dependencies {
            add("minecraft", "com.mojang:minecraft:$minecraftVersion")
            add("implementation", "net.fabricmc:fabric-loader:$loaderVersion")
            add("implementation", "net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
            add("implementation", "net.fabricmc:fabric-language-kotlin:$fabricKotlinVersion")
        }
    }

    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(25)
        }

        dependencies {
            add("testImplementation", "org.jetbrains.kotlin:kotlin-test:$kotlinVersion")
            add("testImplementation", "org.junit.jupiter:junit-jupiter:$junitVersion")
            add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher")
        }
    }

    pluginManager.withPlugin("java") {
        extensions.configure<JavaPluginExtension> {
            withSourcesJar()
            sourceCompatibility = JavaVersion.VERSION_25
            targetCompatibility = JavaVersion.VERSION_25
        }

        tasks.withType<JavaCompile>().configureEach {
            options.release.set(25)
        }

        tasks.withType<ProcessResources>().configureEach {
            val props = mapOf(
                "version" to project.version.toString(),
                "minecraft_version" to minecraftVersion,
                "loader_version" to loaderVersion,
                "fabric_kotlin_version" to fabricKotlinVersion
            )
            inputs.properties(props)

            filesMatching("fabric.mod.json") {
                expand(props)
            }
        }

        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
        }
    }
}
