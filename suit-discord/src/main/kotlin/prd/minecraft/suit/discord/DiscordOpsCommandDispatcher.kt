package prd.minecraft.suit.discord

import org.slf4j.LoggerFactory
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.Zookie
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.OpsControlPlanePort
import prd.minecraft.suit.core.persistence.StaleDeliveryMonitor
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import java.time.Duration
import java.util.UUID

data class DiscordCommandOutcome(
    val allowed: Boolean,
    val message: String,
    val actorMinecraftUuid: UUID? = null
)

/**
 * Dual-authenticated Discord staff slash command dispatcher (`REQ-DSC-003`, `INV-DSC-001`, `INV-IDN-001`).
 *
 * Security invariants:
 * - NEVER trusts Discord roles alone.
 * - Resolves `discord_user_id -> minecraft_uuid` via `discord_account_links`, then verifies
 *   `:suit-core` Zanzibar permissions at `>= minZookie` before invoking [OpsControlPlanePort].
 * - Enforces `discord.public_chat_bridge.enabled = false` anti-metagaming default.
 */
class DiscordOpsCommandDispatcher(
    private val linkService: DiscordAccountLinkService,
    private val dbHandleProvider: () -> DatabaseHandle? = DatabaseManager::handleOrNull,
    private val controlPlaneProvider: () -> OpsControlPlanePort? = {
        SuitCoreRuntime.capabilities.getCapability<OpsControlPlanePort>()
    }
) {
    private val logger = LoggerFactory.getLogger(DiscordOpsCommandDispatcher::class.java)

    fun isPublicChatBridgeEnabled(): Boolean =
        DynamicParameterRegistry.listCachedParameters()
            .firstOrNull { it.paramKey == "discord.public_chat_bridge.enabled" }
            ?.paramValue?.toBooleanStrictOrNull() ?: false

    fun isPresenceFeedEnabled(): Boolean =
        DynamicParameterRegistry.listCachedParameters()
            .firstOrNull { it.paramKey == "discord.presence_feed.enabled" }
            ?.paramValue?.toBooleanStrictOrNull() ?: false

    suspend fun dispatchOpsCommand(
        discordUserId: String,
        subcommand: String,
        args: Map<String, String> = emptyMap(),
        minZookie: Zookie = Zookie.ZERO
    ): DiscordCommandOutcome {
        val mcUuid = linkService.findMinecraftUuidByDiscordId(discordUserId)
            ?: return DiscordCommandOutcome(
                allowed = false,
                message = "연동된 Minecraft 계정이 없습니다. 인게임에서 /discord link를 먼저 완료하세요."
            )

        val requiredRelation = when (subcommand.lowercase()) {
            "status", "sanction" -> "staff_moderator"
            "circuit", "stale" -> "staff_admin"
            else -> return DiscordCommandOutcome(false, "지원하지 않는 /suitops 하위 명령입니다: $subcommand", mcUuid)
        }

        val authorized = SuitAuthzEngine.checkFresh(
            subject = AuthzSubject.user(mcUuid),
            namespace = "server",
            objectId = "global",
            relation = requiredRelation,
            minZookie = minZookie,
            handle = dbHandleProvider()
        )
        if (!authorized) {
            logger.warn(
                "Dual-auth REJECTED /suitops {}: discordUserId={} minecraftUuid={} required=server:global#{}",
                subcommand,
                discordUserId,
                mcUuid,
                requiredRelation
            )
            return DiscordCommandOutcome(
                allowed = false,
                message = "권한 부족: Minecraft UUID($mcUuid)에 server:global#$requiredRelation 권한이 없습니다.",
                actorMinecraftUuid = mcUuid
            )
        }

        val ops = controlPlaneProvider()
            ?: return DiscordCommandOutcome(false, ":suit-ops 제어면(OpsControlPlanePort)이 로드되지 않았습니다.", mcUuid)

        logger.info(
            "Dual-auth ALLOWED /suitops {}: discordUserId={} minecraftUuid={} args={}",
            subcommand,
            discordUserId,
            mcUuid,
            args.keys
        )

        return when (subcommand.lowercase()) {
            "status" -> {
                val summary = ops.getHealthSummary()
                DiscordCommandOutcome(true, "서버 상태: $summary", mcUuid)
            }
            "circuit" -> {
                val gate = args["gate"] ?: return DiscordCommandOutcome(false, "gate 인자가 필요합니다.", mcUuid)
                val tripped = args["tripped"]?.toBooleanStrictOrNull()
                    ?: return DiscordCommandOutcome(false, "tripped(true/false) 인자가 필요합니다.", mcUuid)
                val reason = args["reason"] ?: "discord /suitops circuit"
                val (ok, msg) = ops.setCircuitBreaker(mcUuid, gate, tripped, formatAuditReason(reason, discordUserId))
                DiscordCommandOutcome(ok, msg, mcUuid)
            }
            "stale" -> {
                val list = ops.listStaleDeliveries(StaleDeliveryMonitor.DEFAULT_STALE_THRESHOLD_MINUTES)
                DiscordCommandOutcome(true, "Stale DELIVERING ${list.size}건 조회됨", mcUuid)
            }
            "sanction" -> {
                val targetRaw = args["targetUuid"] ?: return DiscordCommandOutcome(false, "targetUuid가 필요합니다.", mcUuid)
                val targetUuid = runCatching { UUID.fromString(targetRaw) }.getOrElse {
                    return DiscordCommandOutcome(false, "잘못된 targetUuid 형식입니다.", mcUuid)
                }
                val type = args["type"] ?: return DiscordCommandOutcome(false, "type이 필요합니다.", mcUuid)
                val rawMinutes = args["minutes"]?.trim()
                val duration = if (rawMinutes.isNullOrEmpty()) {
                    null
                } else {
                    val minutes = rawMinutes.toLongOrNull()
                    if (minutes == null || minutes <= 0L) {
                        return DiscordCommandOutcome(false, "minutes는 1 이상의 정수여야 합니다.", mcUuid)
                    }
                    Duration.ofMinutes(minutes)
                }
                val reason = args["reason"] ?: "discord /suitops sanction"
                val (ok, msg) = ops.issueSanction(
                    actorUuid = mcUuid,
                    targetUuid = targetUuid,
                    sanctionType = type,
                    duration = duration,
                    reason = formatAuditReason(reason, discordUserId)
                )
                DiscordCommandOutcome(ok, msg, mcUuid)
            }
            else -> DiscordCommandOutcome(false, "지원하지 않는 명령입니다.", mcUuid)
        }
    }

    companion object {
        const val MAX_AUDIT_REASON_LENGTH: Int = 255

        internal fun formatAuditReason(
            rawReason: String,
            discordUserId: String,
            maxLength: Int = MAX_AUDIT_REASON_LENGTH
        ): String {
            val tag = "[discord:$discordUserId]"
            if (tag.length >= maxLength) return tag.take(maxLength)
            val clean = rawReason.trim()
            if (clean.isEmpty()) return tag
            val suffix = " $tag"
            val bodyLimit = (maxLength - suffix.length).coerceAtLeast(0)
            return if (bodyLimit == 0) tag else "${clean.take(bodyLimit)}$suffix"
        }
    }
}
