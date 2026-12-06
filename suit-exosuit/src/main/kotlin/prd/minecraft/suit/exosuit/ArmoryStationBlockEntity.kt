package prd.minecraft.suit.exosuit

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.HolderLookup
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.WorldlyContainer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.storage.ValueInput
import net.minecraft.world.level.storage.ValueOutput
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import java.util.UUID

/**
 * Snapshot of player-owned uncommitted items stored in an [ArmoryStationBlockEntity] (`INV-PART-CONSERVATION`).
 *
 * Only stores `primary` plus `!fromExistingSuit` newly added items when editing an existing carrier,
 * guaranteeing zero duplication of unpacked carrier parts on reload or block break.
 */
data class PersistedArmoryWorkspace(
    val primary: ItemStack = ItemStack.EMPTY,
    val armorBySlot: Map<EquipmentSlot, ItemStack> = emptyMap(),
    val coreParts: List<ItemStack> = emptyList(),
    val activeByIndex: Map<Int, ItemStack> = emptyMap(),
    val softwareParts: List<ItemStack> = emptyList()
) {
    fun isEmpty(): Boolean =
        primary.isEmpty &&
            armorBySlot.values.all { it.isEmpty } &&
            coreParts.all { it.isEmpty } &&
            activeByIndex.values.all { it.isEmpty } &&
            softwareParts.all { it.isEmpty }

    fun allPhysicalStacks(): List<ItemStack> = buildList {
        if (!primary.isEmpty) add(primary.copy())
        for (s in armorBySlot.values) if (!s.isEmpty) add(s.copy())
        for (s in coreParts) if (!s.isEmpty) add(s.copy())
        for ((_, s) in activeByIndex.entries.sortedBy { it.key }) if (!s.isEmpty) add(s.copy())
        for (s in softwareParts) if (!s.isEmpty) add(s.copy())
    }

    fun toCompoundTag(lookup: HolderLookup.Provider?): CompoundTag {
        val root = CompoundTag()
        if (!primary.isEmpty) {
            SuitArmorSnapshot.encodeStack(primary, lookup)?.let { root.putString("primary", it) }
        }
        val entries = ListTag()
        fun addEntry(kind: String, key: String, stack: ItemStack) {
            if (stack.isEmpty) return
            val snbt = SuitArmorSnapshot.encodeStack(stack, lookup) ?: return
            entries.add(CompoundTag().apply {
                putString("kind", kind)
                putString("key", key)
                putString("snbt", snbt)
            })
        }
        for ((slot, s) in armorBySlot) addEntry("armor", slot.name, s)
        for ((idx, s) in coreParts.withIndex()) addEntry("core_part", idx.toString(), s)
        for ((idx, s) in activeByIndex.entries.sortedBy { it.key }) addEntry("active", idx.toString(), s)
        for ((idx, s) in softwareParts.withIndex()) addEntry("software", idx.toString(), s)
        root.put("entries", entries)
        return root
    }

    companion object {
        val EMPTY = PersistedArmoryWorkspace()
        const val ROOT_KEY: String = "armory_workspace"

        fun fromCompoundTag(root: CompoundTag, lookup: HolderLookup.Provider?): PersistedArmoryWorkspace {
            val primarySnbt = root.getString("primary").orElse("")
            val primary = if (primarySnbt.isNotBlank()) SuitArmorSnapshot.decodeStack(primarySnbt, lookup) else ItemStack.EMPTY
            val armor = linkedMapOf<EquipmentSlot, ItemStack>()
            val coreParts = mutableListOf<ItemStack>()
            val active = linkedMapOf<Int, ItemStack>()
            val software = mutableListOf<ItemStack>()
            val list = root.getList("entries").orElse(ListTag())
            for (i in 0 until list.size) {
                val e = list.getCompound(i).orElse(null) ?: continue
                val kind = e.getString("kind").orElse("")
                val key = e.getString("key").orElse("")
                val snbt = e.getString("snbt").orElse("")
                val stack = SuitArmorSnapshot.decodeStack(snbt, lookup)
                if (stack.isEmpty) continue
                when (kind) {
                    "armor" -> runCatching { EquipmentSlot.valueOf(key) }.getOrNull()?.let { armor[it] = stack }
                    "core_part" -> coreParts.add(stack)
                    "active" -> key.toIntOrNull()?.let { active[it] = stack }
                    "software" -> software.add(stack)
                }
            }
            return PersistedArmoryWorkspace(primary, armor, coreParts, active, software)
        }

        /**
         * Captures ONLY player-owned physical items (`!fromExistingSuit` when editing an existing carrier)
         * directly from [escrow] without modifying slot contents.
         */
        fun captureFromEscrow(escrow: WorkbenchEscrow): PersistedArmoryWorkspace {
            val isExisting = escrow.isEditingExistingSuit()
            val primary = if (!escrow.primaryStack.isEmpty) escrow.primaryStack.copy() else ItemStack.EMPTY
            val armor = linkedMapOf<EquipmentSlot, ItemStack>()
            for ((slot, entry) in escrow.armorSlots) {
                if ((!isExisting || !entry.fromExistingSuit) && !entry.stack.isEmpty) {
                    armor[slot] = entry.stack.copy()
                }
            }
            val coreParts = mutableListOf<ItemStack>()
            for (entry in escrow.corePartSlots.values) {
                if ((!isExisting || !entry.fromExistingSuit) && !entry.stack.isEmpty) {
                    coreParts.add(entry.stack.copy())
                }
            }
            val active = linkedMapOf<Int, ItemStack>()
            for ((idx, entry) in escrow.activeSlots) {
                if ((!isExisting || !entry.fromExistingSuit) && !entry.stack.isEmpty) {
                    active[idx] = entry.stack.copy()
                }
            }
            val software = mutableListOf<ItemStack>()
            for (entry in escrow.softwareSlots.values) {
                if ((!isExisting || !entry.fromExistingSuit) && !entry.stack.isEmpty) {
                    software.add(entry.stack.copy())
                }
            }
            return PersistedArmoryWorkspace(primary, armor, coreParts, active, software)
        }

        /**
         * Restores [workspace] into a fresh [ArmoryWorkbenchSession].
         * Returns `null` if every item was restored cleanly, or an error message if rejected (e.g. missing cipher key),
         * leaving the caller free to keep the workspace safely inside the block entity.
         */
        fun restoreIntoSession(
            workspace: PersistedArmoryWorkspace,
            session: ArmoryWorkbenchSession,
            heldKeyUuids: Set<UUID>
        ): String? {
            if (workspace.isEmpty()) return null
            if (!workspace.primary.isEmpty) {
                val res = session.insertPrimary(workspace.primary.copy(), heldKeyUuids)
                if (res is WorkbenchInsertResult.Rejected) {
                    return res.reason
                }
            }
            for ((slot, stack) in workspace.armorBySlot) {
                val res = session.insertArmorPiece(slot, stack.copy())
                if (res is WorkbenchInsertResult.Rejected) return res.reason
            }
            for (stack in workspace.coreParts) {
                val res = session.insertFunctionalPart(stack.copy())
                if (res is WorkbenchInsertResult.Rejected) return res.reason
            }
            for ((idx, stack) in workspace.activeByIndex.entries.sortedBy { it.key }) {
                val res = session.insertFunctionalPart(stack.copy(), preferredActiveSlot = idx)
                if (res is WorkbenchInsertResult.Rejected) return res.reason
            }
            for (stack in workspace.softwareParts) {
                val res = session.insertFunctionalPart(stack.copy())
                if (res is WorkbenchInsertResult.Rejected) return res.reason
            }
            return null
        }
    }
}

/**
 * Pure single-editor lock ensuring at most one live player edits a placed [ArmoryStationBlock] at a time.
 */
class ArmoryEditorLock {
    @Volatile
    var activeEditorUuid: UUID? = null
        private set

    @Synchronized
    fun tryAcquire(playerUuid: UUID, isEditorActive: (UUID) -> Boolean = { true }): Boolean {
        val current = activeEditorUuid
        if (current != null && current != playerUuid && isEditorActive(current)) {
            return false
        }
        activeEditorUuid = playerUuid
        return true
    }

    @Synchronized
    fun release(playerUuid: UUID) {
        if (activeEditorUuid == playerUuid) {
            activeEditorUuid = null
        }
    }

    @Synchronized
    fun forceClear() {
        activeEditorUuid = null
    }
}

/**
 * Persistent per-block world-NBT workspace for [ArmoryStationBlock] (`ADR-023`, `INV-PART-CONSERVATION`).
 *
 * - Strictly 1-place conservation: items live EITHER inside this block entity OR inside the single active
 *   editor's [ArmoryWorkbenchSession], never both simultaneously.
 * - On block break: force-closes active viewer GUI and drops all stored parts/armor/core ONCE on the ground.
 * - Implements [WorldlyContainer] with empty face slots so hoppers/droppers cannot access workspace items
 *   while `:suit-zone` treats the station as a protected container in non-`BREACHED` zones.
 */
class ArmoryStationBlockEntity(
    pos: BlockPos,
    state: BlockState
) : BlockEntity(SuitItems.ARMORY_STATION_BLOCK_ENTITY, pos, state), WorldlyContainer {

    @Volatile
    private var workspace: PersistedArmoryWorkspace = PersistedArmoryWorkspace.EMPTY
    val editorLock: ArmoryEditorLock = ArmoryEditorLock()

    @Synchronized
    fun peekWorkspace(): PersistedArmoryWorkspace = workspace

    /** Atomically moves persisted items OUT of the block entity into a newly opened editor session. */
    @Synchronized
    fun takeWorkspace(): PersistedArmoryWorkspace {
        val taken = workspace
        if (!taken.isEmpty()) {
            workspace = PersistedArmoryWorkspace.EMPTY
            setChanged()
        }
        return taken
    }

    /** Atomically stores uncommitted workspace items back into the block entity on close/disconnect/shutdown. */
    @Synchronized
    fun storeWorkspace(next: PersistedArmoryWorkspace) {
        workspace = next
        setChanged()
    }

    /** Atomically drains all stored physical drops ONCE and clears the block entity BEFORE returning. */
    @Synchronized
    fun drainAllDrops(): List<ItemStack> {
        val drops = workspace.allPhysicalStacks()
        workspace = PersistedArmoryWorkspace.EMPTY
        editorLock.forceClear()
        if (drops.isNotEmpty()) setChanged()
        return drops
    }

    override fun preRemoveSideEffects(pos: BlockPos, state: BlockState) {
        val lvl = level as? ServerLevel ?: return
        val sessionDrops = SuitArmoryGui.forceCloseAndDrainForBrokenBlock(lvl.dimension(), pos)
        val storedDrops = drainAllDrops()
        val all = sessionDrops + storedDrops
        for (stack in all) {
            if (stack.isEmpty) continue
            val entity = ItemEntity(lvl, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, stack)
            entity.setDefaultPickUpDelay()
            lvl.addFreshEntity(entity)
        }
    }

    override fun saveAdditional(output: ValueOutput) {
        super.saveAdditional(output)
        val snap = workspace
        if (snap.isEmpty()) {
            output.discard(PersistedArmoryWorkspace.ROOT_KEY)
            return
        }
        output.store(PersistedArmoryWorkspace.ROOT_KEY, CompoundTag.CODEC, snap.toCompoundTag(level?.registryAccess()))
    }

    override fun loadAdditional(input: ValueInput) {
        super.loadAdditional(input)
        val tag = input.read(PersistedArmoryWorkspace.ROOT_KEY, CompoundTag.CODEC).orElse(null)
        workspace = if (tag != null) {
            PersistedArmoryWorkspace.fromCompoundTag(tag, input.lookup())
        } else {
            PersistedArmoryWorkspace.EMPTY
        }
    }

    // ---- WorldlyContainer (empty face slots prevent hopper/dropper bypasses) ----

    override fun getContainerSize(): Int = 0
    override fun isEmpty(): Boolean = workspace.isEmpty()
    override fun getItem(slot: Int): ItemStack = ItemStack.EMPTY
    override fun removeItem(slot: Int, amount: Int): ItemStack = ItemStack.EMPTY
    override fun removeItemNoUpdate(slot: Int): ItemStack = ItemStack.EMPTY
    override fun setItem(slot: Int, stack: ItemStack) {}
    override fun stillValid(player: Player): Boolean = !isRemoved && player.distanceToSqr(worldPosition.x + 0.5, worldPosition.y + 0.5, worldPosition.z + 0.5) <= 64.0
    override fun clearContent() {
        workspace = PersistedArmoryWorkspace.EMPTY
        setChanged()
    }
    override fun getSlotsForFace(side: Direction): IntArray = EMPTY_FACE_SLOTS
    override fun canPlaceItemThroughFace(index: Int, stack: ItemStack, direction: Direction?): Boolean = false
    override fun canTakeItemThroughFace(index: Int, stack: ItemStack, direction: Direction): Boolean = false

    companion object {
        private val EMPTY_FACE_SLOTS = IntArray(0)
    }
}
