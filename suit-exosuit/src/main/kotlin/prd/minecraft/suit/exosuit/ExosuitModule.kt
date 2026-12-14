package prd.minecraft.suit.exosuit

import com.mojang.brigadier.CommandDispatcher
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.combat.CombatBallisticsModule
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.SystemParameterSnapshot
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.event.GuiBeforeOpenEvent
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.StaleDeliveryAuditor
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.exosuit.command.SuitCommand
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.ZoneProtectionModule
import prd.minecraft.suit.zone.ZoneSuitEnforcementHook
import java.util.UUID

/**
 * Marker metadata for the `:suit-exosuit` Feature JAR module (`ADR-011`, `ADR-017`).
 * Zero compile-time or runtime dependency on `suit-economy`.
 */
object ExosuitModule {
    const val MODULE_ID: String = "suit-exosuit"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        SocialModule.MODULE_ID,
        ZoneProtectionModule.MODULE_ID,
        CombatBallisticsModule.MODULE_ID
    )

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_exosuit",
        location = "classpath:db/migration/exosuit",
        legacyBaselineVersion = "3",
        requiredLegacyTables = listOf(
            "suits",
            "suit_events",
            "suit_blueprints",
            "suit_part_definitions",
            "suit_cores",
            "armory_deliveries"
        )
    )

    fun formatStaleSuitSummary(record: SuitRecord): String =
        "suit=${record.suitUuid} | owner=${record.ownerUuid} | model=${record.modelId} | reservedAt=${record.deliveryReservedAt} | token=${record.deliveryToken}"

    fun formatStaleArmorySummary(record: ArmoryDeliveryRecord): String {
        val itemSummary = record.decodePayload().items.mapIndexed { idx, entry ->
            "$idx:${entry.javaClass.simpleName}(${entry.label()})"
        }.joinToString(", ")
        return "armory=${record.deliveryId} | type=${record.packageType} | owner=${record.ownerUuid} | reservedAt=${record.deliveryReservedAt} | token=${record.deliveryToken} | items=[$itemSummary]"
    }
}

/**
 * Fabric `suit:module` entrypoint for `:suit-exosuit` (`ADR-017`).
 */
class ExosuitModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = ExosuitModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.FEATURE
    override val requiredModules: List<String> = ExosuitModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = ExosuitModule.MIGRATION_SPEC

    override fun onRegisterContent(context: SuitModuleContext) {
        SuitItems.register()
    }

    override fun onInitialize(context: SuitModuleContext) {
        registerExosuitCrossModuleBridges(context.capabilities)
        DynamicParameterRegistry.registerCustomStringValidator("suit.starter_core.part_id") { rawValue ->
            val trimmed = rawValue.trim()
            if (trimmed.isEmpty() || SuitPartRegistry.findCore(trimmed) == null) {
                val validIds = SuitPartRegistry.activePartsBySlot(SuitPartSlot.CORE).joinToString(", ") { it.partId }
                throw IllegalArgumentException(
                    "등록되지 않은 활성 슈트 코어 ID입니다: '$rawValue' (가능한 코어: $validIds)"
                )
            }
        }
        context.capabilities.registerCapability<prd.minecraft.suit.core.persistence.StarterSupplyProviderPort>(
            object : prd.minecraft.suit.core.persistence.StarterSupplyProviderPort {
                override fun listOffers(): List<prd.minecraft.suit.core.persistence.StarterSupplyOffer> {
                    val offers = ArrayList<prd.minecraft.suit.core.persistence.StarterSupplyOffer>()
                    fun addPartOffer(
                        id: String,
                        partId: String,
                        price: Long,
                        icon: () -> net.minecraft.world.item.Item,
                        overrideDesc: String? = null
                    ) {
                        val def = SuitPartRegistry.findPart(partId) ?: return
                        if (def.slot == SuitPartSlot.CORE) return
                        offers += prd.minecraft.suit.core.persistence.StarterSupplyOffer(
                            id = id,
                            category = "슈트·조립",
                            displayName = def.displayName,
                            description = overrideDesc ?: def.summary,
                            priceCoins = price,
                            icon = icon,
                            createStack = { SuitPartItem.createPartStack(def, 1) }
                        )
                    }
                    addPartOffer("suit_armor_stf", SuitPartCatalog.ARMOR_STF_NANOMESH_ID, 400L, { net.minecraft.world.item.Items.CHAINMAIL_CHESTPLATE })
                    addPartOffer("suit_prop_reaper", SuitPartCatalog.PROP_REAPER_IMPULSE_ID, 400L, { net.minecraft.world.item.Items.FIREWORK_ROCKET })
                    addPartOffer("suit_frame_std", SuitPartCatalog.FRAME_STANDARD_ID, 300L, { net.minecraft.world.item.Items.PISTON })
                    addPartOffer("suit_muzzle_rotary", SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID, 500L, { net.minecraft.world.item.Items.DISPENSER })
                    addPartOffer("suit_muzzle_mining", "muzzle_mining_laser", 600L, { net.minecraft.world.item.Items.GOLDEN_PICKAXE })
                    offers += prd.minecraft.suit.core.persistence.StarterSupplyOffer(
                        id = "suit_armory_station",
                        category = "설비·보관",
                        displayName = "무기고 조립대 (Armory Station)",
                        description = "거점에 설치해 슈트를 조립·튜닝하는 작업 설비",
                        priceCoins = 500L,
                        icon = { SuitItems.armoryItemOrTestFallback() },
                        createStack = { net.minecraft.world.item.ItemStack(SuitItems.armoryItemOrTestFallback(), 1) }
                    )
                    return offers
                }
            }
        )
        // Capability hook into suit-zone for graceful disarm on SUIT_COMBAT_MODE=DENY / SUIT_FLIGHT=DENY
        context.capabilities.registerCapability<ZoneSuitEnforcementHook>(object : ZoneSuitEnforcementHook {
            override fun isInCombatMode(playerUuid: UUID): Boolean =
                SuitCombatModeController.isInCombatMode(playerUuid)

            override fun exitCombatMode(player: ServerPlayer, notify: Boolean) {
                SuitCombatModeController.exitCombatMode(player, notify = notify)
            }

            override fun isWearingActiveSuit(playerUuid: UUID): Boolean =
                SuitFlightController.isWearingActiveSuit(playerUuid)
        })

        // Exit virtual combat hotbar cleanly whenever ANY module opens an sgui screen (INV-COMBAT-HUD-SAFE)
        context.events.subscribeSync<GuiBeforeOpenEvent> { ev ->
            if (SuitCombatModeController.isInCombatMode(ev.player.uuid)) {
                SuitCombatModeController.exitCombatMode(ev.player, notify = false)
            }
        }

        // Register unified stale DELIVERING auditors/resolvers for suits and armory_deliveries (INV-CNC-005)
        context.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "exosuit-delivery"

            override suspend fun findStaleDeliveries(
                handle: DatabaseHandle,
                staleThresholdMinutes: Long
            ): List<StaleDeliveryEntry> = SuitService(handle)
                .findStaleSuitDeliveries(staleThresholdMinutes)
                .map { StaleDeliveryEntry(domainName, ExosuitModule.formatStaleSuitSummary(it)) }

            override suspend fun resolveStale(
                handle: DatabaseHandle,
                recordId: String,
                action: StaleResolutionAction,
                actorUuid: UUID?,
                reason: String,
                minAgeMinutes: Long
            ): StaleResolutionOutcome {
                val id = runCatching { UUID.fromString(recordId) }.getOrNull()
                    ?: return StaleResolutionOutcome(false, "잘못된 슈트 UUID입니다: $recordId")
                val ok = SuitService(handle).resolveStaleSuitDelivery(id, action, minAgeMinutes, actorUuid)
                return if (ok) StaleResolutionOutcome(true, "슈트 지급 $id -> ${action.name} 처리 완료")
                else StaleResolutionOutcome(false, "조건(DELIVERING + 최소 경과 ${minAgeMinutes}분)을 만족하는 슈트 $id 가 없습니다.")
            }
        })

        context.capabilities.registerCapability<StaleDeliveryAuditor>(object : StaleDeliveryAuditor {
            override val domainName: String = "armory-delivery"

            override suspend fun findStaleDeliveries(
                handle: DatabaseHandle,
                staleThresholdMinutes: Long
            ): List<StaleDeliveryEntry> = SuitArmoryService(handle)
                .findStaleArmoryDeliveries(staleThresholdMinutes)
                .map { StaleDeliveryEntry(domainName, ExosuitModule.formatStaleArmorySummary(it)) }

            override suspend fun resolveStale(
                handle: DatabaseHandle,
                recordId: String,
                action: StaleResolutionAction,
                actorUuid: UUID?,
                reason: String,
                minAgeMinutes: Long
            ): StaleResolutionOutcome {
                val id = runCatching { UUID.fromString(recordId) }.getOrNull()
                    ?: return StaleResolutionOutcome(false, "잘못된 아머리 지급 UUID입니다: $recordId")
                val ok = SuitArmoryService(handle).resolveStaleArmoryDelivery(id, action, minAgeMinutes)
                return if (ok) StaleResolutionOutcome(true, "아머리 지급 $id -> ${action.name} 처리 완료")
                else StaleResolutionOutcome(false, "조건(DELIVERING + 최소 경과 ${minAgeMinutes}분)을 만족하는 아머리 지급 $id 가 없습니다.")
            }
        })

        SuitDeathListener.register()
        SuitArmoryGui.register()
        SuitDefenseMitigation.register()
        SuitFlightController.register()

        prd.minecraft.suit.combat.CombatRuntime.exosuitArmorProvider = object : prd.minecraft.suit.combat.ExosuitArmorProvider {
            override fun resolveArmorProfile(player: ServerPlayer): prd.minecraft.suit.combat.SuitArmorProfile {
                val loadout = SuitDefenseMitigation.resolveAuthorizedLoadout(player)
                    ?: return prd.minecraft.suit.combat.SuitArmorProfile.NONE
                val ballistic = loadout.ballisticMitigation.coerceIn(0.0, SuitAssemblyPolicy.MAX_BALLISTIC_MITIGATION)
                val explosion = loadout.explosionMitigation.coerceIn(0.0, SuitAssemblyPolicy.MAX_EXPLOSION_MITIGATION)
                // Derive physical armor plate thickness & ricochet angle monotonically from baked ballisticMitigation
                val baseThickness = (ballistic * 1.4).coerceIn(0.0, 1.4)
                val ricochetAngle = if (baseThickness >= 0.25) 70.0 else 90.0
                return prd.minecraft.suit.combat.SuitArmorProfile(
                    ballisticMitigation = ballistic,
                    explosionMitigation = explosion,
                    baseThickness = baseThickness,
                    ricochetAngleDeg = ricochetAngle,
                    normalMode = prd.minecraft.suit.combat.NormalMode.YAW_4_FACE,
                    isExosuitOrArmored = baseThickness > 0.0
                )
            }

            override fun isWearingAuthorizedExosuit(player: ServerPlayer): Boolean =
                SuitDefenseMitigation.resolveAuthorizedLoadout(player) != null

            override fun isInCombatMode(player: ServerPlayer): Boolean =
                SuitCombatModeController.isInCombatMode(player.uuid)

            override fun recoilReductionFor(player: ServerPlayer): Double =
                SuitDefenseMitigation.resolveAuthorizedLoadout(player)
                    ?.recoilReduction
                    ?.coerceIn(0.0, SuitAssemblyPolicy.MAX_RECOIL_REDUCTION)
                    ?: 0.0

            override fun addBluntHeat(player: ServerPlayer, heatDelta: Double) {
                if (!heatDelta.isFinite() || heatDelta <= 0.0) return
                val chest = player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.CHEST)
                val carrier = SuitFlightController.getCachedWornCarrier(player, chest) ?: return
                val nowMs = System.currentTimeMillis()
                val advanced = ImpulseThrusterPhysics.advanceState(carrier.runtimeState, nowMs, carrier.bakedSpec)
                val nextHeat = (advanced.heat + heatDelta).coerceAtMost(carrier.bakedSpec.maxHeat)
                val nextState = advanced.copy(
                    heat = nextHeat,
                    lastUpdatedMs = nowMs,
                    overheated = advanced.overheated || nextHeat >= carrier.bakedSpec.maxHeat - 1e-6
                )
                SuitCarrierCodec.updateRuntimeState(chest, nextState)
                SuitFlightController.notifyCarrierRuntimeUpdated(player, chest, nextState)
            }
        }
    }

    override fun onRegisterCommands(
        dispatcher: CommandDispatcher<CommandSourceStack>,
        context: SuitModuleContext
    ) {
        SuitCommand.register(dispatcher)
    }

    override suspend fun onPreloadDatabase(handle: DatabaseHandle, prodMode: Boolean) {
        runCatching { SuitBlueprintRegistry.loadFromDatabase(handle) }
            .onFailure { ex ->
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                prd.minecraft.suit.core.SuitCoreRuntime.logger.error("Failed to preload suit_blueprints from PostgreSQL", ex)
            }
        runCatching { SuitPartRegistry.loadFromDatabaseOrFallback(handle) }
            .onFailure { ex ->
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                prd.minecraft.suit.core.SuitCoreRuntime.logger.error("Failed to preload suit_part_definitions from PostgreSQL", ex)
            }
    }

    override fun onServerStoppingBeforeDrain(server: MinecraftServer, context: SuitModuleContext) {
        // C-5 / BUG-09: Flush open Armory GUI escrows and worn Suit carriers BEFORE playerList.saveAll() and DB/ioScope shutdown.
        SuitArmoryGui.flushAllOpenGuisOnShutdown()
        SuitFlightController.onServerStoppingBeforeDrain(server)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        prd.minecraft.suit.combat.CombatRuntime.exosuitArmorProvider = null
        SuitFlightController.onServerStoppingAfterDrain()
        SuitCommand.clearInFlightForShutdown()
        StarterCoreTerminalRuntime.clearInFlightForShutdown()
        SuitArmoryGui.clearCommittingSessionsForShutdown()
    }
}

val SystemParameterSnapshot.maxThrustDensityCap: Double
    get() = doubleOr("physics.impulse.max_thrust_density_cap", 1.5).takeIf { it > 0.0 } ?: 1.5

val SystemParameterSnapshot.minVerticalBoostOffset: Double
    get() = doubleOr("physics.impulse.min_vertical_boost_offset", 0.35).coerceAtLeast(0.0)

val SystemParameterSnapshot.sneakJumpCooldownMs: Long
    get() = longOr("physics.flight.sneak_cooldown_ms", 600L).coerceAtLeast(1L)

val SystemParameterSnapshot.hudIntervalTicks: Int
    get() = intOr("physics.flight.hud_interval_ticks", 10).coerceAtLeast(1)

val SystemParameterSnapshot.armoryDefaultTuningFeeCoins: Long
    get() = longOr("suit.armory.default_tuning_fee_coins", 500L).coerceAtLeast(0L)

val SystemParameterSnapshot.armoryRequireZone: Boolean
    get() = booleanOr("suit.armory.require_zone", false)

val SystemParameterSnapshot.deathPartDropRate: Double
    get() = doubleOr("suit.death.part_drop_rate", 1.0).coerceIn(0.0, 1.0)

val SystemParameterSnapshot.legacyDirectBuyEnabled: Boolean
    get() = booleanOr("suit.legacy_direct_buy_enabled", false)

val SystemParameterSnapshot.starterCorePartId: String
    get() = stringOr("suit.starter_core.part_id", SuitPartCatalog.CORE_STANDARD_MK1_ID)
        .trim()
        .ifEmpty { SuitPartCatalog.CORE_STANDARD_MK1_ID }

val SystemParameterSnapshot.starterCoreRequiredResearchNode: String
    get() = stringOr("suit.starter_core.required_research_node", "NONE")
        .trim()
        .ifEmpty { "NONE" }

val SystemParameterSnapshot.starterCoreDefaultGrants: Int
    get() = intOr("suit.starter_core.default_grants", 1).coerceIn(0, 10)
