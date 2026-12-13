package prd.minecraft.suit.exosuit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.HolderLookup
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents
import net.minecraft.world.item.enchantment.EnchantmentHelper
import net.minecraft.world.level.gamerules.GameRules
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import java.util.UUID
import kotlin.random.Random

/**
 * Enforces Exosuit Core Permadeath + 1-time 4-piece Armor & Recoverable Part Salvage Drop
 * ONLY upon irrevocable confirmed pilot death (`INV-DEATH-LOOT-ONCE`, `INV-CIPHER-KEY`, `REQ-3A1-009`):
 *
 * - Triggered from `ServerPlayerDeathMixin` (`ServerPlayer.die` `HEAD`), AFTER `ALLOW_DEATH`
 *   cancellation gates and totem checks, and BEFORE `dropAllDeathLoot` spawns vanilla drops.
 * - Immediately settles any open [SuitArmoryGui] workbench (`C-6`, `INV-PART-CONSERVATION`) and exits
 *   Combat Mode (`INV-COMBAT-HUD-SAFE`).
 * - Enforces `INV-CIPHER-KEY` (`C-1`, `M-4a`): an unauthorized thief wearing someone else's encrypted
 *   suit CANNOT bypass the cipher lock via suicide — the core is NOT destroyed and embedded armor/parts
 *   are NOT extracted; however, an authorized pilot who drops their key right before dying still triggers
 *   permadeath because [wasAuthorizedWhileWorn] tracks prior authorization during the current wear session.
 * - Marks `CUSTOM_DATA["suit"].destroyed = true` and clears `EquipmentSlot.CHEST` before vanilla
 *   loot drops so the core carrier is NEVER dropped or duplicated.
 * - Enforces DB-confirmed 1-time salvage (`C-4`, `INV-DEATH-LOOT-ONCE`): spawns embedded 4-piece armor
 *   (excluding Curse of Vanishing pieces on ground drop, `M-3b`) and `RECOVERABLE` functional parts at the
 *   death site ONLY after PostgreSQL confirms `ACTIVE -> DESTROYED` (`destroySuitOnDeath == true`).
 *   When `keepInventory` is enabled, the server is shutting down, or the death chunk is no longer loaded,
 *   confirmed salvage is persisted into PostgreSQL `armory_deliveries` (`DETACHED_SALVAGE`) for safe
 *   `/suit claim` recovery.
 */
data class DeathSalvagePlan(
    val armorSnbts: Map<EquipmentSlot, String>,
    val recoverableParts: List<SuitPartDefinition>
)

object SuitDeathListener {
    const val DEFAULT_DB_RETRY_ATTEMPTS: Int = 4
    const val DEFAULT_DB_RETRY_BASE_DELAY_MS: Long = 100L

    fun register() {
        SuitCoreRuntime.logger.info("Confirmed-death Permadeath & Salvage Loot listener active (hooked at ServerPlayer.die HEAD)")
    }

    /**
     * Pure deterministic cipher-authorization gate (`INV-CIPHER-KEY`, C-1, M-4a).
     * Returns false when an encrypted suit is worn without a matching physical `CipherKeyItem`
     * and the wearer was never authorized during this wear session, preventing unauthorized thieves
     * from suiciding to strip embedded armor/parts while also preventing authorized pilots from
     * dropping their key mid-combat to evade permadeath.
     */
    fun shouldProcessDeathPermadeath(
        carrier: SuitCarrierData?,
        heldKeyUuids: Set<UUID>,
        wasAuthorizedWhileWorn: Boolean = false
    ): Boolean {
        if (carrier == null || carrier.destroyed) return false
        if (wasAuthorizedWhileWorn) return true
        return CipherKeyAuthorization.canOperateSuit(carrier.cipher, heldKeyUuids)
    }

    /**
     * Pure deterministic salvage drop plan (operable without booted ItemStack components).
     * - Always includes all 4-piece real armor pieces from `armorSnapshot`.
     * - Includes each installed functional part with `detachPolicy == RECOVERABLE` according to [partDropRate].
     * - NEVER includes the Core (`suit_core` / `exosuit_carrier`) or `DESTROY_ON_REMOVE` parts.
     */
    fun computeSalvagePlan(
        carrier: SuitCarrierData,
        partDropRate: Double = 1.0,
        random: Random = Random.Default
    ): DeathSalvagePlan {
        val armorMap = buildMap {
            carrier.armorSnapshot?.let { snap ->
                snap.headSnbt?.let { put(EquipmentSlot.HEAD, it) }
                snap.chestSnbt?.let { put(EquipmentSlot.CHEST, it) }
                snap.legsSnbt?.let { put(EquipmentSlot.LEGS, it) }
                snap.feetSnbt?.let { put(EquipmentSlot.FEET, it) }
            }
        }
        val clampedRate = partDropRate.coerceIn(0.0, 1.0)
        val parts = buildList {
            val loadout = carrier.loadout
            if (loadout != null && clampedRate > 0.0) {
                for (part in loadout.installedFunctionalParts()) {
                    if (part.detachPolicy != PartDetachPolicy.RECOVERABLE) continue
                    if (clampedRate >= 1.0 || random.nextDouble() < clampedRate) {
                        add(part)
                    }
                }
            }
        }
        return DeathSalvagePlan(armorSnbts = armorMap, recoverableParts = parts)
    }

    fun filterVanishingArmor(
        plan: DeathSalvagePlan,
        lookup: HolderLookup.Provider?
    ): Pair<DeathSalvagePlan, Int> {
        if (plan.armorSnbts.isEmpty()) return plan to 0
        var vanishedCount = 0
        val kept = LinkedHashMap<EquipmentSlot, String>(plan.armorSnbts.size)
        for ((slot, snbt) in plan.armorSnbts) {
            val decoded = SuitArmorSnapshot.decodeStack(snbt, lookup)
            if (!decoded.isEmpty && EnchantmentHelper.has(decoded, EnchantmentEffectComponents.PREVENT_EQUIPMENT_DROP)) {
                vanishedCount++
                continue
            }
            kept[slot] = snbt
        }
        if (vanishedCount == 0) return plan to 0
        return plan.copy(armorSnbts = kept) to vanishedCount
    }

    /**
     * Converts [DeathSalvagePlan] into live Minecraft [ItemStack] drops on the server thread.
     */
    fun materializeSalvagePlan(
        plan: DeathSalvagePlan,
        lookup: HolderLookup.Provider? = null
    ): List<ItemStack> {
        val drops = mutableListOf<ItemStack>()
        plan.armorSnbts.values.forEach { snbt ->
            val stack = SuitArmorSnapshot.decodeStack(snbt, lookup)
            if (!stack.isEmpty) drops += stack
        }
        plan.recoverableParts.forEach { part ->
            drops += SuitPartItem.createPartStack(part, 1)
        }
        return drops
    }

    /**
     * Converts [computeSalvagePlan] into live Minecraft [ItemStack] drops on the server thread.
     */
    fun computeSalvageDrops(
        carrier: SuitCarrierData,
        partDropRate: Double = 1.0,
        lookup: HolderLookup.Provider? = null,
        random: Random = Random.Default
    ): List<ItemStack> = materializeSalvagePlan(computeSalvagePlan(carrier, partDropRate, random), lookup)

    private fun buildSalvageDeliveryEntries(plan: DeathSalvagePlan): List<ArmoryDeliveryItemEntry> = buildList {
        plan.armorSnbts.forEach { (slot, snbt) ->
            add(ArmoryDeliveryItemEntry.RawItemSnbt(snbt, "사망 회수 갑옷(${slot.name})"))
        }
        plan.recoverableParts.forEach { part ->
            add(ArmoryDeliveryItemEntry.PhysicalPart(part, 1))
        }
    }

    private suspend fun <T> retryIoOp(
        maxAttempts: Int,
        baseDelayMs: Long,
        operationLabel: String,
        block: suspend () -> T
    ): T {
        val attempts = maxAttempts.coerceAtLeast(1)
        var lastError: Exception? = null
        for (attempt in 1..attempts) {
            try {
                return block()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                lastError = ex
                if (attempt < attempts) {
                    val backoffMs = baseDelayMs.coerceAtLeast(0L) * (1L shl (attempt - 1).coerceAtMost(4))
                    SuitCoreRuntime.logger.warn(
                        "Transient failure during {} (attempt {}/{}); retrying in {}ms",
                        operationLabel, attempt, attempts, backoffMs, ex
                    )
                    if (backoffMs > 0L) delay(backoffMs)
                }
            }
        }
        throw lastError ?: IllegalStateException("$operationLabel failed without exception")
    }

    private suspend fun persistSalvageToArmoryDeliveries(
        suitUuid: UUID,
        playerUuid: UUID,
        destroyedDisplayName: String,
        cause: String,
        confirmedPlan: DeathSalvagePlan,
        reason: String,
        server: MinecraftServer
    ) {
        val entries = buildSalvageDeliveryEntries(confirmedPlan)
        if (entries.isNotEmpty()) {
            val salvageIdempotencyKey = UUID.nameUUIDFromBytes("death-salvage:$suitUuid".toByteArray(Charsets.UTF_8))
            retryIoOp(
                maxAttempts = DEFAULT_DB_RETRY_ATTEMPTS,
                baseDelayMs = DEFAULT_DB_RETRY_BASE_DELAY_MS,
                operationLabel = "persistSalvage(suitUuid=$suitUuid)"
            ) {
                val handle = DatabaseManager.handleOrNull()
                    ?: throw IllegalStateException("Database handle unavailable for salvage persistence")
                SuitArmoryService(handle).createRollbackEscrowDelivery(
                    ownerUuid = playerUuid,
                    payload = ArmoryDeliveryPayload(entries),
                    suitUuid = suitUuid,
                    packageType = ArmoryDeliveryPackageType.DETACHED_SALVAGE,
                    idempotencyKey = salvageIdempotencyKey
                )
            }
        }
        SuitCoreRuntime.logger.info(
            "Suit permadeath confirmed & salvage persisted to armory_deliveries (reason={}): suitUuid={}, owner={}, cause={}, entries={}",
            reason, suitUuid, playerUuid, cause, entries.size
        )
        if (!SuitCoreRuntime.isShuttingDown) {
            server.execute {
                server.playerList.getPlayer(playerUuid)?.sendSystemMessage(
                    Component.literal(
                        "[Suit] 치명적 손상! 장착 중이던 $destroyedDisplayName 코어가 영구 파괴되었으며, 갑옷·회수 부품 ${entries.size}개가 /suit claim 보관함으로 보존되었습니다."
                    ).withStyle(ChatFormatting.YELLOW)
                )
            }
        }
    }

    /**
     * Testable DB-confirmed permadeath salvage coordinator (`C-4`, `BUG-04`, `INV-DEATH-LOOT-ONCE`, `INV-THR-001 ~ 002`).
     * Executes [destroyInDb] asynchronously on [scope] with bounded exponential-backoff retry for transient
     * DB/pool errors and invokes [onConfirmedSalvage] ONLY when PostgreSQL confirms `ACTIVE -> DESTROYED == true`.
     * Duplicate/already-destroyed suits and exhausted DB errors NEVER spawn salvage drops.
     */
    fun launchDbConfirmedSalvage(
        suitUuid: UUID,
        playerUuid: UUID,
        cause: String,
        salvagePlan: DeathSalvagePlan,
        scope: CoroutineScope = SuitCoreRuntime.ioScope,
        destroyInDb: suspend () -> Boolean,
        executeOnServer: (() -> Unit) -> Unit,
        onConfirmedSalvage: (DeathSalvagePlan) -> Unit,
        onDuplicateBlocked: () -> Unit = {},
        onDbFailure: (Exception) -> Unit = {},
        onConfirmedOnIo: (suspend (DeathSalvagePlan) -> Boolean)? = null,
        maxDbAttempts: Int = DEFAULT_DB_RETRY_ATTEMPTS,
        retryBaseDelayMs: Long = DEFAULT_DB_RETRY_BASE_DELAY_MS
    ): Job = scope.launch {
        val transitioned = try {
            retryIoOp(
                maxAttempts = maxDbAttempts,
                baseDelayMs = retryBaseDelayMs,
                operationLabel = "destroySuitOnDeath(suitUuid=$suitUuid)"
            ) {
                destroyInDb()
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error(
                "CRITICAL: Failed DB permadeath transition after {} attempt(s) for suitUuid={}, owner={}, cause={}; salvage withheld to prevent dupe laundering (armorSlots={}, recoverableParts={})",
                maxDbAttempts.coerceAtLeast(1),
                suitUuid,
                playerUuid,
                cause,
                salvagePlan.armorSnbts.keys.joinToString(","),
                salvagePlan.recoverableParts.joinToString(",") { it.partId },
                ex
            )
            onDbFailure(ex)
            return@launch
        }

        if (!transitioned) {
            SuitCoreRuntime.logger.warn(
                "Blocked duplicate/non-ACTIVE death salvage for suitUuid={}, owner={}, cause={} (DB already DESTROYED or missing)",
                suitUuid, playerUuid, cause
            )
            onDuplicateBlocked()
            return@launch
        }

        if (onConfirmedOnIo != null) {
            val proceedToServer = try {
                onConfirmedOnIo(salvagePlan)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: Failed IO salvage persistence for confirmed death suitUuid={}, owner={}",
                    suitUuid, playerUuid, ex
                )
                false
            }
            if (!proceedToServer) {
                return@launch
            }
        }

        executeOnServer {
            onConfirmedSalvage(salvagePlan)
        }
    }

    @JvmStatic
    fun onConfirmedPlayerDeath(entity: ServerPlayer, damageSource: DamageSource) {
        // 0. Settle any open Armory Workbench BEFORE vanilla dropAllDeathLoot & sgui$onDeath (C-6)
        SuitArmoryGui.onPlayerConfirmedDeath(entity)

        // Restore real hotbar immediately if player died while in Combat Mode (INV-COMBAT-HUD-SAFE)
        SuitCombatModeController.exitCombatMode(entity, notify = false)

        // L-4: Clear stale PvP combat tag on confirmed death so respawning players are not combat-locked
        SuitFlightController.clearCombatTagOnDeath(entity.uuid)

        // Spectator deaths should never process exosuit permadeath salvage
        if (entity.isSpectator) return

        val chestStack = entity.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = if (ExosuitCarrierItem.isActiveSuitStack(chestStack)) {
            SuitCarrierCodec.readActiveFromStack(chestStack)
        } else {
            null
        } ?: return

        // INV-CIPHER-KEY (C-1 / M-4a): unauthorized wearer of an encrypted suit cannot suicide to strip parts
        // or destroy the original owner's core, while an authorized pilot who drops their key right before
        // dying is still held to permadeath via `wasAuthorizedWhileWorn`.
        val heldKeys = if (carrier.cipher.isEncrypted) CipherKeyAuthorization.collectHeldKeyUuids(entity) else emptySet()
        val wasAuthorizedWhileWorn = SuitFlightController.wasAuthorizedWhileWorn(entity.uuid, carrier.identity.suitUuid) ||
            (carrier.authorizedWearerUuid == entity.uuid)
        if (!shouldProcessDeathPermadeath(carrier, heldKeys, wasAuthorizedWhileWorn)) {
            SuitFlightController.clearPlayerTriggerState(entity.uuid)
            SuitWeaponController.clearPlayerState(entity.uuid)
            SuitCoreRuntime.logger.info(
                "Skipped permadeath core destruction/salvage for unauthorized encrypted suit wearer: suitUuid={}, wearer={}",
                carrier.identity.suitUuid, entity.uuid
            )
            return
        }

        val suitUuid = carrier.identity.suitUuid
        val destroyedDisplayName = carrier.identity.displayName
        val playerUuid = entity.uuid
        val cause = damageSource.msgId
        val deathLevel = entity.level()
        val deathPos = entity.position()
        val deathBlockPos = BlockPos.containing(deathPos)
        val server = deathLevel.server
        val keepInventory = deathLevel.gameRules.get(GameRules.KEEP_INVENTORY)

        // 1. Mark destroyed and clear slot BEFORE vanilla dropAllDeathLoot runs (zero double-drop)
        SuitCarrierCodec.markDestroyed(chestStack)
        entity.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY)
        entity.inventory.setChanged()
        SuitFlightController.onSuitUnequipped(entity)
        SuitWeaponController.clearPlayerState(playerUuid)

        // 2. Capture deterministic salvage plan on server thread before async DB confirmation (C-4)
        val dropRate = DynamicParameterRegistry.snapshot().deathPartDropRate
        val rawSalvagePlan = computeSalvagePlan(carrier = carrier, partDropRate = dropRate)
        val (salvagePlan, preVanishedCount) = if (!keepInventory) {
            filterVanishingArmor(rawSalvagePlan, deathLevel.registryAccess())
        } else {
            rawSalvagePlan to 0
        }

        launchDbConfirmedSalvage(
            suitUuid = suitUuid,
            playerUuid = playerUuid,
            cause = cause,
            salvagePlan = salvagePlan,
            scope = SuitCoreRuntime.ioScope,
            destroyInDb = {
                val handle = DatabaseManager.handleOrNull()
                    ?: throw IllegalStateException("Database unavailable during confirmed suit death")
                SuitService(handle).destroySuitOnDeath(suitUuid, playerUuid, cause)
            },
            executeOnServer = { task -> server.execute(task) },
            onConfirmedOnIo = { confirmedPlan ->
                if (!keepInventory && !SuitCoreRuntime.isShuttingDown) {
                    true
                } else {
                    persistSalvageToArmoryDeliveries(
                        suitUuid = suitUuid,
                        playerUuid = playerUuid,
                        destroyedDisplayName = destroyedDisplayName,
                        cause = cause,
                        confirmedPlan = confirmedPlan,
                        reason = if (keepInventory) "keepInventory" else "shuttingDown",
                        server = server
                    )
                    false
                }
            },
            onConfirmedSalvage = { confirmedPlan ->
                // BUG-04: Re-check shutdown & loaded chunk on server thread before spawning world ItemEntities.
                // If shutdown started or the death chunk unloaded in the async gap, persist to armory_deliveries instead.
                if (SuitCoreRuntime.isShuttingDown || !deathLevel.isLoaded(deathBlockPos)) {
                    val reason = if (SuitCoreRuntime.isShuttingDown) "shutdownRace" else "chunkUnloaded"
                    SuitCoreRuntime.ioScope.launch {
                        try {
                            persistSalvageToArmoryDeliveries(
                                suitUuid = suitUuid,
                                playerUuid = playerUuid,
                                destroyedDisplayName = destroyedDisplayName,
                                cause = cause,
                                confirmedPlan = confirmedPlan,
                                reason = reason,
                                server = server
                            )
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.error(
                                "CRITICAL: Failed fallback salvage persistence (reason={}) for suitUuid={}, owner={}",
                                reason, suitUuid, playerUuid, ex
                            )
                        }
                    }
                    return@launchDbConfirmedSalvage
                }

                val drops = materializeSalvagePlan(confirmedPlan, deathLevel.registryAccess())
                var droppedSalvageCount = 0
                var vanishedCount = 0
                for (dropStack in drops) {
                    if (dropStack.isEmpty) continue
                    // M-3b: Honor Curse of Vanishing (PREVENT_EQUIPMENT_DROP) on embedded armor death drops.
                    if (EnchantmentHelper.has(dropStack, EnchantmentEffectComponents.PREVENT_EQUIPMENT_DROP)) {
                        vanishedCount++
                        continue
                    }
                    val itemEntity = ItemEntity(deathLevel, deathPos.x, deathPos.y + 0.5, deathPos.z, dropStack)
                    itemEntity.setDefaultPickUpDelay()
                    deathLevel.addFreshEntity(itemEntity)
                    droppedSalvageCount++
                }
                val totalVanishedCount = preVanishedCount + vanishedCount
                SuitCoreRuntime.logger.info(
                    "Suit permadeath confirmed & salvage spawned: suitUuid={}, owner={}, cause={}, salvageDropped={}, vanished={}",
                    suitUuid, playerUuid, cause, droppedSalvageCount, totalVanishedCount
                )
                server.playerList.getPlayer(playerUuid)?.sendSystemMessage(
                    Component.literal(
                        "[Suit] 치명적 손상! 장착 중이던 $destroyedDisplayName 코어가 영구 파괴되었으며, 갑옷·회수 부품 ${droppedSalvageCount}개가 사망 지점에 드롭되었습니다."
                    ).withStyle(ChatFormatting.RED)
                )
            }
        )
    }
}
