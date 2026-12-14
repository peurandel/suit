package prd.minecraft.suit.exosuit

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.HolderLookup
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.Container
import net.minecraft.world.WorldlyContainer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.storage.ValueInput
import net.minecraft.world.level.storage.ValueOutput
import prd.minecraft.suit.core.gui.SingleBlockEditorLock
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import java.util.UUID

typealias ArmoryEditorLock = SingleBlockEditorLock

/**
 * Snapshot of player-owned uncommitted items stored in an [ArmoryStationBlockEntity] (`INV-PART-CONSERVATION`).
 *
 * Only stores `primary` plus `!fromExistingSuit` newly added items when editing an existing carrier,
 * plus cleared virtual slot markers so `TUNE_EXISTING` part replacements restore cleanly without soft-lock.
 */
data class PersistedArmoryWorkspace(
    val primary: ItemStack = ItemStack.EMPTY,
    val armorBySlot: Map<EquipmentSlot, ItemStack> = emptyMap(),
    val coreParts: List<ItemStack> = emptyList(),
    val activeByIndex: Map<Int, ItemStack> = emptyMap(),
    val softwareParts: List<ItemStack> = emptyList(),
    val clearedVirtualArmor: Set<EquipmentSlot> = emptySet(),
    val clearedVirtualCoreParts: Set<SuitPartSlot> = emptySet(),
    val clearedVirtualActiveIndices: Set<Int> = emptySet(),
    val clearedVirtualSoftwareIndices: Set<Int> = emptySet(),
    val movedVirtualActiveIndices: Map<Int, Int> = emptyMap(),
    val ownerUuid: UUID? = null
) {
    fun isEmpty(): Boolean =
        primary.isEmpty &&
            armorBySlot.values.all { it.isEmpty } &&
            coreParts.all { it.isEmpty } &&
            activeByIndex.values.all { it.isEmpty } &&
            softwareParts.all { it.isEmpty } &&
            movedVirtualActiveIndices.isEmpty()

    fun allPhysicalStacks(): List<ItemStack> = buildList {
        if (!primary.isEmpty) add(primary.copy())
        for (s in armorBySlot.values) if (!s.isEmpty) add(s.copy())
        for (s in coreParts) if (!s.isEmpty) add(s.copy())
        for ((_, s) in activeByIndex.entries.sortedBy { it.key }) if (!s.isEmpty) add(s.copy())
        for (s in softwareParts) if (!s.isEmpty) add(s.copy())
    }

    fun toCompoundTag(lookup: HolderLookup.Provider?): CompoundTag {
        val root = CompoundTag()
        if (ownerUuid != null) {
            root.putString("owner_uuid", ownerUuid.toString())
        }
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
        if (clearedVirtualArmor.isNotEmpty()) {
            root.putString("cleared_armor", clearedVirtualArmor.joinToString(",") { it.name })
        }
        if (clearedVirtualCoreParts.isNotEmpty()) {
            root.putString("cleared_core", clearedVirtualCoreParts.joinToString(",") { it.name })
        }
        if (clearedVirtualActiveIndices.isNotEmpty()) {
            root.putString("cleared_active", clearedVirtualActiveIndices.sorted().joinToString(","))
        }
        if (clearedVirtualSoftwareIndices.isNotEmpty()) {
            root.putString("cleared_software", clearedVirtualSoftwareIndices.sorted().joinToString(","))
        }
        if (movedVirtualActiveIndices.isNotEmpty()) {
            root.putString(
                "moved_active",
                movedVirtualActiveIndices.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
            )
        }
        return root
    }

    companion object {
        val EMPTY = PersistedArmoryWorkspace()
        const val ROOT_KEY: String = "armory_workspace"
        const val KEY_PRIMARY_STACK: String = "armory_primary"
        const val KEY_ENTRIES_LIST: String = "armory_entries"
        const val KEY_CLEARED_ARMOR: String = "armory_cleared_armor"
        const val KEY_CLEARED_CORE: String = "armory_cleared_core"
        const val KEY_CLEARED_ACTIVE: String = "armory_cleared_active"
        const val KEY_CLEARED_SOFTWARE: String = "armory_cleared_software"
        const val KEY_MOVED_ACTIVE: String = "armory_moved_active"
        const val KEY_OWNER_UUID: String = "armory_owner_uuid"

        private fun parseCsvSet(raw: String): Set<String> =
            raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        fun fromCompoundTag(root: CompoundTag, lookup: HolderLookup.Provider?): PersistedArmoryWorkspace {
            val ownerUuid = root.getString("owner_uuid").orElse("")
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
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
            val cArmor = parseCsvSet(root.getString("cleared_armor").orElse(""))
                .mapNotNull { runCatching { EquipmentSlot.valueOf(it) }.getOrNull() }.toSet()
            val cCore = parseCsvSet(root.getString("cleared_core").orElse(""))
                .mapNotNull { runCatching { SuitPartSlot.valueOf(it) }.getOrNull() }.toSet()
            val cActive = parseCsvSet(root.getString("cleared_active").orElse(""))
                .mapNotNull { it.toIntOrNull() }.toSet()
            val cSoftware = parseCsvSet(root.getString("cleared_software").orElse(""))
                .mapNotNull { it.toIntOrNull() }.toSet()
            val mActive = parseCsvSet(root.getString("moved_active").orElse(""))
                .mapNotNull { token ->
                    val parts = token.split(':')
                    if (parts.size != 2) return@mapNotNull null
                    val target = parts[0].toIntOrNull() ?: return@mapNotNull null
                    val orig = parts[1].toIntOrNull() ?: return@mapNotNull null
                    target to orig
                }.toMap()
            return PersistedArmoryWorkspace(primary, armor, coreParts, active, software, cArmor, cCore, cActive, cSoftware, mActive, ownerUuid)
        }

        /**
         * Captures ONLY player-owned physical items (`!fromExistingSuit` when editing an existing carrier)
         * plus removed/moved virtual slot markers directly from [escrow] without modifying slot contents.
         */
        fun captureFromEscrow(escrow: WorkbenchEscrow, ownerUuid: UUID? = null): PersistedArmoryWorkspace {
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
            val clearedArmor = if (isExisting) {
                escrow.originalArmorSnbts.keys.filter { slot -> escrow.armorSlots[slot]?.fromExistingSuit != true }.toSet()
            } else {
                emptySet()
            }
            val clearedCore = if (isExisting) {
                listOf(SuitPartSlot.ARMOR, SuitPartSlot.PROPULSION, SuitPartSlot.FRAME)
                    .filter { slot -> escrow.corePartSlots[slot]?.fromExistingSuit != true }
                    .toSet()
            } else {
                emptySet()
            }
            val survivingOrigActive = if (isExisting) {
                escrow.activeSlots.values
                    .filter { it.fromExistingSuit }
                    .mapNotNull { it.originalSlotIndex }
                    .toSet()
            } else {
                emptySet()
            }
            val clearedActive = if (isExisting) {
                escrow.existingCarrierData?.loadout?.installedActiveSlotParts().orEmpty()
                    .map { it.first }
                    .filter { idx -> idx !in survivingOrigActive }
                    .toSet()
            } else {
                emptySet()
            }
            val movedActive = linkedMapOf<Int, Int>()
            if (isExisting) {
                for ((idx, entry) in escrow.activeSlots) {
                    val origIdx = entry.originalSlotIndex
                    if (entry.fromExistingSuit && origIdx != null && origIdx != idx) {
                        movedActive[idx] = origIdx
                    }
                }
            }
            val clearedSoftware = if (isExisting) {
                val origSwCount = escrow.existingCarrierData?.loadout?.softwarePartIds?.size ?: 0
                val survivingOrigSw = escrow.softwareSlots.values
                    .filter { it.fromExistingSuit }
                    .mapNotNull { it.originalSlotIndex }
                    .toSet()
                (0 until origSwCount).filter { idx -> idx !in survivingOrigSw }.toSet()
            } else {
                emptySet()
            }
            return PersistedArmoryWorkspace(
                primary = primary,
                armorBySlot = armor,
                coreParts = coreParts,
                activeByIndex = active,
                softwareParts = software,
                clearedVirtualArmor = clearedArmor,
                clearedVirtualCoreParts = clearedCore,
                clearedVirtualActiveIndices = clearedActive,
                clearedVirtualSoftwareIndices = clearedSoftware,
                movedVirtualActiveIndices = movedActive,
                ownerUuid = ownerUuid
            )
        }

        /**
         * Restores [workspace] into a fresh [ArmoryWorkbenchSession].
         * Evicts cleared/colliding `fromExistingSuit` virtual entries first and restores physical over-capacity
         * slots directly into [WorkbenchEscrow] so core/frame removal or `TUNE_EXISTING` replacements never soft-lock.
         */
        fun restoreIntoSession(
            workspace: PersistedArmoryWorkspace,
            session: ArmoryWorkbenchSession,
            heldKeyUuids: Set<UUID>
        ): String? {
            if (workspace.isEmpty()) return null
            val escrow = session.escrow
            if (!workspace.primary.isEmpty) {
                val res = session.insertPrimary(workspace.primary.copy(), heldKeyUuids)
                if (res is WorkbenchInsertResult.Rejected) {
                    return res.reason
                }
            }
            if (escrow.isEditingExistingSuit()) {
                for (slot in workspace.clearedVirtualArmor + workspace.armorBySlot.keys) {
                    if (escrow.armorSlots[slot]?.fromExistingSuit == true) escrow.armorSlots.remove(slot)
                }
                val replacedCoreSlots = workspace.coreParts.mapNotNull { SuitPartItem.readPartDefinition(it)?.slot }
                for (slot in workspace.clearedVirtualCoreParts + replacedCoreSlots) {
                    if (escrow.corePartSlots[slot]?.fromExistingSuit == true) escrow.corePartSlots.remove(slot)
                }
                val originalVirtualByIdx = escrow.activeSlots.filterValues { it.fromExistingSuit }.toMap()
                for (idx in workspace.clearedVirtualActiveIndices + workspace.movedVirtualActiveIndices.values + workspace.activeByIndex.keys) {
                    if (escrow.activeSlots[idx]?.fromExistingSuit == true) escrow.activeSlots.remove(idx)
                }
                for ((targetIdx, origIdx) in workspace.movedVirtualActiveIndices) {
                    if (targetIdx !in workspace.activeByIndex) {
                        originalVirtualByIdx[origIdx]?.let { escrow.activeSlots[targetIdx] = it }
                    }
                }
                val replacedSoftwareIds = workspace.softwareParts.mapNotNull { SuitPartItem.readPartId(it) }.toSet()
                for (idx in workspace.clearedVirtualSoftwareIndices) {
                    if (escrow.softwareSlots[idx]?.fromExistingSuit == true) escrow.softwareSlots.remove(idx)
                }
                escrow.softwareSlots.entries.removeIf { (_, e) ->
                    e.fromExistingSuit && (e.partDef?.partId ?: SuitPartItem.readPartId(e.stack)) in replacedSoftwareIds
                }
                escrow.compactSoftwareSlots()
            }
            for ((slot, stack) in workspace.armorBySlot) {
                val res = session.insertArmorPiece(slot, stack.copy())
                if (res is WorkbenchInsertResult.Rejected) return res.reason
            }
            for (stack in workspace.coreParts) {
                val copy = stack.copy()
                val res = session.insertFunctionalPart(copy)
                if (res is WorkbenchInsertResult.Rejected) {
                    val def = SuitPartItem.readPartDefinition(copy)
                    if (def != null && (def.slot == SuitPartSlot.ARMOR || def.slot == SuitPartSlot.PROPULSION || def.slot == SuitPartSlot.FRAME)) {
                        escrow.corePartSlots[def.slot] = EscrowedSlot(
                            stack = copy,
                            fromExistingSuit = false,
                            partDef = def,
                            deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1)
                        )
                    } else {
                        return res.reason
                    }
                }
            }
            for ((idx, stack) in workspace.activeByIndex.entries.sortedBy { it.key }) {
                val copy = stack.copy()
                val res = session.insertFunctionalPart(copy, preferredActiveSlot = idx)
                if (res is WorkbenchInsertResult.Rejected) {
                    val def = SuitPartItem.readPartDefinition(copy)
                    if (def != null && (def.slot == SuitPartSlot.MUZZLE || def.slot == SuitPartSlot.TACTICAL)) {
                        val targetIdx = if (!escrow.activeSlots.containsKey(idx)) idx
                        else (0 until SuitSlotLimits.MAX_ACTIVE_SLOTS).firstOrNull { !escrow.activeSlots.containsKey(it) }
                        if (targetIdx != null) {
                            escrow.activeSlots[targetIdx] = EscrowedSlot(
                                stack = copy,
                                fromExistingSuit = false,
                                partDef = def,
                                deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1)
                            )
                            continue
                        }
                    }
                    return res.reason
                }
            }
            for (stack in workspace.softwareParts) {
                val copy = stack.copy()
                val res = session.insertFunctionalPart(copy)
                if (res is WorkbenchInsertResult.Rejected) {
                    val def = SuitPartItem.readPartDefinition(copy)
                    if (def != null && def.slot == SuitPartSlot.SOFTWARE) {
                        val targetIdx = (0 until SuitSlotLimits.MAX_SOFTWARE_SLOTS).firstOrNull { !escrow.softwareSlots.containsKey(it) }
                        if (targetIdx != null) {
                            escrow.softwareSlots[targetIdx] = EscrowedSlot(
                                stack = copy,
                                fromExistingSuit = false,
                                partDef = def,
                                deliveryEntry = ArmoryDeliveryItemEntry.PhysicalPart(def, 1)
                            )
                            continue
                        }
                    }
                    return res.reason
                }
            }
            return null
        }
    }
}

/**
 * Persistent per-block world-NBT workspace for [ArmoryStationBlock] (`ADR-023`, `INV-PART-CONSERVATION`).
 *
 * - Strictly 1-place conservation: items live EITHER inside this block entity OR inside the single active
 *   editor's [ArmoryWorkbenchSession], never both simultaneously.
 * - On block break: force-closes active viewer GUI and drops all stored parts/armor/core ONCE on the ground.
 * - Implements [WorldlyContainer] + [SuitGuiApi.SuitSguiBlockContainer] so `:suit-zone` enforces `CONTAINER_ACCESS`,
 *   live revocation, and `WITHDRAW_ONLY` while empty face slots block hoppers/droppers.
 */
class ArmoryStationBlockEntity(
    pos: BlockPos,
    state: BlockState
) : BlockEntity(SuitItems.ARMORY_STATION_BLOCK_ENTITY, pos, state), WorldlyContainer, SuitGuiApi.SuitSguiBlockContainer {

    @Volatile
    private var workspace: PersistedArmoryWorkspace = PersistedArmoryWorkspace.EMPTY
    val editorLock: ArmoryEditorLock = ArmoryEditorLock()

    @Synchronized
    fun peekOwnerUuid(): UUID? = workspace.ownerUuid

    @Synchronized
    fun hasPersistedWorkspace(): Boolean = !workspace.isEmpty()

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

    /**
     * Stores [next] ONLY if the block entity currently holds no uncommitted items (prevents stale-view clobbering).
     */
    @Synchronized
    fun storeWorkspaceIfEmpty(next: PersistedArmoryWorkspace): Boolean {
        if (!workspace.isEmpty()) return false
        workspace = next
        setChanged()
        return true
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
        output.discard(PersistedArmoryWorkspace.ROOT_KEY)
        val snap = workspace
        if (snap.isEmpty()) {
            output.discard(PersistedArmoryWorkspace.KEY_PRIMARY_STACK)
            output.discard(PersistedArmoryWorkspace.KEY_ENTRIES_LIST)
            output.discard(PersistedArmoryWorkspace.KEY_CLEARED_ARMOR)
            output.discard(PersistedArmoryWorkspace.KEY_CLEARED_CORE)
            output.discard(PersistedArmoryWorkspace.KEY_CLEARED_ACTIVE)
            output.discard(PersistedArmoryWorkspace.KEY_CLEARED_SOFTWARE)
            output.discard(PersistedArmoryWorkspace.KEY_MOVED_ACTIVE)
            output.discard(PersistedArmoryWorkspace.KEY_OWNER_UUID)
            return
        }
        if (snap.ownerUuid != null) {
            output.putString(PersistedArmoryWorkspace.KEY_OWNER_UUID, snap.ownerUuid.toString())
        } else {
            output.discard(PersistedArmoryWorkspace.KEY_OWNER_UUID)
        }
        // Uses ValueOutput's bound RegistryOps so off-level saves (`level == null`) preserve enchanted/trimmed stacks.
        if (!snap.primary.isEmpty) {
            output.store(PersistedArmoryWorkspace.KEY_PRIMARY_STACK, ItemStack.CODEC, snap.primary)
        } else {
            output.discard(PersistedArmoryWorkspace.KEY_PRIMARY_STACK)
        }
        val list = output.childrenList(PersistedArmoryWorkspace.KEY_ENTRIES_LIST)
        fun addEntry(kind: String, key: String, stack: ItemStack) {
            if (stack.isEmpty) return
            val child = list.addChild()
            child.putString("kind", kind)
            child.putString("key", key)
            child.store("item", ItemStack.CODEC, stack)
        }
        for ((slot, s) in snap.armorBySlot) addEntry("armor", slot.name, s)
        for ((idx, s) in snap.coreParts.withIndex()) addEntry("core_part", idx.toString(), s)
        for ((idx, s) in snap.activeByIndex.entries.sortedBy { it.key }) addEntry("active", idx.toString(), s)
        for ((idx, s) in snap.softwareParts.withIndex()) addEntry("software", idx.toString(), s)
        if (snap.clearedVirtualArmor.isNotEmpty()) {
            output.putString(PersistedArmoryWorkspace.KEY_CLEARED_ARMOR, snap.clearedVirtualArmor.joinToString(",") { it.name })
        } else {
            output.discard(PersistedArmoryWorkspace.KEY_CLEARED_ARMOR)
        }
        if (snap.clearedVirtualCoreParts.isNotEmpty()) {
            output.putString(PersistedArmoryWorkspace.KEY_CLEARED_CORE, snap.clearedVirtualCoreParts.joinToString(",") { it.name })
        } else {
            output.discard(PersistedArmoryWorkspace.KEY_CLEARED_CORE)
        }
        if (snap.clearedVirtualActiveIndices.isNotEmpty()) {
            output.putString(PersistedArmoryWorkspace.KEY_CLEARED_ACTIVE, snap.clearedVirtualActiveIndices.sorted().joinToString(","))
        } else {
            output.discard(PersistedArmoryWorkspace.KEY_CLEARED_ACTIVE)
        }
        if (snap.clearedVirtualSoftwareIndices.isNotEmpty()) {
            output.putString(PersistedArmoryWorkspace.KEY_CLEARED_SOFTWARE, snap.clearedVirtualSoftwareIndices.sorted().joinToString(","))
        } else {
            output.discard(PersistedArmoryWorkspace.KEY_CLEARED_SOFTWARE)
        }
        if (snap.movedVirtualActiveIndices.isNotEmpty()) {
            output.putString(
                PersistedArmoryWorkspace.KEY_MOVED_ACTIVE,
                snap.movedVirtualActiveIndices.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
            )
        } else {
            output.discard(PersistedArmoryWorkspace.KEY_MOVED_ACTIVE)
        }
    }

    override fun loadAdditional(input: ValueInput) {
        super.loadAdditional(input)
        val primaryOpt = input.read(PersistedArmoryWorkspace.KEY_PRIMARY_STACK, ItemStack.CODEC)
        val entriesOpt = input.childrenList(PersistedArmoryWorkspace.KEY_ENTRIES_LIST)
        val rawMovedActive = input.getStringOr(PersistedArmoryWorkspace.KEY_MOVED_ACTIVE, "")
        if (primaryOpt.isPresent || entriesOpt.isPresent || rawMovedActive.isNotBlank()) {
            val primary = primaryOpt.orElse(ItemStack.EMPTY)
            val armor = linkedMapOf<EquipmentSlot, ItemStack>()
            val coreParts = mutableListOf<ItemStack>()
            val active = linkedMapOf<Int, ItemStack>()
            val software = mutableListOf<ItemStack>()
            if (entriesOpt.isPresent) {
                for (child in entriesOpt.get()) {
                    val kind = child.getStringOr("kind", "")
                    val key = child.getStringOr("key", "")
                    val stack = child.read("item", ItemStack.CODEC).orElse(ItemStack.EMPTY)
                    if (stack.isEmpty) continue
                    when (kind) {
                        "armor" -> runCatching { EquipmentSlot.valueOf(key) }.getOrNull()?.let { armor[it] = stack }
                        "core_part" -> coreParts.add(stack)
                        "active" -> key.toIntOrNull()?.let { active[it] = stack }
                        "software" -> software.add(stack)
                    }
                }
            }
            fun csv(key: String): Set<String> =
                input.getStringOr(key, "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val cArmor = csv(PersistedArmoryWorkspace.KEY_CLEARED_ARMOR)
                .mapNotNull { runCatching { EquipmentSlot.valueOf(it) }.getOrNull() }.toSet()
            val cCore = csv(PersistedArmoryWorkspace.KEY_CLEARED_CORE)
                .mapNotNull { runCatching { SuitPartSlot.valueOf(it) }.getOrNull() }.toSet()
            val cActive = csv(PersistedArmoryWorkspace.KEY_CLEARED_ACTIVE)
                .mapNotNull { it.toIntOrNull() }.toSet()
            val cSoftware = csv(PersistedArmoryWorkspace.KEY_CLEARED_SOFTWARE)
                .mapNotNull { it.toIntOrNull() }.toSet()
            val mActive = csv(PersistedArmoryWorkspace.KEY_MOVED_ACTIVE)
                .mapNotNull { token ->
                    val parts = token.split(':')
                    if (parts.size != 2) return@mapNotNull null
                    val target = parts[0].toIntOrNull() ?: return@mapNotNull null
                    val orig = parts[1].toIntOrNull() ?: return@mapNotNull null
                    target to orig
                }.toMap()
            val ownerUuid = input.getStringOr(PersistedArmoryWorkspace.KEY_OWNER_UUID, "")
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            workspace = PersistedArmoryWorkspace(primary, armor, coreParts, active, software, cArmor, cCore, cActive, cSoftware, mActive, ownerUuid = ownerUuid)
            return
        }
        val legacyTag = input.read(PersistedArmoryWorkspace.ROOT_KEY, CompoundTag.CODEC).orElse(null)
        workspace = if (legacyTag != null) {
            PersistedArmoryWorkspace.fromCompoundTag(legacyTag, input.lookup())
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
    override fun canPlaceItem(index: Int, stack: ItemStack): Boolean = false
    override fun canTakeItem(target: Container, index: Int, stack: ItemStack): Boolean = false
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
