package prd.minecraft.suit.core.registry

import java.util.concurrent.ConcurrentHashMap

enum class ContentKind {
    ITEM,
    BLOCK,
    ENTITY_ARCHETYPE,
    DISPLAY_TEMPLATE
}

data class RegisteredContentKey(
    val kind: ContentKind,
    val id: String
)

data class RegisteredContentEntry(
    val moduleId: String,
    val kind: ContentKind,
    val id: String,
    val value: Any
)

/**
 * Core Entity / Polymer Content Registry (`ADR-017` Core API #3).
 * Tracks all Polymer items, blocks, and procedural entity archetypes registered by independent JAR modules,
 * failing fast on duplicate identifier collisions across modules.
 */
class SuitContentRegistry {
    private val entries = ConcurrentHashMap<RegisteredContentKey, RegisteredContentEntry>()

    fun <T : Any> register(moduleId: String, kind: ContentKind, id: String, value: T): T {
        require(moduleId.isNotBlank()) { "moduleId must not be blank" }
        require(id.isNotBlank()) { "content id must not be blank" }
        val key = RegisteredContentKey(kind, id)
        val entry = RegisteredContentEntry(moduleId, kind, id, value)
        val existing = entries.putIfAbsent(key, entry)
        if (existing != null) {
            throw IllegalStateException(
                "Duplicate Suit $kind registration '$id' by module '$moduleId' (already registered by '${existing.moduleId}')"
            )
        }
        return value
    }

    fun isRegistered(kind: ContentKind, id: String): Boolean =
        entries.containsKey(RegisteredContentKey(kind, id))

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrNull(kind: ContentKind, id: String): T? =
        entries[RegisteredContentKey(kind, id)]?.value as? T

    fun listByKind(kind: ContentKind): List<RegisteredContentEntry> =
        entries.values.filter { it.kind == kind }.sortedBy { it.id }

    fun listAll(): List<RegisteredContentEntry> =
        entries.values.sortedWith(compareBy({ it.kind.ordinal }, { it.id }))

    fun clearForTest() {
        entries.clear()
    }
}
