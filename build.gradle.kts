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

        // M-10: Opt-in fast local pure-unit loop (~10-15s). Isolated in build/test-results/fastUnitTest/
        // so default `./gradlew test` and CI's RS-001 XML gate (`*/build/test-results/test/TEST-*.xml`) stay untouched.
        val testSourceSet = extensions.getByType<org.gradle.api.tasks.SourceSetContainer>().named("test")
        tasks.register<Test>("fastUnitTest") {
            group = "verification"
            description = "Runs pure unit tests only (excludes *Postgres*, DB-backed integration tests, ModularJarArchitectureIntegrationTest, and SuitCommandSystemV2Test)."
            testClassesDirs = testSourceSet.get().output.classesDirs
            classpath = testSourceSet.get().runtimeClasspath
            useJUnitPlatform()
            failOnNoDiscoveredTests.set(false)
            filter {
                isFailOnNoMatchingTests = false
            }
            exclude(
                "**/*Postgres*.class",
                "**/ModularJarArchitectureIntegrationTest*.class",
                "**/SuitCommandSystemV2Test*.class",
                // Non-*Postgres* classes that invoke DatabaseHandle.connect in src/test:
                "**/BazaarQueryIntegrationTest*.class",
                "**/CombatPipelineIntegrationTest*.class",
                "**/DiscordIntegrationTest*.class",
                "**/Audit2026HardeningAndOptTest*.class",
                "**/AuditBatch5SocialOptTest*.class",
                "**/AuditHardeningExosuitTest*.class",
                "**/SuitMetricsAndAlertSpiTest*.class",
                "**/MothershipGovernanceModeTest*.class",
                "**/StarterSupplyAndOnboardingTest*.class",
                "**/UnifiedClaimIntegrationTest*.class",
                "**/AuctionCoordinatorAndGuiTest*.class"
            )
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

val verifyMixinConventions = tasks.register("verifyMixinConventions") {
    group = "verification"
    description = "Enforces M-05 Option B shrink-only Kotlin Mixin allowlist (15 legacy files), forbids @Redirect/@Overwrite/companion object in Mixins, and forbids setAccessible/isAccessible=true in production code."

    val repoRoot = layout.projectDirectory.asFile
    val expectedModules = productionModuleNames

    doLast {
        // M-05 Option B shrink-only allowlist of untouched legacy Kotlin Mixins (15 total).
        // Remove an entry in the same change whenever converting or deleting that Mixin; never add new entries.
        val legacyKotlinMixinAllowlist = linkedSetOf(
            "suit-exosuit:ExosuitDamageMitigationMixin",
            "suit-exosuit:ServerPlayerDeathMixin",
            "suit-zone:ZoneChorusMixin",
            "suit-zone:ZoneCrafterMixin",
            "suit-zone:ZoneDispenserMixin",
            "suit-zone:ZoneDropperMixin",
            "suit-zone:ZoneFireMixin",
            "suit-zone:ZoneFluidMixin",
            "suit-zone:ZoneHorseInventoryMixin",
            "suit-zone:ZoneItemPickupMixin",
            "suit-zone:ZonePistonMixin",
            "suit-zone:ZoneRandomTeleportMixin",
            "suit-zone:ZoneSpongeMixin",
            "suit-zone:ZoneTeleportMixin",
            "suit-zone:ZoneWithdrawOnlyContainerMixin"
        )

        fun stripCommentsAndStrings(src: String, isKotlin: Boolean): String {
            val out = StringBuilder(src.length)
            val n = src.length
            var i = 0
            while (i < n) {
                val c = src[i]
                val next = if (i + 1 < n) src[i + 1] else '\u0000'
                when {
                    c == '/' && next == '/' -> {
                        out.append("  ")
                        i += 2
                        while (i < n && src[i] != '\n') {
                            out.append(' ')
                            i++
                        }
                    }
                    c == '/' && next == '*' -> {
                        out.append("  ")
                        i += 2
                        var depth = 1
                        while (i < n && depth > 0) {
                            if (isKotlin && i + 1 < n && src[i] == '/' && src[i + 1] == '*') {
                                out.append("  ")
                                depth++
                                i += 2
                            } else if (i + 1 < n && src[i] == '*' && src[i + 1] == '/') {
                                out.append("  ")
                                depth--
                                i += 2
                            } else {
                                out.append(if (src[i] == '\n') '\n' else ' ')
                                i++
                            }
                        }
                    }
                    c == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"' -> {
                        out.append("   ")
                        i += 3
                        while (i < n) {
                            if (i + 2 < n && src[i] == '"' && src[i + 1] == '"' && src[i + 2] == '"') {
                                out.append("   ")
                                i += 3
                                while (i < n && src[i] == '"') {
                                    out.append(' ')
                                    i++
                                }
                                break
                            }
                            out.append(if (src[i] == '\n') '\n' else ' ')
                            i++
                        }
                    }
                    c == '"' -> {
                        out.append(' ')
                        i++
                        while (i < n) {
                            val sc = src[i]
                            if (sc == '\\' && i + 1 < n) {
                                out.append(' ')
                                out.append(if (src[i + 1] == '\n') '\n' else ' ')
                                i += 2
                            } else if (sc == '"') {
                                out.append(' ')
                                i++
                                break
                            } else {
                                out.append(if (sc == '\n') '\n' else ' ')
                                i++
                            }
                        }
                    }
                    c == '\'' -> {
                        out.append(' ')
                        i++
                        while (i < n) {
                            val sc = src[i]
                            if (sc == '\\' && i + 1 < n) {
                                out.append("  ")
                                i += 2
                            } else if (sc == '\'') {
                                out.append(' ')
                                i++
                                break
                            } else {
                                out.append(if (sc == '\n') '\n' else ' ')
                                i++
                            }
                        }
                    }
                    else -> {
                        out.append(c)
                        i++
                    }
                }
            }
            return out.toString()
        }

        fun lineNumberOf(text: String, offset: Int): Int {
            var line = 1
            for (idx in 0 until offset.coerceAtMost(text.length)) {
                if (text[idx] == '\n') line++
            }
            return line
        }

        val forbiddenMixinAnnRe = Regex("""@(?:[A-Za-z0-9_.]+\.)?(Redirect|Overwrite)\b""")
        val forbiddenCompanionRe = Regex("""\bcompanion\s+object\b""")
        val forbiddenReflectionRe = Regex("""\.\s*setAccessible\s*\(\s*true\s*\)|\.\s*isAccessible\s*=\s*true\b""")

        val slurper = JsonSlurper()
        val violations = mutableListOf<String>()
        val declaredMixins = linkedSetOf<String>()
        val seenAllowlistedKotlin = linkedSetOf<String>()
        var javaMixinCount = 0
        var modulesWithMixins = 0

        for (modName in expectedModules) {
            val modDir = java.io.File(repoRoot, modName)
            val resDir = java.io.File(modDir, "src/main/resources")
            val mixinConfigs = resDir.listFiles { f ->
                f.isFile && f.name.startsWith("suit-") && f.name.endsWith(".mixins.json")
            }?.sortedBy { it.name }.orEmpty()

            if (mixinConfigs.isNotEmpty()) modulesWithMixins++

            for (cfgFile in mixinConfigs) {
                @Suppress("UNCHECKED_CAST")
                val cfg = slurper.parse(cfgFile) as Map<String, Any?>
                val pkg = (cfg["package"] as? String)?.trim()
                if (pkg.isNullOrEmpty()) {
                    violations += "$modName/${cfgFile.name}: missing 'package' field"
                    continue
                }
                val pkgPath = pkg.replace('.', '/')
                val entries = buildList {
                    @Suppress("UNCHECKED_CAST")
                    addAll((cfg["mixins"] as? List<String>).orEmpty())
                    @Suppress("UNCHECKED_CAST")
                    addAll((cfg["server"] as? List<String>).orEmpty())
                    @Suppress("UNCHECKED_CAST")
                    addAll((cfg["client"] as? List<String>).orEmpty())
                }

                for (entry in entries) {
                    val key = "$modName:$entry"
                    declaredMixins += key
                    val relClass = entry.replace('.', '/')
                    val javaFile = java.io.File(modDir, "src/main/java/$pkgPath/$relClass.java")
                    val ktFile = java.io.File(modDir, "src/main/kotlin/$pkgPath/$relClass.kt")
                    when {
                        javaFile.isFile && ktFile.isFile ->
                            violations += "$key: duplicate .java and .kt Mixin files exist"
                        javaFile.isFile -> {
                            javaMixinCount++
                            if (key in legacyKotlinMixinAllowlist) {
                                violations += "$key: converted to .java — remove from legacyKotlinMixinAllowlist in root build.gradle.kts"
                            }
                        }
                        ktFile.isFile -> {
                            if (key !in legacyKotlinMixinAllowlist) {
                                violations += "$key: new/unallowlisted Kotlin Mixin forbidden (M-05 Option B — write under src/main/java as .java)"
                            } else {
                                seenAllowlistedKotlin += key
                            }
                        }
                        else ->
                            violations += "$key: declared in ${cfgFile.name} but neither .java nor .kt source file exists"
                    }
                }
            }

            // Scan src/main for Mixin rules and production reflection ban.
            val mainDir = java.io.File(modDir, "src/main")
            if (mainDir.isDirectory) {
                mainDir.walkTopDown()
                    .filter { it.isFile && (it.extension == "java" || it.extension == "kt") }
                    .sortedBy { it.path }
                    .forEach { file ->
                        val relPath = file.relativeTo(repoRoot).invariantSeparatorsPath
                        val segments = relPath.split('/')
                        val mixinIdx = segments.indexOf("mixin")
                        val isKotlin = file.extension == "kt"
                        val stripped = stripCommentsAndStrings(file.readText(Charsets.UTF_8), isKotlin)

                        if (mixinIdx >= 0) {
                            if (isKotlin) {
                                val entryName = segments.drop(mixinIdx + 1)
                                    .joinToString(".")
                                    .removeSuffix(".kt")
                                val key = "$modName:$entryName"
                                if (key !in legacyKotlinMixinAllowlist) {
                                    violations += "$relPath: unallowlisted .kt file under mixin/ forbidden (M-05 Option B)"
                                } else if (key !in declaredMixins) {
                                    violations += "$relPath: allowlisted .kt Mixin is not declared in any suit-*.mixins.json"
                                }
                            }
                            for (m in forbiddenMixinAnnRe.findAll(stripped)) {
                                violations += "$relPath:${lineNumberOf(stripped, m.range.first)}: forbidden Mixin injector '${m.value}' (use MixinExtras instead — M-02)"
                            }
                            if (isKotlin) {
                                for (m in forbiddenCompanionRe.findAll(stripped)) {
                                    violations += "$relPath:${lineNumberOf(stripped, m.range.first)}: forbidden 'companion object' inside Mixin class"
                                }
                            }
                        }

                        for (m in forbiddenReflectionRe.findAll(stripped)) {
                            violations += "$relPath:${lineNumberOf(stripped, m.range.first)}: forbidden accessibility escalation '${m.value.trim()}' in production code (M-04)"
                        }
                    }
            }
        }

        val staleAllowlist = legacyKotlinMixinAllowlist - seenAllowlistedKotlin
        for (stale in staleAllowlist) {
            violations += "$stale: entry in legacyKotlinMixinAllowlist no longer exists as a .kt Mixin — shrink the allowlist in root build.gradle.kts"
        }

        if (violations.isNotEmpty()) {
            val detail = violations.joinToString("\n  - ", prefix = "  - ")
            throw GradleException("verifyMixinConventions FAILED with ${violations.size} violation(s):\n$detail")
        }

        val totalMixins = javaMixinCount + seenAllowlistedKotlin.size
        logger.lifecycle(
            "verifyMixinConventions PASSED: {} Java + {} legacy Kotlin = {} Mixins across {} modules (0 @Redirect, 0 @Overwrite, 0 companion object, 0 setAccessible/isAccessible).",
            javaMixinCount,
            seenAllowlistedKotlin.size,
            totalMixins,
            modulesWithMixins
        )
    }
}

tasks.register("fastUnitTest") {
    group = "verification"
    description = "Runs pure unit tests across all subprojects (excludes *Postgres*, DB-backed integration tests, ModularJarArchitectureIntegrationTest, and SuitCommandSystemV2Test)."
    dependsOn(subprojects.map { sub -> sub.tasks.matching { it.name == "fastUnitTest" } })
}

tasks.named("check") {
    dependsOn(verifyModuleJars, verifyMixinConventions)
}
