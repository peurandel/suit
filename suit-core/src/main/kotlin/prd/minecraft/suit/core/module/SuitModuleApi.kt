package prd.minecraft.suit.core.module

import com.mojang.brigadier.CommandDispatcher
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.registry.SuitContentRegistry
import prd.minecraft.suit.database.DatabaseHandle
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

enum class ModuleTier {
    CORE,
    SERVICE,
    FEATURE
}

enum class ModuleLifecycleState {
    DISCOVERED,
    CONTENT_REGISTERED,
    INITIALIZED,
    SCHEMA_READY,
    ACTIVE,
    DRAINING,
    STOPPED,
    FAILED
}

/**
 * Per-module Flyway migration specification (`ADR-017`, `INV-MOD-002`).
 * Each independent JAR module owns its own Flyway history table (`flyway_history_<module>`)
 * so arbitrary valid subsets of optional JARs can boot and evolve without version-gap conflicts.
 */
data class ModuleMigrationSpec(
    val moduleId: String,
    val historyTable: String,
    val location: String,
    val legacyBaselineVersion: String? = null,
    val requiredLegacyTables: List<String> = emptyList()
) {
    init {
        require(moduleId.isNotBlank()) { "moduleId must not be blank" }
        require(historyTable.matches(Regex("[a-z0-9_]+"))) {
            "historyTable must be lowercase alphanumeric/underscore, got '$historyTable'"
        }
        require(location.isNotBlank()) { "location must not be blank" }
    }
}

/**
 * Context passed to each [SuitModuleBootstrap] during lifecycle transitions.
 */
interface SuitModuleContext {
    val registry: SuitModuleRegistry
    val capabilities: CapabilityRegistry
    val events: SuitEventBus
    val content: SuitContentRegistry

    fun isModuleLoaded(moduleId: String): Boolean = registry.isModuleLoaded(moduleId)
}

/**
 * Standard Fabric-native entrypoint contract (`suit:module` in `fabric.mod.json` + `ServiceLoader`
 * for test/classpath discovery) implemented by every Core, Service, and Feature JAR module (`ADR-017`).
 */
interface SuitModuleBootstrap {
    val moduleId: String
    val tier: ModuleTier
    val requiredModules: List<String>
    val optionalModules: List<String>
        get() = emptyList()
    val migrationSpec: ModuleMigrationSpec?
        get() = null

    /**
     * When true, failure in [onPreloadDatabase] aborts DB handle publication and halts startup in PROD mode (C-02).
     */
    val failClosedInProdOnPreloadFailure: Boolean
        get() = false

    /** Register Polymer items/blocks/entity types before registries freeze. */
    fun onRegisterContent(context: SuitModuleContext) {}

    /** Register Fabric listeners, EventBus subscribers, and Core capability providers. */
    fun onInitialize(context: SuitModuleContext) {}

    /** Register Brigadier server commands. */
    fun onRegisterCommands(dispatcher: CommandDispatcher<CommandSourceStack>, context: SuitModuleContext) {}

    /** Preload lock-free read snapshots from PostgreSQL on IO during SERVER_STARTING (`INV-THR-001`). */
    suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {}

    /** Invoked on the server thread once the Minecraft server has started (`SERVER_STARTED`). */
    fun onServerStarted(server: MinecraftServer, context: SuitModuleContext) {}

    /** Invoked on `SERVER_STOPPING` BEFORE the IO/server-task `managedBlock` drain (e.g. flush open GUIs). */
    fun onServerStoppingBeforeDrain(server: MinecraftServer, context: SuitModuleContext) {}

    /** Invoked on `SERVER_STOPPING` AFTER IO drain and cancellation (clear in-flight maps/caches). */
    fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {}
}

/**
 * Thread-safe service/capability registry enabling soft-dependency (`suggests`) integrations
 * without eager cross-JAR classloading (`ADR-017`, `INV-MOD-001`).
 */
class CapabilityRegistry {
    private val providers = ConcurrentHashMap<Class<*>, CopyOnWriteArrayList<Any>>()

    fun <T : Any> register(type: Class<T>, implementation: T) {
        val list = providers.computeIfAbsent(type) { CopyOnWriteArrayList() }
        if (list.none { it === implementation }) {
            list.add(implementation)
        }
    }

    fun <T : Any> unregister(type: Class<T>, implementation: T) {
        providers[type]?.removeIf { it === implementation }
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrNull(type: Class<T>): T? =
        providers[type]?.firstOrNull() as? T

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getAll(type: Class<T>): List<T> =
        providers[type]?.map { it as T } ?: emptyList()

    fun isAvailable(type: Class<*>): Boolean = !providers[type].isNullOrEmpty()

    fun clear() {
        providers.clear()
    }
}

inline fun <reified T : Any> CapabilityRegistry.registerCapability(implementation: T) =
    register(T::class.java, implementation)

inline fun <reified T : Any> CapabilityRegistry.getCapability(): T? =
    getOrNull(T::class.java)

inline fun <reified T : Any> CapabilityRegistry.getCapabilities(): List<T> =
    getAll(T::class.java)

/**
 * Discovers, validates, topologically sorts, and tracks lifecycle states of Suit JAR modules (`ADR-017`).
 */
class SuitModuleRegistry {
    private val logger = LoggerFactory.getLogger(SuitModuleRegistry::class.java)
    private val states = ConcurrentHashMap<String, ModuleLifecycleState>()

    @Volatile
    private var orderedModules: List<SuitModuleBootstrap> = emptyList()

    @Volatile
    private var modulesById: Map<String, SuitModuleBootstrap> = emptyMap()

    fun modulesInOrder(): List<SuitModuleBootstrap> = orderedModules

    fun isModuleLoaded(moduleId: String): Boolean = modulesById.containsKey(moduleId)

    fun stateOf(moduleId: String): ModuleLifecycleState? = states[moduleId]

    fun setState(moduleId: String, state: ModuleLifecycleState) {
        states[moduleId] = state
    }

    /**
     * Registers and topologically orders an explicit collection of module bootstraps.
     * Fails fast on duplicate IDs, missing required dependencies, or dependency cycles (`INV-MOD-003`).
     */
    @Synchronized
    fun registerAll(modules: Collection<SuitModuleBootstrap>): List<SuitModuleBootstrap> {
        val sorted = topologicalSort(modules)
        orderedModules = sorted
        modulesById = sorted.associateBy { it.moduleId }
        states.clear()
        for (mod in sorted) {
            states[mod.moduleId] = ModuleLifecycleState.DISCOVERED
        }
        logger.info(
            "SuitModuleRegistry resolved {} module(s) in topological order: {}",
            sorted.size,
            sorted.joinToString(" -> ") { it.moduleId }
        )
        return sorted
    }

    fun migrationSpecsInOrder(): List<ModuleMigrationSpec> =
        orderedModules.mapNotNull { it.migrationSpec }

    @Synchronized
    fun resetForTest() {
        orderedModules = emptyList()
        modulesById = emptyMap()
        states.clear()
    }

    companion object {
        private val logger = LoggerFactory.getLogger(SuitModuleRegistry::class.java)

        /**
         * Discovers [SuitModuleBootstrap] implementations from Fabric Loader (`suit:module` entrypoint)
         * when running inside a Fabric runtime, or via standard JDK [ServiceLoader] in unit/integration tests.
         */
        fun discoverFromEnvironment(classLoader: ClassLoader = SuitModuleRegistry::class.java.classLoader): List<SuitModuleBootstrap> {
            val discovered = LinkedHashMap<String, SuitModuleBootstrap>()

            // 1. Try Fabric Loader custom entrypoint `suit:module` if Fabric is initialized.
            runCatching {
                val fabricLoaderClass = Class.forName("net.fabricmc.loader.api.FabricLoader", false, classLoader)
                val getInstance = fabricLoaderClass.getMethod("getInstance")
                val loaderInstance = getInstance.invoke(null)
                val getContainers = fabricLoaderClass.getMethod(
                    "getEntrypointContainers",
                    String::class.java,
                    Class::class.java
                )
                @Suppress("UNCHECKED_CAST")
                val containers = getContainers.invoke(
                    loaderInstance,
                    "suit:module",
                    SuitModuleBootstrap::class.java
                ) as? Collection<*>
                if (containers != null) {
                    for (container in containers) {
                        if (container == null) continue
                        val getEntrypoint = container.javaClass.getMethod("getEntrypoint")
                        val instance = getEntrypoint.invoke(container) as? SuitModuleBootstrap ?: continue
                        discovered.putIfAbsent(instance.moduleId, instance)
                    }
                }
            }.onFailure { ex ->
                logger.debug("FabricLoader suit:module discovery skipped (non-Fabric or test JVM): {}", ex.message)
            }

            // 2. Fallback via ServiceLoader when running outside Fabric Loader (e.g. JUnit test JVM).
            if (discovered.isEmpty()) {
                val loader = ServiceLoader.load(SuitModuleBootstrap::class.java, classLoader)
                for (module in loader) {
                    discovered.putIfAbsent(module.moduleId, module)
                }
            }

            return topologicalSort(discovered.values)
        }

        /**
         * Deterministic Kahn's topological sort with explicit missing-dependency and cycle diagnostics.
         */
        fun topologicalSort(modules: Collection<SuitModuleBootstrap>): List<SuitModuleBootstrap> {
            val byId = LinkedHashMap<String, SuitModuleBootstrap>()
            for (mod in modules) {
                require(mod.moduleId.isNotBlank()) { "Module ID must not be blank" }
                val previous = byId.put(mod.moduleId, mod)
                require(previous == null) { "Duplicate Suit module ID registered: '${mod.moduleId}'" }
            }

            val inDegree = mutableMapOf<String, Int>()
            val dependents = mutableMapOf<String, MutableList<String>>()
            for (id in byId.keys) {
                inDegree[id] = 0
                dependents[id] = mutableListOf()
            }

            for (mod in byId.values) {
                for (dep in mod.requiredModules.distinct()) {
                    require(byId.containsKey(dep)) {
                        "Suit module '${mod.moduleId}' requires missing module '$dep' (loaded: ${byId.keys.sorted()})"
                    }
                    require(dep != mod.moduleId) {
                        "Suit module '${mod.moduleId}' cannot depend on itself"
                    }
                    dependents.getValue(dep).add(mod.moduleId)
                    inDegree[mod.moduleId] = inDegree.getValue(mod.moduleId) + 1
                }
                // Optional dependencies do not fail when absent, but when present they order before the consumer.
                for (opt in mod.optionalModules.distinct()) {
                    if (opt == mod.moduleId || opt in mod.requiredModules) continue
                    if (byId.containsKey(opt)) {
                        dependents.getValue(opt).add(mod.moduleId)
                        inDegree[mod.moduleId] = inDegree.getValue(mod.moduleId) + 1
                    }
                }
            }

            val ready = java.util.PriorityQueue<String>(
                compareBy<String>({ byId.getValue(it).tier.ordinal }, { it })
            )
            for ((id, deg) in inDegree) {
                if (deg == 0) ready.add(id)
            }

            val result = mutableListOf<SuitModuleBootstrap>()
            while (ready.isNotEmpty()) {
                val id = ready.poll()
                result.add(byId.getValue(id))
                for (next in dependents.getValue(id)) {
                    val remaining = inDegree.getValue(next) - 1
                    inDegree[next] = remaining
                    if (remaining == 0) {
                        ready.add(next)
                    }
                }
            }

            if (result.size != byId.size) {
                val stuck = byId.keys.filterNot { id -> result.any { it.moduleId == id } }.sorted()
                throw IllegalStateException("Cyclic dependency detected among Suit modules: $stuck")
            }

            return result
        }
    }
}
