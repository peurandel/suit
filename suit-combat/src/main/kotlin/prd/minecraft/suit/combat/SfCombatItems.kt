package prd.minecraft.suit.combat

import eu.pb4.polymer.core.api.item.SimplePolymerItem
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.minecraft.ChatFormatting
import net.minecraft.core.Registry
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.CustomData

/**
 * Lightweight persisted gun state stored in `DataComponents.CUSTOM_DATA["suit_gun"]` (`ADR-023` §5.3).
 * Never duplicates static weapon/ammo definitions (those stay in PostgreSQL `CombatDefinitionRegistry`).
 */
data class PersistedGunState(
    val weaponKey: String,
    val ammoKey: String,
    val rounds: Int,
    val fireMode: FireMode,
    val heat: Double = 0.0,
    val lastHeatUpdatedMs: Long = Long.MIN_VALUE,
    val attachmentKeys: Map<AttachmentSlot, String> = emptyMap(),
    val overheated: Boolean = false,
    val instanceId: String = ""
)

/**
 * Server-side Polymer SF weapon item (`suit:sf_weapon`, projected as `minecraft:iron_horse_armor`).
 * Uses a vanilla base item with zero durability bar, zero block-tilling side effects, and zero use-slowdown.
 * No `resourcepack/` changes (`ADR-020` freeze).
 */
class SfWeaponItem(properties: Properties) : SimplePolymerItem(properties, Items.IRON_HORSE_ARMOR) {

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        val state = readState(stack) ?: return
        val snap = CombatRuntime.definitionRegistry.snapshot()
        val weapon = snap.weaponsByKey[state.weaponKey]
        val ammo = snap.ammoByKey[state.ammoKey]
        val stats = weapon?.let { composeStats(it, state.attachmentKeys, snap) }
        val cap = stats?.magazineCapacity ?: weapon?.magazineCapacity ?: 0
        tooltip.add(
            Component.literal("탄약: ${state.rounds}/$cap (${ammo?.displayName ?: state.ammoKey})")
                .withStyle(ChatFormatting.AQUA)
        )
        val fireModeLabel = when (state.fireMode) {
            FireMode.SEMI -> "단발"
            FireMode.BURST -> "점사"
            FireMode.AUTO -> "연발"
        }
        val feedTypeLabel = when (weapon?.feedType) {
            FeedType.MAGAZINE -> "탄창식"
            FeedType.ROUND_BY_ROUND -> "단발 삽탄"
            FeedType.BELT_FED_DIRECT -> "직결 급탄"
            null -> "?"
        }
        tooltip.add(
            Component.literal("모드: $fireModeLabel | 급탄: $feedTypeLabel")
                .withStyle(ChatFormatting.GRAY)
        )
        if (weapon != null && weapon.maxHeat > 0.0) {
            tooltip.add(
                Component.literal("열기: ${state.heat.toInt()}/${weapon.maxHeat.toInt()}")
                    .withStyle(ChatFormatting.GOLD)
            )
        }
        tooltip.add(
            Component.literal("우클릭: 발사 | 좌클릭: 조준(ADS) | F: 장전 | Q: 모드 | Shift+Q: 탄종")
                .withStyle(ChatFormatting.DARK_GRAY)
        )
    }

    companion object {
        const val KEY_ROOT: String = "suit_gun"
        const val KEY_WEAPON: String = "weapon_key"
        const val KEY_AMMO: String = "ammo_key"
        const val KEY_ROUNDS: String = "rounds"
        const val KEY_FIRE_MODE: String = "fire_mode"
        const val KEY_HEAT: String = "heat"
        const val KEY_HEAT_AT: String = "heat_at_ms"
        const val KEY_OVERHEATED: String = "overheated"
        const val KEY_INSTANCE_ID: String = "instance_id"
        const val KEY_ATTACHMENTS: String = "attachments"

        fun createStack(
            weaponKey: String,
            ammoKey: String? = null,
            rounds: Int? = null,
            attachmentKeys: Map<AttachmentSlot, String> = emptyMap()
        ): ItemStack {
            val snap = CombatRuntime.definitionRegistry.snapshot()
            val def = requireNotNull(snap.weaponsByKey[weaponKey]) { "Unknown weapon_key: $weaponKey" }
            val resolvedAmmo = ammoKey?.takeIf { it in def.effectiveCompatibleAmmo() } ?: def.defaultAmmoKey
            val stats = composeStats(def, attachmentKeys, snap)
            val resolvedRounds = if (def.feedType == FeedType.BELT_FED_DIRECT) {
                0
            } else {
                (rounds ?: stats.magazineCapacity).coerceIn(0, stats.magazineCapacity + if (def.supportsChamberPlusOne) 1 else 0)
            }
            val stack = ItemStack(SfCombatItems.weaponItemOrTestFallback(), 1)
            stack.set(
                DataComponents.CUSTOM_NAME,
                Component.literal(def.displayName).withStyle(ChatFormatting.AQUA)
            )
            writeState(
                stack,
                PersistedGunState(
                    weaponKey = def.weaponKey,
                    ammoKey = resolvedAmmo,
                    rounds = resolvedRounds,
                    fireMode = def.supportedFireModes.first(),
                    attachmentKeys = attachmentKeys,
                    overheated = false,
                    instanceId = java.util.UUID.randomUUID().toString()
                )
            )
            return stack
        }

        fun isWeaponStack(stack: ItemStack): Boolean {
            if (stack.isEmpty) return false
            if (SfCombatItems.isRegistered) return stack.item is SfWeaponItem
            return stack.get(DataComponents.CUSTOM_DATA)?.copyTag()?.contains(KEY_ROOT) == true
        }

        fun readState(stack: ItemStack): PersistedGunState? {
            if (!isWeaponStack(stack)) return null
            val tag = stack.get(DataComponents.CUSTOM_DATA)?.copyTag()?.getCompound(KEY_ROOT)?.orElse(null)
                ?: return null
            val weaponKey = tag.getString(KEY_WEAPON).orElse("")
            if (weaponKey.isBlank()) return null
            val def = CombatRuntime.definitionRegistry.weapon(weaponKey)
            val ammoKey = tag.getString(KEY_AMMO).orElse("").ifBlank { def?.defaultAmmoKey ?: "" }
            val rounds = tag.getInt(KEY_ROUNDS).orElse(0).coerceAtLeast(0)
            val fireModeRaw = tag.getString(KEY_FIRE_MODE).orElse("")
            val fireMode = runCatching { FireMode.valueOf(fireModeRaw) }.getOrNull()
                ?: def?.supportedFireModes?.firstOrNull()
                ?: FireMode.SEMI
            val heat = tag.getDouble(KEY_HEAT).orElse(0.0).takeIf { it.isFinite() } ?: 0.0
            val heatAt = tag.getLong(KEY_HEAT_AT).orElse(Long.MIN_VALUE)
            val overheated = tag.getBoolean(KEY_OVERHEATED).orElse(false)
            val instanceId = tag.getString(KEY_INSTANCE_ID).orElse("")
            val attMap = linkedMapOf<AttachmentSlot, String>()
            val attTag = tag.getCompound(KEY_ATTACHMENTS).orElse(null)
            if (attTag != null) {
                for (slot in AttachmentSlot.entries) {
                    val key = attTag.getString(slot.name).orElse("")
                    if (key.isNotBlank()) attMap[slot] = key
                }
            }
            return PersistedGunState(weaponKey, ammoKey, rounds, fireMode, heat, heatAt, attMap, overheated, instanceId)
        }

        fun writeState(stack: ItemStack, state: PersistedGunState) {
            CustomData.update(DataComponents.CUSTOM_DATA, stack) { root ->
                val gunTag = CompoundTag().apply {
                    putString(KEY_WEAPON, state.weaponKey)
                    putString(KEY_AMMO, state.ammoKey)
                    putInt(KEY_ROUNDS, state.rounds.coerceAtLeast(0))
                    putString(KEY_FIRE_MODE, state.fireMode.name)
                    putDouble(KEY_HEAT, state.heat.takeIf { it.isFinite() } ?: 0.0)
                    putLong(KEY_HEAT_AT, state.lastHeatUpdatedMs)
                    putBoolean(KEY_OVERHEATED, state.overheated)
                    if (state.instanceId.isNotBlank()) {
                        putString(KEY_INSTANCE_ID, state.instanceId)
                    }
                    if (state.attachmentKeys.isNotEmpty()) {
                        val attTag = CompoundTag()
                        for ((slot, key) in state.attachmentKeys) {
                            attTag.putString(slot.name, key)
                        }
                        put(KEY_ATTACHMENTS, attTag)
                    }
                }
                root.put(KEY_ROOT, gunTag)
            }
        }

        fun composeStats(
            weapon: SfWeaponDefinition,
            attachmentKeys: Map<AttachmentSlot, String>,
            snap: CombatDefinitionRegistry.Snapshot = CombatRuntime.definitionRegistry.snapshot()
        ): ComposedWeaponStats {
            if (attachmentKeys.isEmpty()) return ComposedWeaponStats.compose(weapon, WeaponAttachments.EMPTY)
            val resolved = linkedMapOf<AttachmentSlot, SfAttachmentDefinition>()
            for ((slot, key) in attachmentKeys) {
                val att = snap.attachmentsByKey[key]
                if (att != null && att.slot == slot) {
                    resolved[slot] = att
                }
            }
            return ComposedWeaponStats.compose(weapon, WeaponAttachments(resolved))
        }
    }
}

/**
 * Server-side Polymer SF ammo core item (`suit:sf_ammo`, projected as `minecraft:iron_nugget`, stackable 64).
 */
class SfAmmoItem(properties: Properties) : SimplePolymerItem(properties, Items.IRON_NUGGET) {

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        val ammoKey = readAmmoKey(stack) ?: return
        val def = CombatRuntime.definitionRegistry.ammo(ammoKey)
        if (def != null) {
            val pelletInfo = if (def.pelletCount > 1) " (${def.pelletCount}펠릿)" else ""
            tooltip.add(
                Component.literal("피해 ${def.baseDamage}$pelletInfo | 관통 ${def.penetrationPower} | 방어무시 ${(def.armorIgnore * 100).toInt()}%")
                    .withStyle(ChatFormatting.GRAY)
            )
            if (def.isExplosive) {
                tooltip.add(
                    Component.literal("폭발 반경 ${def.explosionRadius}m | 폭발 피해 ${def.explosionDamage}")
                        .withStyle(ChatFormatting.GOLD)
                )
            }
        }
    }

    companion object {
        const val KEY_ROOT: String = "suit_ammo"
        const val KEY_AMMO: String = "ammo_key"
        const val MAX_STACK: Int = 64

        fun createStack(ammoKey: String, count: Int = 1): ItemStack {
            val def = requireNotNull(CombatRuntime.definitionRegistry.ammo(ammoKey)) { "Unknown ammo_key: $ammoKey" }
            val stack = ItemStack(SfCombatItems.ammoItemOrTestFallback(), count.coerceIn(1, MAX_STACK))
            stack.set(
                DataComponents.CUSTOM_NAME,
                Component.literal(def.displayName).withStyle(ChatFormatting.YELLOW)
            )
            CustomData.update(DataComponents.CUSTOM_DATA, stack) { root ->
                root.put(KEY_ROOT, CompoundTag().apply { putString(KEY_AMMO, def.ammoKey) })
            }
            return stack
        }

        fun readAmmoKey(stack: ItemStack): String? {
            if (stack.isEmpty) return null
            if (SfCombatItems.isRegistered && stack.item !is SfAmmoItem) return null
            val tag = stack.get(DataComponents.CUSTOM_DATA)?.copyTag()?.getCompound(KEY_ROOT)?.orElse(null)
                ?: return null
            return tag.getString(KEY_AMMO).orElse("").takeIf { it.isNotBlank() }
        }
    }
}

/**
 * Atomic server-thread [InventoryAmmoPort] over Minecraft player main inventory (`0 until 36`, `INV-CMB-004`).
 * Never drops excess rounds on the ground; rejects deposit atomically when capacity is insufficient.
 */
class PlayerInventoryAmmoPort(
    private val inventory: Inventory
) : InventoryAmmoPort {

    override fun countAvailable(ammoKey: String): Int {
        var total = 0
        for (slot in 0 until MAIN_SLOTS) {
            val stack = inventory.getItem(slot)
            if (SfAmmoItem.readAmmoKey(stack) == ammoKey) {
                total += stack.count
            }
        }
        return total
    }

    override fun consumeUpTo(ammoKey: String, maxRequested: Int): Int {
        if (maxRequested <= 0) return 0
        var remaining = maxRequested
        for (slot in 0 until MAIN_SLOTS) {
            if (remaining <= 0) break
            val stack = inventory.getItem(slot)
            if (SfAmmoItem.readAmmoKey(stack) == ammoKey) {
                val take = minOf(stack.count, remaining)
                stack.shrink(take)
                if (stack.isEmpty) {
                    inventory.setItem(slot, ItemStack.EMPTY)
                }
                remaining -= take
            }
        }
        val consumed = maxRequested - remaining
        if (consumed > 0) inventory.setChanged()
        return consumed
    }

    override fun canAccept(ammoKey: String, amount: Int): Boolean {
        if (amount <= 0) return true
        var existingRoom = 0
        var emptySlots = 0
        for (slot in 0 until MAIN_SLOTS) {
            val stack = inventory.getItem(slot)
            if (stack.isEmpty) {
                emptySlots += 1
            } else if (SfAmmoItem.readAmmoKey(stack) == ammoKey) {
                existingRoom += (stack.maxStackSize - stack.count).coerceAtLeast(0)
            }
            if (existingRoom >= amount) return true
        }
        val neededFromEmpty = amount - existingRoom
        if (neededFromEmpty <= 0) return true
        if (CombatRuntime.definitionRegistry.ammo(ammoKey) == null) return false
        return emptySlots * SfAmmoItem.MAX_STACK >= neededFromEmpty
    }

    override fun depositExact(ammoKey: String, amount: Int): Boolean {
        if (amount <= 0) return true
        if (!canAccept(ammoKey, amount)) return false
        var remaining = amount
        // First top up existing stacks of same ammoKey
        for (slot in 0 until MAIN_SLOTS) {
            if (remaining <= 0) break
            val stack = inventory.getItem(slot)
            if (!stack.isEmpty && SfAmmoItem.readAmmoKey(stack) == ammoKey) {
                val room = (stack.maxStackSize - stack.count).coerceAtLeast(0)
                val add = minOf(room, remaining)
                if (add > 0) {
                    stack.grow(add)
                    remaining -= add
                }
            }
        }
        // Then fill empty slots
        for (slot in 0 until MAIN_SLOTS) {
            if (remaining <= 0) break
            val stack = inventory.getItem(slot)
            if (stack.isEmpty) {
                val put = minOf(SfAmmoItem.MAX_STACK, remaining)
                inventory.setItem(slot, SfAmmoItem.createStack(ammoKey, put))
                remaining -= put
            }
        }
        inventory.setChanged()
        return remaining == 0
    }

    companion object {
        const val MAIN_SLOTS: Int = Inventory.INVENTORY_SIZE
    }
}

/**
 * Idempotent registry holder for `:suit-combat` Polymer items (`ADR-017`).
 */
object SfCombatItems {
    val SF_WEAPON_ID: Identifier = Identifier.parse("suit:sf_weapon")
    val SF_AMMO_ID: Identifier = Identifier.parse("suit:sf_ammo")

    @Volatile
    var isRegistered: Boolean = false
        private set

    lateinit var SF_WEAPON: SfWeaponItem
        private set

    lateinit var SF_AMMO: SfAmmoItem
        private set

    internal fun weaponItemOrTestFallback(): Item =
        if (isRegistered) SF_WEAPON else Items.IRON_HORSE_ARMOR

    internal fun ammoItemOrTestFallback(): Item =
        if (isRegistered) SF_AMMO else Items.IRON_NUGGET

    fun register() {
        if (isRegistered) return
        val weaponKey = ResourceKey.create(Registries.ITEM, SF_WEAPON_ID)
        SF_WEAPON = Registry.register(
            BuiltInRegistries.ITEM,
            weaponKey,
            SfWeaponItem(Item.Properties().setId(weaponKey).stacksTo(1))
        )
        val ammoKey = ResourceKey.create(Registries.ITEM, SF_AMMO_ID)
        SF_AMMO = Registry.register(
            BuiltInRegistries.ITEM,
            ammoKey,
            SfAmmoItem(Item.Properties().setId(ammoKey).stacksTo(SfAmmoItem.MAX_STACK))
        )
        isRegistered = true
    }
}
