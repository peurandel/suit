package prd.minecraft.suit.social

import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.event.PlayerDisconnectedEvent
import prd.minecraft.suit.core.event.PlayerJoinedEvent
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.permission.SuitPermissionApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Marker metadata for the `:suit-social` Service JAR module (`ADR-014`, `ADR-015`, `ADR-017`).
 */
object SocialModule {
    const val MODULE_ID: String = "suit-social"

    val requiredModules: List<String> = listOf(CoreModuleBootstrap.MODULE_ID)

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_social",
        location = "classpath:db/migration/social",
        legacyBaselineVersion = "3",
        requiredLegacyTables = listOf(
            "guilds",
            "guild_roles",
            "guild_members",
            "guild_diplomacy",
            "guild_diplomacy_proposals",
            "guild_mercenary_contracts",
            "guild_invitations",
            "social_friends",
            "social_blocks"
        )
    )

    fun registerZanzibarNamespaces(snapshotProvider: () -> SocialSnapshot = { SocialRuntime.snapshotCache.snapshot() }) {
        SuitAuthzEngine.registerSchema {
            namespace("guild") {
                relation("leader") { set(thisUserset()) }
                relation("member") { set(thisUserset()) }
                for (perm in GuildPermission.entries) {
                    relation(perm.name.lowercase()) {
                        set(exclusion(union(thisUserset(), computed("leader")), fixed("server", "global", "banned")))
                    }
                }
            }
        }
        SuitAuthzEngine.registerExternalResolver("guild") { subject, objectId, relation, _ ->
            if (subject.namespace != "user" || subject.relation != null) return@registerExternalResolver false
            val userUuid = runCatching { UUID.fromString(subject.id) }.getOrNull() ?: return@registerExternalResolver false
            val guildId = runCatching { UUID.fromString(objectId) }.getOrNull() ?: return@registerExternalResolver false
            val member = snapshotProvider().memberOf(userUuid) ?: return@registerExternalResolver false
            if (member.guildId != guildId) return@registerExternalResolver false
            when (relation) {
                "leader" -> member.isLeader
                "member" -> true
                else -> {
                    val perm = GuildPermission.entries.firstOrNull { it.name.equals(relation, ignoreCase = true) }
                        ?: return@registerExternalResolver false
                    member.hasPermission(perm)
                }
            }
        }
    }
}

/**
 * Fabric `suit:module` entrypoint for `:suit-social` (`ADR-017`).
 */
class SocialModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = SocialModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = SocialModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = SocialModule.MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean = true

    private val snapshotReconcileInFlight = AtomicBoolean(false)

    override fun onInitialize(context: SuitModuleContext) {
        SocialModule.registerZanzibarNamespaces()
        context.capabilities.registerCapability<SuitPermissionApi>(object : SuitPermissionApi {
            override fun areCombatAllies(actorUuid: UUID, targetUuid: UUID): Boolean =
                SocialRuntime.iffResolver.resolve(actorUuid, targetUuid, IffContext.COMBAT_DAMAGE).friendlyFireBlocked

            override fun guildIdOf(playerUuid: UUID): UUID? =
                SocialRuntime.snapshotCache.snapshot().guildIdOf(playerUuid)

            override fun hasGuildPermission(playerUuid: UUID, guildId: UUID, permissionBit: Long): Boolean {
                val member = SocialRuntime.snapshotCache.snapshot().memberOf(playerUuid) ?: return false
                if (member.guildId != guildId) return false
                return member.isLeader || (member.permissionsMask and permissionBit) == permissionBit
            }
        })

        context.events.subscribeSync<PlayerJoinedEvent> { ev ->
            SocialRuntime.partyManager.onPlayerReconnect(ev.playerUuid)
        }
        context.events.subscribeSync<PlayerDisconnectedEvent> { ev ->
            SocialRuntime.partyManager.onPlayerDisconnect(ev.playerUuid)
        }

        var tickCounter = 0
        ServerTickEvents.END_SERVER_TICK.register {
            tickCounter++
            if (tickCounter >= 20) {
                tickCounter = 0
                SocialRuntime.partyManager.pruneExpiredDisconnects()
                reconcileSocialSnapshotIfDirty()
            }
        }
    }

    private fun reconcileSocialSnapshotIfDirty() {
        if (SuitCoreRuntime.isShuttingDown) return
        if (!SocialRuntime.snapshotCache.isDirty()) return
        val handle = DatabaseManager.handleOrNull() ?: return
        if (!snapshotReconcileInFlight.compareAndSet(false, true)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                SocialRuntime.snapshotCache.reconcileIfDirty(handle)
            } finally {
                snapshotReconcileInFlight.set(false)
            }
        }
    }

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: SuitModuleContext
    ) {
        SocialCommand.register(dispatcher)
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        SocialRuntime.preloadFromDatabase(handle)
    }

    override fun onServerStoppingAfterDrain(
        server: net.minecraft.server.MinecraftServer,
        context: SuitModuleContext
    ) {
        SocialRuntime.resetForShutdown()
    }
}
