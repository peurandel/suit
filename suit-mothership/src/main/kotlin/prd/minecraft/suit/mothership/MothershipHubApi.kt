package prd.minecraft.suit.mothership

import java.util.concurrent.ConcurrentHashMap

enum class MothershipHubServiceKind {
    BANK,
    BAZAAR,
    COUNCIL,
    SHIPYARD,
    CARGO_HUB,
    RESEARCH_LAB,
    QUEST_BOARD,
    SECURITY_OFFICE,
    SHOWROOM
}

data class MothershipHubMount(
    val serviceKind: MothershipHubServiceKind,
    val moduleId: String,
    val displayName: String,
    val commandHint: String
)

/**
 * Capability SPI registered by `:suit-mothership` into `:suit-core` `CapabilityRegistry` (`ADR-018`, `M4-2`),
 * allowing optional modules (`suit-economy`, `suit-storage`, `suit-research`, `suit-news-quest`) to mount
 * Mothership public hub services without creating circular module dependencies.
 */
interface MothershipHubService {
    fun mountService(mount: MothershipHubMount)
    fun mountedServices(): Map<MothershipHubServiceKind, MothershipHubMount>
    fun isMounted(kind: MothershipHubServiceKind): Boolean
}

class InMemoryMothershipHubService : MothershipHubService {
    private val mounts = ConcurrentHashMap<MothershipHubServiceKind, MothershipHubMount>()

    override fun mountService(mount: MothershipHubMount) {
        mounts[mount.serviceKind] = mount
    }

    override fun mountedServices(): Map<MothershipHubServiceKind, MothershipHubMount> =
        mounts.toMap()

    override fun isMounted(kind: MothershipHubServiceKind): Boolean =
        mounts.containsKey(kind)
}
