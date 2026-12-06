package prd.minecraft.suit.exosuit

import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import java.util.UUID

/**
 * Explicit transactional lifecycle state machine for an Armory Workbench session (`INV-PART-CONSERVATION`).
 *
 * - [EDITING]: player may insert/remove items; closing GUI drains & returns all escrowed items (`EDITING -> ABORTED`).
 * - [COMMITTING]: PostgreSQL transaction is in-flight. Closing GUI or disconnecting MUST NOT return items;
 *   it only sets `guiClosedDuringCommit = true` so DB outcome decides whether escrow is purged ([COMMITTED])
 *   or returned/persisted as rollback recovery ([ABORTED]).
 * - [COMMITTED]: DB commit confirmed; escrow is cleared and NEVER returned.
 * - [ABORTED]: session ended without DB commit; uncommitted escrow has been drained at most once.
 */
enum class WorkbenchSessionState {
    EDITING,
    COMMITTING,
    COMMITTED,
    ABORTED,
    AMBIGUOUS_HELD
}

data class EscrowedSlot(
    val stack: ItemStack,
    val fromExistingSuit: Boolean,
    val originalPartDef: SuitPartDefinition? = null,
    val partDef: SuitPartDefinition? = originalPartDef,
    val deliveryEntry: ArmoryDeliveryItemEntry? = null
)

data class EscrowDrainResult(
    val stacks: List<ItemStack>,
    val entries: List<ArmoryDeliveryItemEntry>
) {
    val isEmpty: Boolean
        get() = stacks.isEmpty() && entries.isEmpty()

    val itemCount: Int
        get() = maxOf(stacks.size, entries.size)

    companion object {
        val EMPTY = EscrowDrainResult(emptyList(), emptyList())
    }
}

data class DeathDuringCommitContext(
    val keepInventory: Boolean,
    val dropCallback: ((EscrowDrainResult) -> Unit)? = null
)

/**
 * Owns the transactional state machine and in-memory escrowed item slots of one Armory Workbench session.
 */
class WorkbenchEscrow {
    @Volatile
    var state: WorkbenchSessionState = WorkbenchSessionState.EDITING
        private set

    @Volatile
    var guiClosedDuringCommit: Boolean = false
        private set

    @Volatile
    var pendingCommitId: UUID? = null
        private set

    @Volatile
    var deathDuringCommit: DeathDuringCommitContext? = null
        private set

    private var onLeaveCommitting: (() -> Unit)? = null

    val committed: Boolean
        get() = state == WorkbenchSessionState.COMMITTED

    val isCommitting: Boolean
        get() = state == WorkbenchSessionState.COMMITTING

    val isEditable: Boolean
        get() = state == WorkbenchSessionState.EDITING

    // Primary slot: either physical SuitCoreItem OR existing mutable ExosuitCarrierItem
    internal var primaryStack: ItemStack = ItemStack.EMPTY
    var primaryEntry: ArmoryDeliveryItemEntry? = null
    internal var primaryCoreData: PhysicalSuitCoreData? = null
    internal var existingCarrierData: SuitCarrierData? = null
    internal var existingCoreDef: SuitPartDefinition? = null

    internal val armorSlots = mutableMapOf<EquipmentSlot, EscrowedSlot>()
    internal val corePartSlots = mutableMapOf<SuitPartSlot, EscrowedSlot>()
    val tacticalSlots = mutableMapOf<Int, EscrowedSlot>()
    internal val softwareSlots = mutableMapOf<Int, EscrowedSlot>()

    // Track original items unpacked from an existing suit for exact detach accounting
    internal val originalPartInstances = mutableListOf<SuitPartDefinition>()
    internal val originalArmorBySlot = mutableMapOf<EquipmentSlot, ItemStack>()
    internal val originalArmorSnbts = mutableMapOf<EquipmentSlot, String>()

    fun isEditingExistingSuit(): Boolean = existingCarrierData != null

    fun existingCarrierSnapshot(): SuitCarrierData? = existingCarrierData

    fun hasPrimaryLoaded(): Boolean =
        !primaryStack.isEmpty || primaryCoreData != null || existingCarrierData != null

    fun activeCoreDefinition(): SuitPartDefinition? =
        primaryCoreData?.bakedDefinition ?: existingCoreDef

    fun primaryItemStack(): ItemStack = primaryStack

    fun armorStack(slot: EquipmentSlot): ItemStack = armorSlots[slot]?.stack ?: ItemStack.EMPTY

    fun partStack(slot: SuitPartSlot): ItemStack = corePartSlots[slot]?.stack ?: ItemStack.EMPTY

    fun tacticalStack(index: Int): ItemStack = tacticalSlots[index]?.stack ?: ItemStack.EMPTY

    fun softwareStack(index: Int): ItemStack = softwareSlots[index]?.stack ?: ItemStack.EMPTY

    fun tacticalCapacity(): Int = activeCoreDefinition()?.tacticalSlotCount ?: SuitSlotLimits.DEFAULT_TACTICAL_SLOTS

    fun softwareCapacity(): Int = activeCoreDefinition()?.softwareSlotCount ?: SuitSlotLimits.DEFAULT_SOFTWARE_SLOTS

    /**
     * Re-indexes tactical slots contiguously to `0 until size` so swapping to a smaller core
     * never hides parts behind locked GUI slots or allows exceeding capacity (`M-2`).
     */
    internal fun compactTacticalSlots() {
        if (tacticalSlots.isEmpty()) return
        val ordered = tacticalSlots.entries.sortedBy { it.key }.map { it.value }
        tacticalSlots.clear()
        ordered.forEachIndexed { idx, slot -> tacticalSlots[idx] = slot }
    }

    /**
     * Re-indexes software slots contiguously to `0 until size` (`M-2`).
     */
    internal fun compactSoftwareSlots() {
        if (softwareSlots.isEmpty()) return
        val ordered = softwareSlots.entries.sortedBy { it.key }.map { it.value }
        softwareSlots.clear()
        ordered.forEachIndexed { idx, slot -> softwareSlots[idx] = slot }
    }

    /**
     * Registers a one-shot callback fired when this escrow transitions out of [WorkbenchSessionState.COMMITTING]
     * (`M-10`). If already not committing, fires immediately.
     */
    fun setOnLeaveCommitting(callback: (() -> Unit)?) {
        val fireImmediately = synchronized(this) {
            if (callback == null) {
                onLeaveCommitting = null
                false
            } else if (state != WorkbenchSessionState.COMMITTING) {
                onLeaveCommitting = null
                true
            } else {
                onLeaveCommitting = callback
                false
            }
        }
        if (fireImmediately) {
            callback?.invoke()
        }
    }

    /**
     * Records confirmed death during `COMMITTING` so a definitive rollback on `keepInventory = false`
     * drops uncommitted escrow at the death site instead of hiding PvP loot in PostgreSQL (`M-3`, `M-10`).
     */
    @Synchronized
    fun recordDeathDuringCommit(
        keepInventory: Boolean,
        dropCallback: ((EscrowDrainResult) -> Unit)? = null
    ) {
        if (state == WorkbenchSessionState.COMMITTING) {
            guiClosedDuringCommit = true
            if (deathDuringCommit == null) {
                deathDuringCommit = DeathDuringCommitContext(keepInventory = keepInventory, dropCallback = dropCallback)
            }
        }
    }

    /**
     * Atomically transitions `EDITING -> COMMITTING` before launching async PostgreSQL work.
     * Prevents concurrent double-commits and freezes escrow against premature `onRemoved()` returns.
     */
    @Synchronized
    fun beginCommit(commitId: UUID): Boolean {
        if (state != WorkbenchSessionState.EDITING) return false
        state = WorkbenchSessionState.COMMITTING
        pendingCommitId = commitId
        guiClosedDuringCommit = false
        deathDuringCommit = null
        return true
    }

    /**
     * Invoked when the GUI is closed or player disconnects.
     * - In [WorkbenchSessionState.EDITING]: transitions `EDITING -> ABORTED` and returns all player-owned items once.
     * - In [WorkbenchSessionState.COMMITTING]: marks [guiClosedDuringCommit] and returns [EscrowDrainResult.EMPTY]
     *   so an in-flight DB commit can NEVER duplicate escrowed parts (`REQ-HARD-03`).
     * - In [WorkbenchSessionState.COMMITTED] / [WorkbenchSessionState.ABORTED]: idempotent no-op.
     */
    @Synchronized
    fun onGuiRemovedDetailed(): EscrowDrainResult = when (state) {
        WorkbenchSessionState.EDITING -> {
            state = WorkbenchSessionState.ABORTED
            collectAndClearPlayerEscrow()
        }
        WorkbenchSessionState.COMMITTING -> {
            guiClosedDuringCommit = true
            EscrowDrainResult.EMPTY
        }
        WorkbenchSessionState.COMMITTED,
        WorkbenchSessionState.ABORTED,
        WorkbenchSessionState.AMBIGUOUS_HELD -> EscrowDrainResult.EMPTY
    }

    fun onGuiRemoved(): List<ItemStack> = onGuiRemovedDetailed().stacks

    /**
     * Marks the session definitively [WorkbenchSessionState.COMMITTED] after PostgreSQL commits,
     * purging all escrowed inputs so they can never be returned.
     */
    fun confirmCommitted() {
        val leaveCb = synchronized(this) {
            if (state == WorkbenchSessionState.COMMITTED) return
            val wasCommitting = state == WorkbenchSessionState.COMMITTING
            state = WorkbenchSessionState.COMMITTED
            pendingCommitId = null
            clearAllSlots()
            if (wasCommitting) {
                val cb = onLeaveCommitting
                onLeaveCommitting = null
                cb
            } else {
                null
            }
        }
        leaveCb?.invoke()
    }

    /**
     * Reverts `COMMITTING -> EDITING` when PostgreSQL definitively rejected/rolled back AND the GUI is still open.
     * Returns false if the GUI was closed while committing (caller must call [rollbackCommitAndDrainDetailed]).
     */
    fun rollbackCommitToEditing(): Boolean {
        var leaveCb: (() -> Unit)? = null
        val reverted = synchronized(this) {
            if (state != WorkbenchSessionState.COMMITTING || guiClosedDuringCommit) return false
            state = WorkbenchSessionState.EDITING
            pendingCommitId = null
            leaveCb = onLeaveCommitting
            onLeaveCommitting = null
            true
        }
        leaveCb?.invoke()
        return reverted
    }

    /**
     * Finalizes a definitively rolled-back commit when the GUI closed or player disconnected mid-flight,
     * transitioning `COMMITTING -> ABORTED` and draining player-owned items exactly once.
     */
    fun rollbackCommitAndDrainDetailed(): EscrowDrainResult {
        var leaveCb: (() -> Unit)? = null
        val drained = synchronized(this) {
            if (state != WorkbenchSessionState.COMMITTING && state != WorkbenchSessionState.EDITING) {
                return EscrowDrainResult.EMPTY
            }
            val wasCommitting = state == WorkbenchSessionState.COMMITTING
            state = WorkbenchSessionState.ABORTED
            pendingCommitId = null
            if (wasCommitting) {
                leaveCb = onLeaveCommitting
                onLeaveCommitting = null
            }
            collectAndClearPlayerEscrow()
        }
        leaveCb?.invoke()
        return drained
    }

    fun rollbackCommitAndDrain(): List<ItemStack> = rollbackCommitAndDrainDetailed().stacks

    /**
     * Drains all uncommitted player-owned escrowed items ONLY when in [WorkbenchSessionState.EDITING].
     * Strictly refuses to drain while [WorkbenchSessionState.COMMITTING] or after [WorkbenchSessionState.COMMITTED].
     * Idempotent: calling twice returns empty on the second call.
     */
    @Synchronized
    fun drainAllEscrowedItems(): List<ItemStack> {
        if (state != WorkbenchSessionState.EDITING) return emptyList()
        state = WorkbenchSessionState.ABORTED
        return collectAndClearPlayerEscrow().stacks
    }

    /**
     * Captures a non-destructive JSON snapshot of all player-owned escrowed entries for forensic recovery
     * when a commit probe fails ambiguously (`#19`).
     */
    @Synchronized
    fun snapshotPayloadJson(): String =
        ArmoryDeliveryPayload(collectPlayerEscrowEntries().second).toJson()

    /**
     * Transitions `COMMITTING -> AMBIGUOUS_HELD` (terminal), capturing the forensic escrow payload JSON
     * and clearing in-memory slots so items can never be auto-returned or re-committed.
     */
    fun markAmbiguousHeld(): String {
        var leaveCb: (() -> Unit)? = null
        val snapshotJson = synchronized(this) {
            val json = ArmoryDeliveryPayload(collectPlayerEscrowEntries().second).toJson()
            if (state == WorkbenchSessionState.AMBIGUOUS_HELD) return@synchronized json
            val wasCommitting = state == WorkbenchSessionState.COMMITTING
            state = WorkbenchSessionState.AMBIGUOUS_HELD
            pendingCommitId = null
            clearAllSlots()
            if (wasCommitting) {
                leaveCb = onLeaveCommitting
                onLeaveCommitting = null
            }
            json
        }
        leaveCb?.invoke()
        return snapshotJson
    }

    private fun collectPlayerEscrowEntries(): Pair<List<ItemStack>, List<ArmoryDeliveryItemEntry>> {
        val stacks = mutableListOf<ItemStack>()
        val entries = mutableListOf<ArmoryDeliveryItemEntry>()
        if (!primaryStack.isEmpty) {
            stacks += primaryStack
        }
        primaryEntry?.let { entries += it }

        val isExisting = existingCarrierData != null
        fun collect(slots: Collection<EscrowedSlot>) {
            for (s in slots) {
                if (!isExisting || !s.fromExistingSuit) {
                    if (!s.stack.isEmpty) stacks += s.stack
                    s.deliveryEntry?.let { entries += it }
                }
            }
        }
        collect(armorSlots.values)
        collect(corePartSlots.values)
        collect(tacticalSlots.values)
        collect(softwareSlots.values)
        return stacks to entries
    }

    private fun collectAndClearPlayerEscrow(): EscrowDrainResult {
        val (stacks, entries) = collectPlayerEscrowEntries()
        clearAllSlots()
        return EscrowDrainResult(stacks = stacks, entries = entries)
    }

    internal fun clearAllSlots() {
        primaryStack = ItemStack.EMPTY
        primaryEntry = null
        primaryCoreData = null
        existingCarrierData = null
        existingCoreDef = null
        armorSlots.clear()
        corePartSlots.clear()
        tacticalSlots.clear()
        softwareSlots.clear()
        originalPartInstances.clear()
        originalArmorBySlot.clear()
        originalArmorSnbts.clear()
    }
}
