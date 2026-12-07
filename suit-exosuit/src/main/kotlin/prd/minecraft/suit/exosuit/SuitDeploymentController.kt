package prd.minecraft.suit.exosuit

import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import java.util.UUID

enum class DeploymentRejection {
    REQUIRES_ARMORY_STATION,
    CIPHER_KEY_REQUIRED,
    SAFEZONE_CAPTURE_BLOCKED,
    SAFEZONE_OWNER_REQUIRED,
    SUIT_DESTROYED,
    NANO_FAILED,
    INVALID_MODE,
    SUMMON_ALREADY_ACTIVE,
    SUMMON_NOT_ACTIVE,
    SUMMON_ALREADY_COMPLETED
}

data class DeploymentDecision(
    val allowed: Boolean,
    val rejection: DeploymentRejection? = null,
    val message: String = ""
)

enum class RemoteSummonPhase {
    IDLE,
    SUMMONING,
    EQUIPPED,
    ABORTED
}

/**
 * Deterministic 4-piece Mk.42 remote summon state machine (`REQ-3A2-005`).
 * Visual Display/ArmorStand flight interpolation is deferred to post-discharge client polish (`ADR-020`),
 * while state transitions and safe rollback on disconnect/death/timeout/zone-deny are 100% deterministic.
 */
data class RemoteSummonState(
    val suitUuid: UUID,
    val pilotUuid: UUID,
    val phase: RemoteSummonPhase = RemoteSummonPhase.IDLE,
    val arrivedMask: Int = 0, // bit 0=HEAD, 1=CHEST, 2=LEGS, 3=FEET
    val startedAtMs: Long = 0L,
    val timeoutMs: Long = DEFAULT_SUMMON_TIMEOUT_MS
) {
    val arrivedCount: Int
        get() = Integer.bitCount(arrivedMask and ALL_PARTS_MASK)

    val allArrived: Boolean
        get() = (arrivedMask and ALL_PARTS_MASK) == ALL_PARTS_MASK

    companion object {
        const val ALL_PARTS_MASK: Int = 0b1111
        const val DEFAULT_SUMMON_TIMEOUT_MS: Long = 8_000L

        fun bitFor(piece: NanoArmorPiece): Int = 1 shl piece.ordinal
    }
}

data class RemoteSummonTransition(
    val allowed: Boolean,
    val nextState: RemoteSummonState,
    val returnedCarrierToInventory: Boolean = false,
    val rejection: DeploymentRejection? = null
)

/**
 * Pure deterministic 4-mode deployment state machine & authorization rules (`REQ-3A2-002 ~ 005`,
 * `INV-CIPHER-KEY`, `INV-PART-CONSERVATION`, `AUD-32`).
 */
object SuitDeploymentController {

    /**
     * Checks whether a player can equip or unequip a suit in the given context.
     * - Destroyed carriers are always rejected (`INV-DEATH-LOOT-ONCE`).
     * - `ARMORY_GANTRY` blocks outdoor equip/unequip (`REQ-3A2-004`).
     * - Encrypted suits strictly require a matching physical cipher key (`INV-CIPHER-KEY`).
     */
    fun evaluateEquipOrUnequip(
        carrier: SuitCarrierData,
        actorUuid: UUID,
        inArmoryStation: Boolean,
        heldCipherKeyUuids: Set<UUID>
    ): DeploymentDecision {
        if (carrier.destroyed) {
            return DeploymentDecision(
                allowed = false,
                rejection = DeploymentRejection.SUIT_DESTROYED,
                message = "파괴된 슈트는 착용하거나 배치할 수 없습니다 (INV-DEATH-LOOT-ONCE)."
            )
        }
        if (carrier.deploymentMode == SuitDeploymentMode.ARMORY_GANTRY && !inArmoryStation) {
            return DeploymentDecision(
                allowed = false,
                rejection = DeploymentRejection.REQUIRES_ARMORY_STATION,
                message = "ARMORY_GANTRY 슈트는 무기고 설비 블록에서만 착탈할 수 있습니다."
            )
        }
        val cipherAuthorized = isCipherAuthorized(carrier.cipher, heldCipherKeyUuids)
        if (!cipherAuthorized) {
            return DeploymentDecision(
                allowed = false,
                rejection = DeploymentRejection.CIPHER_KEY_REQUIRED,
                message = "암호화된 슈트입니다. 일치하는 물리 암호화 키가 필요합니다 (INV-CIPHER-KEY)."
            )
        }
        return DeploymentDecision(allowed = true)
    }

    /**
     * Checks whether [player] is standing within 4 blocks of an [ArmoryStationBlock] (`REQ-3A2-004`).
     */
    fun isNearArmoryStation(player: ServerPlayer): Boolean {
        val level = player.level()
        val origin = player.blockPosition()
        val mutable = BlockPos.MutableBlockPos()
        for (dx in -4..4) {
            for (dy in -3..3) {
                for (dz in -4..4) {
                    mutable.set(origin.x + dx, origin.y + dy, origin.z + dz)
                    if (!level.isLoaded(mutable)) continue
                    if (level.getBlockState(mutable).block is ArmoryStationBlock) {
                        return true
                    }
                }
            }
        }
        return false
    }

    internal inline fun resolveNearArmoryStationForMode(
        mode: SuitDeploymentMode,
        probeNearArmory: () -> Boolean
    ): Boolean = mode == SuitDeploymentMode.ARMORY_GANTRY && probeNearArmory()

    /**
     * Server-side enforcement helper wiring [evaluateEquipOrUnequip] into Mixins and Combat Mode Slot-9.
     */
    fun checkEquipOrUnequipForPlayer(
        player: ServerPlayer,
        carrier: SuitCarrierData,
        notify: Boolean = true
    ): Boolean {
        val decision = evaluateEquipOrUnequip(
            carrier = carrier,
            actorUuid = player.uuid,
            inArmoryStation = resolveNearArmoryStationForMode(carrier.deploymentMode) { isNearArmoryStation(player) },
            heldCipherKeyUuids = CipherKeyAuthorization.collectHeldKeyUuids(player)
        )
        if (!decision.allowed && notify) {
            player.sendOverlayMessage(
                Component.literal("[${carrier.identity.displayName}] ${decision.message}").withStyle(ChatFormatting.RED)
            )
        }
        return decision.allowed
    }

    /**
     * Evaluates reclaiming a docked armor stand (`ARMOR_STAND_DOCK`, `REQ-3A2-003`, `INV-CIPHER-KEY`, `AUD-32`).
     * Encrypted docks always require the matching physical cipher key (ignoring transient decryption progress);
     * unencrypted docks inside a safezone require the original owner.
     */
    fun evaluateDockReclaim(
        encryptionUuid: UUID?,
        isDecrypted: Boolean,
        heldCipherKeyUuids: Set<UUID>,
        ownerUuid: UUID? = null,
        actorUuid: UUID? = null,
        inSafezone: Boolean = false
    ): DeploymentDecision {
        if (encryptionUuid != null && encryptionUuid !in heldCipherKeyUuids) {
            return DeploymentDecision(
                allowed = false,
                rejection = DeploymentRejection.CIPHER_KEY_REQUIRED,
                message = "도킹된 암호화 슈트를 재착용하려면 일치하는 암호화 키가 필요합니다 (INV-CIPHER-KEY)."
            )
        }
        if (encryptionUuid == null && inSafezone && ownerUuid != null && actorUuid != null && ownerUuid != actorUuid) {
            return DeploymentDecision(
                allowed = false,
                rejection = DeploymentRejection.SAFEZONE_OWNER_REQUIRED,
                message = "안전구역 내 비암호화 도킹 슈트는 소유자 본인만 회수할 수 있습니다."
            )
        }
        return DeploymentDecision(allowed = true)
    }

    /**
     * Evaluates external destruction/capture of a docked armor stand (`REQ-3A2-003`).
     * Inside a safezone, unauthorized capture is strictly blocked; outside a safezone,
     * the stand breaks and drops the cipher-locked carrier for guild decryption.
     */
    fun evaluateDockCapture(inSafezone: Boolean): DeploymentDecision {
        if (inSafezone) {
            return DeploymentDecision(
                allowed = false,
                rejection = DeploymentRejection.SAFEZONE_CAPTURE_BLOCKED,
                message = "안전구역 내 도킹된 슈트는 타인이 파괴하거나 노획할 수 없습니다."
            )
        }
        return DeploymentDecision(allowed = true)
    }

    fun isCipherAuthorized(cipher: SuitCipherSlot, heldCipherKeyUuids: Set<UUID>): Boolean =
        CipherKeyAuthorization.canOperateSuit(cipher, heldCipherKeyUuids)

    // --- REMOTE_PARTS_SUMMON (Mk.42) state machine ---

    fun startRemoteSummon(
        carrier: SuitCarrierData,
        pilotUuid: UUID,
        heldCipherKeyUuids: Set<UUID>,
        nowMs: Long,
        timeoutMs: Long = RemoteSummonState.DEFAULT_SUMMON_TIMEOUT_MS
    ): RemoteSummonTransition {
        val initial = RemoteSummonState(carrier.identity.suitUuid, pilotUuid)
        if (carrier.destroyed) {
            return RemoteSummonTransition(false, initial, rejection = DeploymentRejection.SUIT_DESTROYED)
        }
        if (carrier.deploymentMode != SuitDeploymentMode.REMOTE_PARTS_SUMMON) {
            return RemoteSummonTransition(false, initial, rejection = DeploymentRejection.INVALID_MODE)
        }
        if (!isCipherAuthorized(carrier.cipher, heldCipherKeyUuids)) {
            return RemoteSummonTransition(false, initial, rejection = DeploymentRejection.CIPHER_KEY_REQUIRED)
        }
        return RemoteSummonTransition(
            allowed = true,
            nextState = RemoteSummonState(
                suitUuid = carrier.identity.suitUuid,
                pilotUuid = pilotUuid,
                phase = RemoteSummonPhase.SUMMONING,
                arrivedMask = 0,
                startedAtMs = nowMs,
                timeoutMs = timeoutMs
            )
        )
    }

    fun onRemotePartArrived(
        state: RemoteSummonState,
        piece: NanoArmorPiece,
        nowMs: Long
    ): RemoteSummonTransition {
        if (state.phase != RemoteSummonPhase.SUMMONING) {
            return RemoteSummonTransition(false, state, rejection = DeploymentRejection.SUMMON_NOT_ACTIVE)
        }
        if (nowMs - state.startedAtMs > state.timeoutMs) {
            return abortRemoteSummon(state)
        }
        val nextMask = state.arrivedMask or RemoteSummonState.bitFor(piece)
        val completed = (nextMask and RemoteSummonState.ALL_PARTS_MASK) == RemoteSummonState.ALL_PARTS_MASK
        return RemoteSummonTransition(
            allowed = true,
            nextState = state.copy(
                phase = if (completed) RemoteSummonPhase.EQUIPPED else RemoteSummonPhase.SUMMONING,
                arrivedMask = nextMask
            )
        )
    }

    /**
     * Safe interruption/rollback on disconnect, death, zone denial, or timeout:
     * cancels an active `SUMMONING` transition and returns the intact carrier strictly once (`AUD-32`).
     */
    fun abortRemoteSummon(state: RemoteSummonState): RemoteSummonTransition {
        if (state.phase == RemoteSummonPhase.EQUIPPED) {
            return RemoteSummonTransition(false, state, rejection = DeploymentRejection.SUMMON_ALREADY_COMPLETED)
        }
        if (state.phase != RemoteSummonPhase.SUMMONING) {
            return RemoteSummonTransition(false, state, returnedCarrierToInventory = false, rejection = DeploymentRejection.SUMMON_NOT_ACTIVE)
        }
        return RemoteSummonTransition(
            allowed = true,
            nextState = state.copy(phase = RemoteSummonPhase.ABORTED, arrivedMask = 0),
            returnedCarrierToInventory = true
        )
    }
}
