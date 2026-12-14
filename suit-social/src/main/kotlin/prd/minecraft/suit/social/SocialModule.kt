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
        registerSocialAuditBridge(context.capabilities)
        SocialModule.registerZanzibarNamespaces()
        context.capabilities.registerCapability<prd.minecraft.suit.core.chat.SocialWhisperFilterPort>(
            object : prd.minecraft.suit.core.chat.SocialWhisperFilterPort {
                override fun isBlockedBy(recipientUuid: UUID, senderUuid: UUID): Boolean =
                    SocialRuntime.snapshotCache.snapshot().isBlocked(recipientUuid, senderUuid)
            }
        )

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

        context.capabilities.registerCapability<prd.minecraft.suit.core.persistence.GuildMembershipHistoryPort>(
            object : prd.minecraft.suit.core.persistence.GuildMembershipHistoryPort {
                private val officerBits: Long =
                    GuildPermission.KICK.bit or GuildPermission.DIPLOMACY.bit or GuildPermission.ZONE_MANAGE.bit

                override fun isOfficerOrLeaderLockFree(userUuid: UUID, guildId: UUID): Boolean {
                    val member = SocialRuntime.snapshotCache.snapshot().memberOf(userUuid) ?: return false
                    if (member.guildId != guildId) return false
                    return member.isLeader || (member.permissionsMask and officerBits) != 0L
                }

                override fun areSamePartyOrGuildLockFree(userA: UUID, userB: UUID): Boolean {
                    if (userA == userB) return true
                    val party = SocialRuntime.partyManager.snapshot().sameParty(userA, userB)
                    if (party != null) return true
                    val socialSnap = SocialRuntime.snapshotCache.snapshot()
                    val gA = socialSnap.guildIdOf(userA)
                    return gA != null && gA == socialSnap.guildIdOf(userB)
                }

                override fun findRecentGuildForUserInTx(
                    conn: java.sql.Connection,
                    userUuid: UUID,
                    lookbackHours: Int
                ): UUID? {
                    val currentGuild = conn.prepareStatement(
                        "SELECT guild_id FROM guild_members WHERE user_uuid = ? LIMIT 1"
                    ).use { st ->
                        st.setObject(1, userUuid)
                        st.executeQuery().use { rs ->
                            if (rs.next()) rs.getObject("guild_id", UUID::class.java) else null
                        }
                    }
                    if (currentGuild != null) return currentGuild
                    val boundedHours = lookbackHours.coerceIn(1, 168)
                    return conn.prepareStatement(
                        """
                        SELECT guild_id
                        FROM guild_membership_history
                        WHERE user_uuid = ? AND occurred_at >= NOW() - (? * INTERVAL '1 hour')
                        ORDER BY occurred_at DESC
                        LIMIT 1
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, userUuid)
                        st.setInt(2, boundedHours)
                        st.executeQuery().use { rs ->
                            if (rs.next()) rs.getObject("guild_id", UUID::class.java) else null
                        }
                    }
                }

                override fun snapshotGuildMembersAndRecentLeaversInTx(
                    conn: java.sql.Connection,
                    guildId: UUID,
                    lookbackHours: Int
                ): prd.minecraft.suit.core.persistence.GuildLiabilityRoster {
                    val boundedHours = lookbackHours.coerceIn(1, 168)
                    val byUser = LinkedHashMap<UUID, prd.minecraft.suit.core.persistence.GuildLiabilityMember>()
                    conn.prepareStatement(
                        """
                        SELECT gm.user_uuid, gr.permissions_mask, (g.leader_uuid = gm.user_uuid) AS is_leader
                        FROM guild_members gm
                        JOIN guild_roles gr ON gr.guild_id = gm.guild_id AND gr.role_id = gm.role_id
                        JOIN guilds g ON g.guild_id = gm.guild_id
                        WHERE gm.guild_id = ?
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, guildId)
                        st.executeQuery().use { rs ->
                            while (rs.next()) {
                                val u = rs.getObject("user_uuid", UUID::class.java)
                                val mask = rs.getLong("permissions_mask")
                                val isLeader = rs.getBoolean("is_leader")
                                byUser[u] = prd.minecraft.suit.core.persistence.GuildLiabilityMember(
                                    userUuid = u,
                                    isOfficerOrLeader = isLeader || (mask and officerBits) != 0L,
                                    currentlyInGuild = true
                                )
                            }
                        }
                    }
                    conn.prepareStatement(
                        """
                        SELECT DISTINCT ON (user_uuid) user_uuid, permissions_mask, was_leader
                        FROM guild_membership_history
                        WHERE guild_id = ? AND occurred_at >= NOW() - (? * INTERVAL '1 hour')
                        ORDER BY user_uuid, occurred_at DESC
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, guildId)
                        st.setInt(2, boundedHours)
                        st.executeQuery().use { rs ->
                            while (rs.next()) {
                                val u = rs.getObject("user_uuid", UUID::class.java)
                                val mask = rs.getLong("permissions_mask")
                                val wasLeader = rs.getBoolean("was_leader")
                                val existing = byUser[u]
                                if (existing == null) {
                                    byUser[u] = prd.minecraft.suit.core.persistence.GuildLiabilityMember(
                                        userUuid = u,
                                        isOfficerOrLeader = wasLeader || (mask and officerBits) != 0L,
                                        currentlyInGuild = false
                                    )
                                }
                            }
                        }
                    }
                    return prd.minecraft.suit.core.persistence.GuildLiabilityRoster(
                        guildId = guildId,
                        membersAndRecentLeavers = byUser.values.toList()
                    )
                }
            }
        )

        context.capabilities.registerCapability<prd.minecraft.suit.core.gui.TabSummaryContributorPort>(
            object : prd.minecraft.suit.core.gui.TabSummaryContributorPort {
                override val order: Int = 10

                override fun contributeSegment(player: net.minecraft.server.level.ServerPlayer): net.minecraft.network.chat.Component? {
                    val snap = SocialRuntime.snapshotCache.snapshot()
                    val member = snap.memberOf(player.uuid) ?: return null
                    val tag = snap.guildInfoById[member.guildId]?.tag?.takeIf { it.isNotBlank() } ?: return null
                    return net.minecraft.network.chat.Component.literal("[$tag]").withStyle(net.minecraft.ChatFormatting.GOLD)
                }
            }
        )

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
