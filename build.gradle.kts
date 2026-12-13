import groovy.json.JsonSlurper
import net.fabricmc.loom.api.LoomGradleExtensionAPI
import org.gradle.jvm.tasks.Jar
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import java.util.zip.ZipFile

plugins {
    base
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

val productionModuleNames = listOf(
    "suit-core",
    "suit-social",
    "suit-zone",
    "suit-combat",
    "suit-economy",
    "suit-storage",
    "suit-vessel-core",
    "suit-mothership",
    "suit-research",
    "suit-news-quest",
    "suit-ops",
    "suit-discord",
    "suit-exosuit",
    "suit-guild-ships",
    "suit-planets"
)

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
            findProperty("suit.bench.strict")?.toString()?.let {
                systemProperty("suit.bench.strict", it)
            }
        }
    }
}

val modulesDistributionDir = layout.buildDirectory.dir("distributions/modules")

val assembleModules = tasks.register<Sync>("assembleModules") {
    group = "distribution"
    description = "Collects all 15 standalone ADR-017 Fabric Mod JARs into build/distributions/modules/."
    into(modulesDistributionDir)
    productionModuleNames.forEach { modName ->
        from(project(":$modName").tasks.named<Jar>("jar"))
    }
}

val verifyModuleJars = tasks.register("verifyModuleJars") {
    group = "verification"
    description = "Verifies all 15 standalone Fabric Mod JARs: fabric.mod.json, ServiceLoader, Mixins, zero split packages, and core JiJ."
    dependsOn(assembleModules, project(":suit-core").tasks.named("verifyCoreJarInJar"))

    val distDirProvider = modulesDistributionDir
    val expectedModules = productionModuleNames
    val expectedInternalVersion = "=$modVersion"

    doLast {
        val distDir = distDirProvider.get().asFile
        val jars = distDir.listFiles { f -> f.isFile && f.name.endsWith(".jar") }?.sortedBy { it.name } ?: emptyList()
        if (jars.size != expectedModules.size) {
            throw GradleException("Expected ${expectedModules.size} standalone module JARs in $distDir, found ${jars.size}: ${jars.map { it.name }}")
        }

        val slurper = JsonSlurper()
        val classOwners = mutableMapOf<String, String>()
        val packageOwners = mutableMapOf<String, MutableSet<String>>()

        for (modName in expectedModules) {
            val jarFile = jars.firstOrNull { it.name.startsWith("$modName-") && !it.name.endsWith("-sources.jar") }
                ?: throw GradleException("Missing assembled JAR for module '$modName' in $distDir")

            ZipFile(jarFile).use { zip ->
                val entries = zip.entries().asSequence().map { it.name }.toSet()

                // 1. Validate fabric.mod.json
                val modJsonEntry = zip.getEntry("fabric.mod.json")
                    ?: throw GradleException("${jarFile.name}: missing fabric.mod.json")
                @Suppress("UNCHECKED_CAST")
                val modJson = slurper.parse(zip.getInputStream(modJsonEntry)) as Map<String, Any?>
                val modId = modJson["id"] as? String
                if (modId != modName) {
                    throw GradleException("${jarFile.name}: expected fabric.mod.json id='$modName', got '$modId'")
                }

                // 2. Validate suit:module entrypoint class exists inside this JAR
                @Suppress("UNCHECKED_CAST")
                val entrypoints = modJson["entrypoints"] as? Map<String, Any?> ?: emptyMap()
                @Suppress("UNCHECKED_CAST")
                val suitModuleEps = entrypoints["suit:module"] as? List<Any?> ?: emptyList()
                if (suitModuleEps.isEmpty()) {
                    throw GradleException("${jarFile.name}: missing fabric.mod.json entrypoints['suit:module']")
                }
                for (ep in suitModuleEps) {
                    val className = when (ep) {
                        is String -> ep
                        is Map<*, *> -> ep["value"] as? String
                        else -> null
                    } ?: throw GradleException("${jarFile.name}: invalid suit:module entrypoint entry: $ep")
                    val classPath = className.replace('.', '/') + ".class"
                    if (classPath !in entries) {
                        throw GradleException("${jarFile.name}: suit:module entrypoint class '$className' not found in JAR")
                    }
                }

                // 3. Validate ServiceLoader SuitModuleBootstrap entries exist inside this JAR
                val serviceEntry = zip.getEntry("META-INF/services/prd.minecraft.suit.core.module.SuitModuleBootstrap")
                    ?: throw GradleException("${jarFile.name}: missing META-INF/services/prd.minecraft.suit.core.module.SuitModuleBootstrap")
                val serviceClasses = zip.getInputStream(serviceEntry).bufferedReader().readLines()
                    .map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
                if (serviceClasses.isEmpty()) {
                    throw GradleException("${jarFile.name}: empty SuitModuleBootstrap ServiceLoader file")
                }
                for (svcClass in serviceClasses) {
                    val classPath = svcClass.replace('.', '/') + ".class"
                    if (classPath !in entries) {
                        throw GradleException("${jarFile.name}: ServiceLoader class '$svcClass' not found in JAR")
                    }
                }

                // 4. Validate Mixin JSON configs and every listed Mixin class exist inside this JAR
                @Suppress("UNCHECKED_CAST")
                val mixins = modJson["mixins"] as? List<String> ?: emptyList()
                for (mixinJsonName in mixins) {
                    val mixinEntry = zip.getEntry(mixinJsonName)
                        ?: throw GradleException("${jarFile.name}: declared mixin config '$mixinJsonName' missing from JAR")
                    @Suppress("UNCHECKED_CAST")
                    val mixinJson = slurper.parse(zip.getInputStream(mixinEntry)) as Map<String, Any?>
                    val mixinPkg = (mixinJson["package"] as? String)?.replace('.', '/')
                        ?: throw GradleException("${jarFile.name}: mixin config '$mixinJsonName' missing 'package'")
                    val mixinClasses = buildList {
                        @Suppress("UNCHECKED_CAST")
                        addAll((mixinJson["mixins"] as? List<String>).orEmpty())
                        @Suppress("UNCHECKED_CAST")
                        addAll((mixinJson["server"] as? List<String>).orEmpty())
                        @Suppress("UNCHECKED_CAST")
                        addAll((mixinJson["client"] as? List<String>).orEmpty())
                    }
                    for (mc in mixinClasses) {
                        val mcPath = "$mixinPkg/${mc.replace('.', '/')}.class"
                        if (mcPath !in entries) {
                            throw GradleException("${jarFile.name}: mixin class '$mcPath' declared in '$mixinJsonName' not found in JAR")
                        }
                    }
                }

                // 5. Enforce 3-tier DAG module dependency rules across all 15 standalone modules in fabric.mod.json
                val expectedInternalDeps: Map<String, Set<String>> = mapOf(
                    "suit-core" to emptySet(),
                    "suit-social" to setOf("suit-core"),
                    "suit-zone" to setOf("suit-core", "suit-social"),
                    "suit-combat" to setOf("suit-core", "suit-social", "suit-zone"),
                    "suit-economy" to setOf("suit-core"),
                    "suit-storage" to setOf("suit-core"),
                    "suit-vessel-core" to setOf("suit-core", "suit-social", "suit-zone"),
                    "suit-mothership" to setOf("suit-core", "suit-zone", "suit-vessel-core"),
                    "suit-research" to setOf("suit-core", "suit-mothership"),
                    "suit-news-quest" to setOf("suit-core"),
                    "suit-ops" to setOf("suit-core"),
                    "suit-discord" to setOf("suit-core"),
                    "suit-exosuit" to setOf("suit-core", "suit-social", "suit-zone", "suit-combat"),
                    "suit-guild-ships" to setOf("suit-core", "suit-social", "suit-zone", "suit-vessel-core"),
                    "suit-planets" to setOf("suit-core", "suit-social", "suit-zone", "suit-vessel-core", "suit-mothership")
                )
                @Suppress("UNCHECKED_CAST")
                val dependsMap = (modJson["depends"] as? Map<String, Any?>) ?: emptyMap()
                val internalDepends = dependsMap.keys.filter { it in expectedModules }.toSet()
                val expected = expectedInternalDeps[modName]
                    ?: throw GradleException("${jarFile.name}: no DAG dependency rule registered for '$modName'")
                val forbidden = internalDepends - expected
                if (forbidden.isNotEmpty()) {
                    throw GradleException(
                        "${jarFile.name}: forbidden internal dependency(ies) $forbidden (expected=$expected, actual=$internalDepends)"
                    )
                }
                val missing = expected - internalDepends
                if (missing.isNotEmpty()) {
                    throw GradleException(
                        "${jarFile.name}: missing required internal dependency(ies) $missing (expected=$expected, actual=$internalDepends)"
                    )
                }
                for (dep in internalDepends) {
                    val ver = dependsMap[dep] as? String
                    if (ver != expectedInternalVersion) {
                        throw GradleException(
                            "${jarFile.name}: internal dependency '$dep' must pin version '$expectedInternalVersion', got '$ver'"
                        )
                    }
                }

                // 6. Track all .class files and packages to guarantee ZERO duplicate classes and ZERO split packages
                for (entryName in entries) {
                    if (!entryName.endsWith(".class") || entryName.startsWith("META-INF/")) continue
                    val prevOwner = classOwners.putIfAbsent(entryName, modName)
                    if (prevOwner != null) {
                        throw GradleException("Duplicate class '$entryName' found in both '$prevOwner' and '$modName'")
                    }
                    val pkg = entryName.substringBeforeLast('/', "")
                    packageOwners.getOrPut(pkg) { linkedSetOf() }.add(modName)
                }
            }
        }

        val splitPackages = packageOwners.filterValues { it.size > 1 }
        if (splitPackages.isNotEmpty()) {
            val detail = splitPackages.entries.joinToString("; ") { "${it.key} -> ${it.value}" }
            throw GradleException("Split packages detected across standalone module JARs: $detail")
        }

        logger.lifecycle(
            "verifyModuleJars PASSED: {} standalone Fabric JARs verified ({} classes, {} unique packages, 0 split packages).",
            expectedModules.size,
            classOwners.size,
            packageOwners.size
        )
    }
}

tasks.named("check") {
    dependsOn(verifyModuleJars)
}
