package prd.minecraft.suit.planets

import com.fasterxml.jackson.databind.ObjectMapper
import com.mojang.brigadier.CommandDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import org.slf4j.LoggerFactory
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.MothershipOrbitedPlanetChangedEvent
import prd.minecraft.suit.core.event.OrbitalExecutionEvasionDetectedEvent
import prd.minecraft.suit.core.event.PlayerDisconnectedEvent
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.CataclysmCampaignSummary
import prd.minecraft.suit.core.persistence.CataclysmOpsPort
import prd.minecraft.suit.core.persistence.CouncilDecreeExecutionPort
import prd.minecraft.suit.core.persistence.CouncilDecreeOutcome
import prd.minecraft.suit.core.persistence.OrbitalEnforcementPort
import prd.minecraft.suit.core.persistence.PlanetWarpTarget
import prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort
import prd.minecraft.suit.core.persistence.SecurityCrimeReportPort
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.mothership.MothershipHubMount
import prd.minecraft.suit.mothership.MothershipHubService
import prd.minecraft.suit.mothership.MothershipHubServiceKind
import prd.minecraft.suit.mothership.MothershipModule
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.ZoneProtectionModule
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

object PlanetsModule {
    const val MODULE_ID: String = "suit-planets"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        SocialModule.MODULE_ID,
        ZoneProtectionModule.MODULE_ID,
        VesselCoreModule.MODULE_ID,
        MothershipModule.MODULE_ID
    )

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_planets",
        location = "classpath:db/migration/planets",
        legacyBaselineVersion = null,
        requiredLegacyTables = emptyList()
    )

    const val PARAM_FINE_SINK_MODE: String = "planets.law.fine_sink_mode"
    val VALID_FINE_SINK_MODES: Set<String> = setOf("TREASURY", "BURN")

    fun validateFineSinkMode(rawValue: String) {
        if (rawValue != rawValue.trim() || rawValue.isEmpty() || rawValue.uppercase(java.util.Locale.ROOT) !in VALID_FINE_SINK_MODES) {
            throw IllegalArgumentException(
                "$PARAM_FINE_SINK_MODE 값은 TREASURY 또는 BURN 이어야 합니다 (입력: '$rawValue')"
            )
        }
    }

    fun registerDynamicParameterValidators() {
        DynamicParameterRegistry.registerCustomStringValidator(PARAM_FINE_SINK_MODE, ::validateFineSinkMode)
    }
}

object PlanetsRuntime {
    private val logger = LoggerFactory.getLogger(PlanetsRuntime::class.java)
    internal val deathListenerRegistered = AtomicBoolean(false)
    val snapshotCache: PlanetSecuritySnapshotCache = PlanetSecuritySnapshotCache()
    val evaluator: PlanetarySecurityEvaluator = PlanetarySecurityEvaluator(snapshotCache)
    val enforcement: OrbitalEnforcementRuntime = OrbitalEnforcementRuntime(
        onEvasionDetected = { targetUuid, dimId, reason, warrantExpiresAtMs ->
            logger.warn(
                "Orbital execution evasion detected (temporary warrant issued, no auto-ban): target={}, dim={}, reason={}, warrantExpiresAtMs={}",
                targetUuid, dimId, reason, warrantExpiresAtMs
            )
            if (!SuitCoreRuntime.isShuttingDown) {
                SuitCoreRuntime.events.postAsync(
                    OrbitalExecutionEvasionDetectedEvent(
                        targetUuid = targetUuid,
                        lastDimensionId = dimId,
                        reason = reason,
                        warrantExpiresAtMs = warrantExpiresAtMs,
                        detectedAt = Instant.now()
                    )
                )
            }
        }
    )

    init {
        PlanetsModule.registerDynamicParameterValidators()
    }

    suspend fun preloadFromDatabase(handle: DatabaseHandle) {
        snapshotCache.refreshFromDatabase(handle)
    }

    fun resetForShutdown() {
        enforcement.clearAll()
        snapshotCache.reset()
    }
}

/**
 * Bridges `:suit-mothership`'s Council legislation engine with `:suit-planets` tables and `system_parameters`
 * inside `:suit-mothership`'s PostgreSQL transactions (`INV-MSH-002`).
 */
class PlanetsCouncilDecreeAdapter(
    private val dbProvider: () -> DatabaseHandle?,
    private val snapshotCache: PlanetSecuritySnapshotCache = PlanetsRuntime.snapshotCache
) : CouncilDecreeExecutionPort {

    companion object {
        private val mapper = ObjectMapper()
    }

    override fun validateProposalPayload(proposalType: String, payloadJson: String): Pair<Boolean, String> {
        val node = runCatching { mapper.readTree(payloadJson) }.getOrNull()
            ?: return false to "JSON 파싱 실패"
        if (!node.isObject) return false to "페이로드는 JSON 객체여야 합니다."

        return when (proposalType) {
            "SET_PLANET_SECURITY" -> {
                val key = node.path("planetKey").asText("").trim()
                val rating = node.path("baseSecurityMilli")
                if (key.isEmpty()) return false to "SET_PLANET_SECURITY 페이로드에 planetKey가 필요합니다."
                if (!rating.isIntegralNumber || rating.asInt() !in -1_000..1_000) {
                    return false to "baseSecurityMilli는 -1000..1000 정수여야 합니다."
                }
                true to ""
            }
            "AMNESTY_DEAL" -> {
                val targetRaw = node.path("targetUserUuid").asText("").trim()
                if (runCatching { UUID.fromString(targetRaw) }.isFailure) {
                    return false to "AMNESTY_DEAL 페이로드에 올바른 targetUserUuid가 필요합니다."
                }
                val coins = node.path("indemnityCoins").asLong(-1L)
                val probH = node.path("probationHours").asInt(-1)
                if (coins < 0L || probH < 0) {
                    return false to "indemnityCoins와 probationHours는 0 이상이어야 합니다."
                }
                if (coins == 0L && probH == 0) {
                    return false to "indemnityCoins와 probationHours가 모두 0일 수 없습니다."
                }
                true to ""
            }
            "AMEND_SECURITY_LAW" -> {
                val params = node.path("parameters")
                val tiers = node.path("indemnityTiers")
                val hasParams = params.isObject && params.size() > 0
                val hasTiers = tiers.isArray && tiers.size() > 0
                if (!hasParams && !hasTiers) {
                    return false to "AMEND_SECURITY_LAW 페이로드는 parameters 또는 indemnityTiers 중 하나 이상을 포함해야 합니다."
                }
                if (hasParams) {
                    val fields = params.properties().iterator()
                    while (fields.hasNext()) {
                        val (k, v) = fields.next()
                        if (!k.startsWith("planets.law.")) {
                            return false to "보안 법률 개정 안건은 'planets.law.*' 키만 대상화할 수 있습니다: $k"
                        }
                        if (k == PlanetsModule.PARAM_FINE_SINK_MODE) {
                            if (!v.isTextual) {
                                return false to "${PlanetsModule.PARAM_FINE_SINK_MODE} 값은 문자열(TREASURY 또는 BURN)이어야 합니다."
                            }
                            try {
                                PlanetsModule.validateFineSinkMode(v.asText())
                            } catch (ex: IllegalArgumentException) {
                                return false to (ex.message ?: "${PlanetsModule.PARAM_FINE_SINK_MODE} 값이 유효하지 않습니다.")
                            }
                        }
                    }
                }
                true to ""
            }
            else -> true to ""
        }
    }

    override fun extractLockUserUuids(proposalType: String, payloadJson: String): Set<UUID> {
        if (proposalType != "AMNESTY_DEAL") return emptySet()
        val raw = runCatching { mapper.readTree(payloadJson) }
            .getOrNull()
            ?.path("targetUserUuid")
            ?.asText("")
            .orEmpty()
            .trim()
        val target = runCatching { UUID.fromString(raw) }.getOrNull() ?: return emptySet()
        return setOf(target)
    }

    override fun executePassedDecreeInTx(
        conn: Connection,
        proposalId: UUID,
        proposalType: String,
        payloadJson: String,
        actorUuid: UUID?
    ): CouncilDecreeOutcome {
        val db = dbProvider() ?: return CouncilDecreeOutcome(false, "DatabaseHandle이 초기화되지 않았습니다.", deferred = true)
        val node = runCatching { mapper.readTree(payloadJson) }.getOrNull()
            ?: return CouncilDecreeOutcome(false, "페이로드 JSON 손상")
        return when (proposalType) {
            "SET_PLANET_SECURITY" -> {
                val key = node.path("planetKey").asText("").trim()
                val rating = node.path("baseSecurityMilli").asInt()
                PlanetRegistryService(db, snapshotCache).applyCouncilPlanetSecurityInTx(conn, proposalId, key, rating)
            }
            "AMNESTY_DEAL" -> {
                val targetUuid = runCatching { UUID.fromString(node.path("targetUserUuid").asText("")) }.getOrNull()
                    ?: return CouncilDecreeOutcome(false, "targetUserUuid가 유효하지 않습니다.")
                val coins = node.path("indemnityCoins").asLong(-1L)
                val probH = node.path("probationHours").asInt(-1)
                SecurityStandingService(db, snapshotCache).createPlenaryAmnestyDealInTx(conn, proposalId, targetUuid, coins, probH)
            }
            else -> CouncilDecreeOutcome(false, "지원하지 않는 자동 집행 유형: $proposalType")
        }
    }

    override fun applyReviewedSecurityLawInTx(
        conn: Connection,
        proposalId: UUID,
        effectivePayloadJson: String,
        reviewerUuid: UUID?,
        reason: String
    ): CouncilDecreeOutcome {
        val (valid, err) = validateProposalPayload("AMEND_SECURITY_LAW", effectivePayloadJson)
        if (!valid) return CouncilDecreeOutcome(false, err)
        val node = mapper.readTree(effectivePayloadJson)
        var appliedCount = 0

        val paramsNode = node.path("parameters")
        if (paramsNode.isObject && paramsNode.size() > 0) {
            val updates = LinkedHashMap<String, String>()
            val fields = paramsNode.properties().iterator()
            while (fields.hasNext()) {
                val (k, v) = fields.next()
                updates[k] = v.asText()
            }
            try {
                DynamicParameterRegistry.updateParametersBatchInConnection(
                    conn = conn,
                    updates = updates,
                    actorUuid = reviewerUuid,
                    reason = "council[$proposalId]: $reason",
                    allowedTiers = null // staff_admin explicit manual review
                )
                appliedCount += updates.size
            } catch (ex: IllegalArgumentException) {
                return CouncilDecreeOutcome(false, ex.message ?: "파라미터 검증 실패")
            }
        }

        val tiersNode = node.path("indemnityTiers")
        if (tiersNode.isArray && tiersNode.size() > 0) {
            for (tier in tiersNode) {
                val tierKey = tier.path("tierKey").asText("").trim()
                val coins = tier.path("indemnityCoins").asLong(-1L)
                val probH = tier.path("probationHours").asInt(-1)
                if (tierKey.isEmpty() || coins < 0L || probH < 0) {
                    return CouncilDecreeOutcome(false, "indemnityTiers 항목이 유효하지 않습니다.")
                }
                val updatedRows = conn.prepareStatement(
                    """
                    UPDATE security_statute_indemnity_tiers
                    SET indemnity_coins = ?, probation_hours = ?, updated_by_proposal_id = ?, updated_at = NOW()
                    WHERE tier_key = ?
                    """.trimIndent()
                ).use { st ->
                    st.setLong(1, coins)
                    st.setInt(2, probH)
                    st.setObject(3, proposalId)
                    st.setString(4, tierKey)
                    st.executeUpdate()
                }
                if (updatedRows == 0) {
                    return CouncilDecreeOutcome(false, "존재하지 않는 표준 배상표 티어입니다: $tierKey")
                }
                appliedCount++
            }
        }

        return CouncilDecreeOutcome(true, "운영자 검토 승인 완료 — 보안 법률 $appliedCount 건 반영")
    }

    override fun resolvePlanetWarpTargetInTx(conn: Connection, planetKey: String): PlanetWarpTarget? {
        val db = dbProvider() ?: return null
        return PlanetRegistryService(db, snapshotCache).resolveWarpTargetInTx(conn, planetKey)
    }

    override suspend fun refreshSecurityCachesAfterCommit() {
        val db = dbProvider() ?: return
        snapshotCache.refreshBestEffort(db)
    }
}

/**
 * Fabric `suit:module` entrypoint for the 15th standalone Feature JAR `:suit-planets` (`ADR-024`).
 */
class PlanetsModuleBootstrap : SuitModuleBootstrap {
    private val logger = LoggerFactory.getLogger(PlanetsModuleBootstrap::class.java)
    override val moduleId: String = PlanetsModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.FEATURE
    override val requiredModules: List<String> = PlanetsModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = PlanetsModule.MIGRATION_SPEC
    override val failClosedInProdOnPreloadFailure: Boolean
        get() = SecurityLawConfig.from(DynamicParameterRegistry.snapshot()).orbitalSecurityEnabled

    private val reconcileInFlight = AtomicBoolean(false)

    override fun onInitialize(context: SuitModuleContext) {
        PlanetsModule.registerDynamicParameterValidators()
        context.capabilities.registerCapability<PlanetarySecurityPolicyPort>(PlanetsRuntime.evaluator)
        context.capabilities.registerCapability<OrbitalEnforcementPort>(PlanetsRuntime.enforcement)
        context.capabilities.registerCapability<CouncilDecreeExecutionPort>(
            PlanetsCouncilDecreeAdapter(dbProvider = { DatabaseManager.handleOrNull() })
        )
        context.capabilities.registerCapability<SecurityCrimeReportPort>(object : SecurityCrimeReportPort {
            override fun recordSelfDefenseWindow(victimUuid: UUID, attackerUuid: UUID, now: Instant) {
                PlanetsRuntime.evaluator.recordSelfDefense(victimUuid, attackerUuid, now)
            }

            override fun recordIllegalPvpAssaultAsync(
                attackerUuid: UUID,
                victimUuid: UUID,
                dimensionId: String,
                effectiveSecurityMilli: Int,
                isHighSec: Boolean,
                isEnlisteeViolation: Boolean
            ) {
                val handle = DatabaseManager.handleOrNull() ?: return
                SuitCoreRuntime.ioScope.launch {
                    try {
                        SecurityStandingService(handle, PlanetsRuntime.snapshotCache).recordIllegalPvpCrime(
                            attackerUuid = attackerUuid,
                            eventKind = if (isHighSec) "HIGH_SEC_PVP" else "LOW_SEC_PVP",
                            reason = "불법 선제 공격 ($dimensionId, ${effectiveSecurityMilli / 1000.0})",
                            isEnlisteeViolation = isEnlisteeViolation
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ex: Exception) {
                        logger.error("Failed to record illegal PvP crime for {}", attackerUuid, ex)
                    }
                }
            }

            override fun recordAccompliceSupportAsync(
                helperUuid: UUID,
                criminalUuid: UUID,
                dimensionId: String,
                effectiveSecurityMilli: Int
            ) {
                if (helperUuid == criminalUuid) return
                if (!PlanetsRuntime.evaluator.isOrbitalSecurityActive()) return
                val law = SecurityLawConfig.from(DynamicParameterRegistry.snapshot())
                if (effectiveSecurityMilli < law.lowSecMinMilli) return
                val targetStanding = PlanetsRuntime.evaluator.playerStanding(criminalUuid)
                if (!targetStanding.isCriminalFlagged &&
                    !targetStanding.isOutlaw &&
                    !targetStanding.isMothershipHostile
                ) {
                    return
                }
                val handle = DatabaseManager.handleOrNull() ?: return
                SuitCoreRuntime.ioScope.launch {
                    try {
                        SecurityStandingService(handle, PlanetsRuntime.snapshotCache).recordIllegalPvpCrime(
                            attackerUuid = helperUuid,
                            eventKind = "ACCOMPLICE_SUPPORT",
                            reason = "범죄자($criminalUuid) 수리/버프 지원 ($dimensionId)"
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ex: Exception) {
                        logger.error("Failed to record accomplice support for {}", helperUuid, ex)
                    }
                }
            }

            override fun recordHighSecLootTheftAsync(
                looterUuid: UUID,
                victimUuid: UUID,
                dimensionId: String,
                effectiveSecurityMilli: Int
            ) {
                val handle = DatabaseManager.handleOrNull() ?: return
                SuitCoreRuntime.ioScope.launch {
                    try {
                        SecurityStandingService(handle, PlanetsRuntime.snapshotCache).recordIllegalPvpCrime(
                            attackerUuid = looterUuid,
                            eventKind = "HIGH_SEC_LOOT_THEFT",
                            reason = "고보안 피격자($victimUuid) 전리품 절도/공범 ($dimensionId)"
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ex: Exception) {
                        logger.error("Failed to record High-Sec loot theft for {}", looterUuid, ex)
                    }
                }
            }

            override fun recordOutlawKillAsync(
                killerUuid: UUID,
                victimUuid: UUID,
                victimGearValueEstimate: Long,
                dimensionId: String
            ) {
                val handle = DatabaseManager.handleOrNull() ?: return
                SuitCoreRuntime.ioScope.launch {
                    try {
                        SecurityStandingService(handle, PlanetsRuntime.snapshotCache).recordOutlawKillRecovery(
                            killerUuid = killerUuid,
                            victimUuid = victimUuid,
                            victimGearValueEstimate = victimGearValueEstimate
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ex: Exception) {
                        logger.error("Failed to record outlaw kill recovery for {}", killerUuid, ex)
                    }
                }
            }

            override fun recordHighSecVictimDeath(victimUuid: UUID, killerUuid: UUID, dimensionId: String, now: Instant) {
                PlanetsRuntime.evaluator.registerHighSecVictimLoot(victimUuid, dimensionId, now)
            }
        })

        context.capabilities.registerCapability<CataclysmOpsPort>(object : CataclysmOpsPort {
            override suspend fun getActiveCampaignSummary(): CataclysmCampaignSummary? =
                DatabaseManager.handleOrNull()?.let { handle ->
                    val svc = CataclysmService(handle, PlanetsRuntime.snapshotCache)
                    svc.evaluateAndAdvanceEligibility()
                    svc.getActiveCampaignSummary()
                }

            override suspend fun declareCataclysmPrep(actorUuid: UUID, reason: String): Pair<Boolean, String> {
                val h = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
                val svc = CataclysmService(h, PlanetsRuntime.snapshotCache)
                svc.evaluateAndAdvanceEligibility()
                val r = svc.declareCataclysmPrep(actorUuid, reason)
                return r.success to r.message
            }

            override suspend fun selectCataclysmAttackRoute(
                actorUuid: UUID,
                routeKey: String,
                reason: String
            ): Pair<Boolean, String> {
                val cleanReason = reason.trim()
                if (cleanReason.isEmpty()) return false to "감사 사유(reason)는 필수입니다."
                val h = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
                val r = CataclysmService(h, PlanetsRuntime.snapshotCache).selectAttackRoute(routeKey)
                if (r.success) {
                    logger.info(
                        "Cataclysm attack route set to '{}' by operator {} (reason={})",
                        r.data?.selectedRouteKey ?: routeKey,
                        actorUuid,
                        cleanReason
                    )
                }
                return r.success to r.message
            }

            override suspend fun activateCataclysm(actorUuid: UUID, reason: String): Pair<Boolean, String> {
                val h = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
                val r = CataclysmService(h, PlanetsRuntime.snapshotCache).activateCataclysm(actorUuid, reason)
                return r.success to r.message
            }

            override suspend fun concludeCataclysm(actorUuid: UUID, outcome: String, reason: String): Pair<Boolean, String> {
                val h = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
                val r = CataclysmService(h, PlanetsRuntime.snapshotCache).concludeCataclysm(actorUuid, outcome, reason)
                return r.success to r.message
            }

            override suspend fun abortCataclysm(actorUuid: UUID, reason: String): Pair<Boolean, String> {
                val h = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
                val r = CataclysmService(h, PlanetsRuntime.snapshotCache).abortCataclysm(actorUuid, reason)
                return r.success to r.message
            }

            override suspend fun registerPlanet(
                actorUuid: UUID,
                planetKey: String,
                dimensionId: String,
                displayName: String,
                resourceTier: String,
                baseSecurityMilli: Int,
                minSecurityMilli: Int,
                maxSecurityMilli: Int,
                orbitalAltitudeY: Double
            ): Pair<Boolean, String> {
                val h = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
                val tier = PlanetResourceTier.fromNameOrNull(resourceTier)
                    ?: return false to "알 수 없는 자원 티어: $resourceTier (LOW_TIER|MID_TIER|HIGH_TIER_CATALYST|HUB)"
                val r = PlanetRegistryService(h, PlanetsRuntime.snapshotCache).registerPlanet(
                    planetKey = planetKey,
                    dimensionId = dimensionId,
                    displayName = displayName,
                    resourceTier = tier,
                    baseSecurityMilli = baseSecurityMilli,
                    minSecurityMilli = minSecurityMilli,
                    maxSecurityMilli = maxSecurityMilli,
                    orbitalAltitudeY = orbitalAltitudeY
                )
                return r.success to r.message
            }

            override suspend fun adminAdjustStanding(
                actorUuid: UUID,
                targetUuid: UUID,
                newStandingMilli: Int,
                reason: String
            ): Pair<Boolean, String> {
                val h = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
                val r = SecurityStandingService(h, PlanetsRuntime.snapshotCache).adminSetStanding(actorUuid, targetUuid, newStandingMilli, reason)
                return r.success to r.message
            }

            override suspend fun setOrbitalSecurityEnabled(actorUuid: UUID, enabled: Boolean, reason: String): Pair<Boolean, String> {
                val h = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
                DynamicParameterRegistry.updateParameter(
                    db = h,
                    paramKey = "planets.orbital_security_enabled",
                    newValue = enabled.toString(),
                    actorUuid = actorUuid,
                    reason = reason,
                    allowedTiers = null
                )
                return true to "모선 궤도 보안 체계가 ${if (enabled) "활성화(ON)" else "비활성화(OFF)"}되었습니다."
            }

            override suspend fun listPlanetsSummary(): List<String> {
                val h = DatabaseManager.handleOrNull() ?: return emptyList()
                val planets = PlanetRegistryService(h, PlanetsRuntime.snapshotCache).listPlanets()
                val orbitedKey = PlanetsRuntime.snapshotCache.snapshot().orbitedPlanetKey
                return planets.map { p ->
                    val star = if (p.planetKey == orbitedKey) " ★모선정박" else ""
                    "[${p.planetKey}] ${p.displayName} (${p.dimensionId}) | ${p.resourceTier} | ${p.baseSecurityMilli}m (${p.minSecurityMilli}..${p.maxSecurityMilli})$star"
                }
            }

            override suspend fun setPlanetSecurityByOps(
                actorUuid: UUID,
                planetKey: String,
                baseSecurityMilli: Int,
                reason: String
            ): Pair<Boolean, String> {
                val h = DatabaseManager.handleOrNull() ?: return false to "DB가 초기화되지 않았습니다."
                val r = PlanetRegistryService(h, PlanetsRuntime.snapshotCache).operatorSetPlanetSecurity(
                    planetKey = planetKey,
                    newBaseSecurityMilli = baseSecurityMilli,
                    actorUuid = actorUuid,
                    reason = reason
                )
                return r.success to r.message
            }
        })

        // Mount Security Office into Mothership Hub
        context.capabilities.getCapability<MothershipHubService>()?.mountService(
            MothershipHubMount(
                serviceKind = MothershipHubServiceKind.SECURITY_OFFICE,
                moduleId = PlanetsModule.MODULE_ID,
                displayName = "보안 사무소",
                commandHint = "/security status"
            )
        )

        context.capabilities.registerCapability<prd.minecraft.suit.core.gui.TabSummaryContributorPort>(
            object : prd.minecraft.suit.core.gui.TabSummaryContributorPort {
                override val order: Int = 30

                override fun contributeSegment(player: net.minecraft.server.level.ServerPlayer): net.minecraft.network.chat.Component? {
                    if (!PlanetsRuntime.evaluator.isOrbitalSecurityActive()) return null
                    val dimId = player.level().dimension().identifier().toString()
                    val isMothership = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator
                        .primaryZoneAt(dimId, player.x, player.y, player.z)
                        ?.zoneType == prd.minecraft.suit.zone.ZoneType.MOTHERSHIP
                    val sec = PlanetsRuntime.evaluator.resolveSecurityAt(dimId, player.x, player.y, player.z, isMothershipInterior = isMothership)
                    val st = PlanetsRuntime.evaluator.playerStanding(player.uuid)
                    val secVal = String.format("%.1f", sec.effectiveSecurityMilli / 1000.0)
                    val stVal = String.format("%.1f", st.standingMilli / 1000.0)
                    val prefix = if (st.isOutlaw || st.isMothershipHostile) "[수배] " else ""
                    val color = when {
                        st.isOutlaw || st.isMothershipHostile -> net.minecraft.ChatFormatting.RED
                        sec.effectiveSecurityMilli >= 500 -> net.minecraft.ChatFormatting.AQUA
                        sec.effectiveSecurityMilli >= 0 -> net.minecraft.ChatFormatting.YELLOW
                        else -> net.minecraft.ChatFormatting.GOLD
                    }
                    return net.minecraft.network.chat.Component.literal("${prefix}보안 $secVal (내 등급 $stVal)").withStyle(color)
                }
            }
        )

        context.events.subscribeAsync<MothershipOrbitedPlanetChangedEvent> { _ ->
            DatabaseManager.handleOrNull()?.let { PlanetsRuntime.snapshotCache.refreshBestEffort(it) }
        }
        context.events.subscribeAsync<prd.minecraft.suit.core.event.ResearchNodeUnlockedEvent> { _ ->
            DatabaseManager.handleOrNull()?.let { handle ->
                CataclysmService(handle, PlanetsRuntime.snapshotCache).evaluateAndAdvanceEligibility()
            }
        }

        if (PlanetsRuntime.deathListenerRegistered.compareAndSet(false, true)) {
            ServerLivingEntityEvents.AFTER_DEATH.register { entity, _ ->
                if (entity is ServerPlayer) {
                    PlanetsRuntime.enforcement.clearTarget(entity.uuid)
                }
            }
        }

        var tick = 0
        ServerTickEvents.END_SERVER_TICK.register { server ->
            tick++
            if (tick >= 20) {
                tick = 0
                PlanetsRuntime.evaluator.pruneVolatileWindows()
                PlanetsRuntime.enforcement.tickServerPulse(server)
                reconcileIfDirty()
            }
        }
    }

    private fun reconcileIfDirty() {
        if (SuitCoreRuntime.isShuttingDown) return
        if (!PlanetsRuntime.snapshotCache.isDirty()) return
        val handle = DatabaseManager.handleOrNull() ?: return
        if (!reconcileInFlight.compareAndSet(false, true)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                PlanetsRuntime.snapshotCache.reconcileIfDirty(handle)
            } finally {
                reconcileInFlight.set(false)
            }
        }
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        PlanetsCommand.register(dispatcher)
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        PlanetsRuntime.preloadFromDatabase(handle)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        PlanetsRuntime.resetForShutdown()
    }
}
