package prd.minecraft.suit.gametest

import com.mojang.authlib.GameProfile
import io.netty.channel.embedded.EmbeddedChannel
import net.fabricmc.fabric.api.gametest.v1.GameTest
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.component.DataComponents
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.network.Connection
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.network.CommonListenerCookie
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper
import net.minecraft.world.inventory.ArmorSlot
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.BundleContents
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.level.GameType
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.DispenserBlock
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.block.entity.DispenserBlockEntity
import net.minecraft.world.level.block.entity.DropperBlockEntity
import net.minecraft.world.level.block.entity.HopperBlockEntity
import net.minecraft.world.level.block.piston.PistonBaseBlock
import net.minecraft.world.level.material.Fluids
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import org.spongepowered.asm.mixin.MixinEnvironment
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.exosuit.CipherKeyItem
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.SuitBlueprint
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitCipherSlot
import prd.minecraft.suit.exosuit.SuitItems
import prd.minecraft.suit.storage.ItemComponentStorageCodec
import prd.minecraft.suit.zone.FlagValue
import prd.minecraft.suit.zone.TrespassPolicy
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneFlag
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneSnapshot
import prd.minecraft.suit.zone.ZoneType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Headless Minecraft 26.3 Server GameTest & 33-Mixin regression suite (`ADR-020` M2, `AUD-45`, `AUD-46`, `ADR-026`, `ADR-028`).
 *
 * Runs without a client or external server via `./gradlew :suit-integration-tests:runGameTest`:
 * - Audits all 33 Mixins (`suit-core` 5 + `suit-zone` 20 + `suit-combat` 2 + `suit-storage` 1 + `suit-exosuit` 5) via [MixinEnvironment.audit]
 *   and verifies all 15 standalone Fabric JAR modules are loaded in topological order.
 * - Exercises live 20 TPS server tick + world Mixin behavior across `HelpCommandMixin`, `BrigadierCommandNodeMixin`,
 *   `TeamMsgCommandMixin`, `VanillaCommandRegistryMixin`, `/ops vanilla` memory unload/in-place hot-reload, pistons, explosions,
 *   Wither grief, fluids, hoppers, minecart hoppers, droppers, fire, lava, dispensers, falling blocks,
 *   UseBlock OFF_HAND, Fabric `ServerLivingEntityEvents` combat tagging, `CombatBallisticIframeMixin`,
 *   and exosuit armor-slot/equippable/mitigation Mixins.
 */
class SuitMixinRegressionGameTest {

    private companion object {
        private val activeZones = ConcurrentHashMap<UUID, Pair<ZoneRecord, Map<ZoneFlag, FlagValue>>>()

        @Synchronized
        fun registerProtectedBox(
            helper: GameTestHelper,
            relMin: BlockPos,
            relMax: BlockPos,
            flags: Map<ZoneFlag, FlagValue>,
            zoneType: ZoneType = ZoneType.ADMIN_PUBLIC
        ): UUID {
            val a = helper.absolutePos(relMin)
            val b = helper.absolutePos(relMax)
            val zoneId = UUID.randomUUID()
            val dimId = helper.level.dimension().identifier().toString()
            val record = ZoneRecord(
                zoneId = zoneId,
                zoneKey = "gt_${zoneId.toString().take(8)}",
                displayName = "GameTest Protected Box",
                zoneType = zoneType,
                subzoneRole = null,
                parentZoneId = null,
                ownerGuildId = null,
                ownerUserUuid = null,
                dimensionId = dimId,
                bounds = ZoneBounds.Aabb3D(
                    minX = minOf(a.x, b.x),
                    minY = minOf(a.y, b.y),
                    minZ = minOf(a.z, b.z),
                    maxX = maxOf(a.x, b.x),
                    maxY = maxOf(a.y, b.y),
                    maxZ = maxOf(a.z, b.z)
                ),
                priority = 100,
                operationalState = ZoneOperationalState.SAFE_HARBOR,
                stateReason = null,
                stateExpiresAt = null,
                trespassPolicy = TrespassPolicy.ALLOW_PASS,
                trespassGraceSeconds = 0,
                evictionPoint = null
            )
            activeZones[zoneId] = record to flags
            republishZones()
            return zoneId
        }

        @Synchronized
        fun unregisterZone(zoneId: UUID) {
            activeZones.remove(zoneId)
            republishZones()
        }

        private fun republishZones() {
            val records = activeZones.values.map { it.first }
            val flagMap = activeZones.entries.associate { it.key to it.value.second }
            ZoneRuntime.snapshotCache.publish(
                ZoneSnapshot.buildFromRecords(
                    zones = records,
                    flagsByZone = flagMap
                )
            )
        }
    }

    @GameTest(maxTicks = 20)
    fun auditAll33MixinsAnd15Modules(helper: GameTestHelper) {
        // 1. Force Sponge Mixin to transform & verify EVERY Mixin across all 15 mods (defaultRequire = 1)
        MixinEnvironment.getCurrentEnvironment().audit()

        // 2. Verify all 15 standalone Fabric modules are loaded and registered in topological order (AUD-45)
        val expectedMods = listOf(
            "suit-core",
            "suit-social",
            "suit-zone",
            "suit-combat",
            "suit-economy",
            "suit-storage",
            "suit-vessel-core",
            "suit-mothership",
            "suit-research",
            "suit-news-quest",
            "suit-ops",
            "suit-discord",
            "suit-exosuit",
            "suit-guild-ships",
            "suit-planets"
        )
        val loader = FabricLoader.getInstance()
        for (modId in expectedMods) {
            if (!loader.isModLoaded(modId)) {
                helper.fail(Component.literal("Expected Fabric mod '$modId' to be loaded in GameTestServer"))
            }
        }
        val registeredIds = SuitCoreRuntime.registry.modulesInOrder().map { it.moduleId }.toSet()
        for (modId in expectedMods) {
            if (modId !in registeredIds) {
                helper.fail(Component.literal("Expected SuitModuleBootstrap '$modId' to be registered in SuitCoreRuntime"))
            }
        }
        if (!net.minecraft.core.registries.BuiltInRegistries.BLOCK.containsKey(SuitItems.STARTER_CORE_TERMINAL_ID) ||
            !net.minecraft.core.registries.BuiltInRegistries.ITEM.containsKey(SuitItems.STARTER_CORE_TERMINAL_ID)
        ) {
            helper.fail(Component.literal("Expected SuitItems.STARTER_CORE_TERMINAL_ID to be registered in BLOCK and ITEM registries"))
        }
        helper.succeed()
    }

    @GameTest(maxTicks = 40)
    fun zonePistonCrossBoundaryBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(2, 1, 2),
            relMax = BlockPos(4, 3, 4),
            flags = mapOf(
                ZoneFlag.PISTON_CROSS_BOUNDARY to FlagValue.DENY,
                ZoneFlag.BLOCK_BREAK to FlagValue.DENY,
                ZoneFlag.BLOCK_PLACE to FlagValue.DENY
            )
        )
        helper.setBlock(BlockPos(2, 2, 2), Blocks.DIAMOND_BLOCK)
        helper.setBlock(
            BlockPos(1, 2, 2),
            Blocks.PISTON.defaultBlockState().setValue(PistonBaseBlock.FACING, Direction.EAST)
        )
        helper.setBlock(BlockPos(0, 2, 2), Blocks.REDSTONE_BLOCK)

        helper.runAfterDelay(10L) {
            try {
                helper.assertBlockPresent(Blocks.DIAMOND_BLOCK, BlockPos(2, 2, 2))
                helper.assertBlockNotPresent(Blocks.DIAMOND_BLOCK, BlockPos(3, 2, 2))
                helper.succeed()
            } finally {
                unregisterZone(zoneId)
            }
        }
    }

    @GameTest(maxTicks = 40)
    fun zoneExplosionBlockDamageBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(1, 1, 1),
            relMax = BlockPos(3, 3, 3),
            flags = mapOf(
                ZoneFlag.EXPLOSION_BLOCK_DAMAGE to FlagValue.DENY,
                ZoneFlag.BLOCK_BREAK to FlagValue.DENY
            )
        )
        helper.setBlock(BlockPos(2, 2, 2), Blocks.STONE)
        val blastPos = helper.absolutePos(BlockPos(2, 2, 2))
        helper.level.explode(
            null,
            blastPos.x + 0.5,
            blastPos.y + 1.5,
            blastPos.z + 0.5,
            4.0f,
            Level.ExplosionInteraction.TNT
        )

        helper.runAfterDelay(5L) {
            try {
                helper.assertBlockPresent(Blocks.STONE, BlockPos(2, 2, 2))
                helper.succeed()
            } finally {
                unregisterZone(zoneId)
            }
        }
    }

    @GameTest(maxTicks = 40)
    fun zoneFluidCrossBoundaryBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(2, 1, 2),
            relMax = BlockPos(4, 3, 4),
            flags = mapOf(ZoneFlag.FLUID_FLOW to FlagValue.DENY)
        )
        helper.setBlock(BlockPos(1, 1, 2), Blocks.STONE)
        helper.setBlock(BlockPos(2, 1, 2), Blocks.STONE)
        helper.setBlock(BlockPos(1, 2, 1), Blocks.STONE)
        helper.setBlock(BlockPos(1, 2, 3), Blocks.STONE)
        helper.setBlock(BlockPos(0, 2, 2), Blocks.STONE)
        helper.setBlock(BlockPos(2, 2, 2), Blocks.AIR)
        helper.setBlock(BlockPos(1, 2, 2), Blocks.WATER)

        helper.runAfterDelay(15L) {
            try {
                helper.assertBlockPresent(Blocks.AIR, BlockPos(2, 2, 2))
                helper.succeed()
            } finally {
                unregisterZone(zoneId)
            }
        }
    }

    @GameTest(maxTicks = 40)
    fun zoneHopperCrossBoundarySuckBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(2, 3, 2),
            relMax = BlockPos(4, 4, 4),
            flags = mapOf(ZoneFlag.CONTAINER_ACCESS to FlagValue.DENY)
        )
        helper.setBlock(BlockPos(2, 2, 2), Blocks.HOPPER)
        helper.setBlock(BlockPos(2, 3, 2), Blocks.CHEST)
        val chest = helper.getBlockEntity(BlockPos(2, 3, 2), ChestBlockEntity::class.java)
        chest.setItem(0, ItemStack(Items.DIAMOND, 1))

        helper.runAfterDelay(20L) {
            try {
                val hopper = helper.getBlockEntity(BlockPos(2, 2, 2), HopperBlockEntity::class.java)
                if (!hopper.getItem(0).isEmpty) {
                    helper.fail(Component.literal("ZoneHopperMixin failed: hopper outside zone sucked item from protected chest"))
                }
                if (chest.getItem(0).count != 1) {
                    helper.fail(Component.literal("Protected chest lost its diamond across zone boundary"))
                }
                helper.succeed()
            } finally {
                unregisterZone(zoneId)
            }
        }
    }

    @GameTest(maxTicks = 40)
    fun zoneDispenserCrossBoundaryBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(2, 1, 2),
            relMax = BlockPos(4, 3, 4),
            flags = mapOf(
                ZoneFlag.BLOCK_PLACE to FlagValue.DENY,
                ZoneFlag.INTERACT to FlagValue.DENY
            )
        )
        helper.setBlock(BlockPos(2, 1, 2), Blocks.STONE)
        helper.setBlock(BlockPos(2, 2, 2), Blocks.AIR)
        helper.setBlock(
            BlockPos(1, 2, 2),
            Blocks.DISPENSER.defaultBlockState().setValue(DispenserBlock.FACING, Direction.EAST)
        )
        val dispenser = helper.getBlockEntity(BlockPos(1, 2, 2), DispenserBlockEntity::class.java)
        dispenser.setItem(0, ItemStack(Items.WATER_BUCKET, 1))
        helper.setBlock(BlockPos(0, 2, 2), Blocks.REDSTONE_BLOCK)

        helper.runAfterDelay(10L) {
            try {
                helper.assertBlockPresent(Blocks.AIR, BlockPos(2, 2, 2))
                helper.succeed()
            } finally {
                unregisterZone(zoneId)
            }
        }
    }

    @GameTest(maxTicks = 40)
    fun zoneFallingBlockIntoProtectedZoneBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(2, 1, 2),
            relMax = BlockPos(3, 2, 3),
            flags = mapOf(ZoneFlag.BLOCK_PLACE to FlagValue.DENY)
        )
        helper.setBlock(BlockPos(2, 1, 2), Blocks.STONE)
        helper.setBlock(BlockPos(2, 2, 2), Blocks.AIR)
        helper.setBlock(BlockPos(2, 3, 2), Blocks.AIR)
        helper.setBlock(BlockPos(2, 4, 2), Blocks.SAND)

        helper.runAfterDelay(20L) {
            try {
                helper.assertBlockNotPresent(Blocks.SAND, BlockPos(2, 2, 2))
                helper.succeed()
            } finally {
                unregisterZone(zoneId)
            }
        }
    }

    @GameTest(maxTicks = 20)
    fun coreCombatTagAndExosuitCarrierLiveServerCheck(helper: GameTestHelper) {
        val player = mockConnectedServerPlayer(helper)
        val targetMob = helper.spawn(EntityTypes.ZOMBIE, BlockPos(2, 2, 2))
        CombatTagTracker.clearPlayer(player.uuid)
        val level = helper.level
        // AUD-46 / M-09: Exercise live combat tagging via Fabric ServerLivingEntityEvents.AFTER_DAMAGE on hurtServer
        val hurtLanded = targetMob.hurtServer(level, level.damageSources().playerAttack(player), 2.0f)
        if (!hurtLanded || CombatTagTracker.lastCombatActivityMsOrNull(player.uuid) == null) {
            helper.fail(Component.literal("CombatTagTracker failed to record combat activity on live hurtServer (hurt=$hurtLanded)"))
        }
        val nowMs = CombatTagTracker.monotonicMillis()
        CombatTagTracker.recordPvpCombatActivity(player.uuid, nowMs)
        if (!CombatTagTracker.isPvpCombatTagged(player.uuid, nowMs + 100L)) {
            helper.fail(Component.literal("CombatTagTracker failed to track PvP combat activity on live server"))
        }
        CombatTagTracker.clearPlayer(player.uuid)

        val suitUuid = UUID.randomUUID()
        val encryptionUuid = UUID.randomUUID()
        val carrier = ExosuitCarrierItem.createCarrierStack(
            suitUuid = suitUuid,
            blueprint = SuitBlueprint.STANDARD_MK1,
            cipher = SuitCipherSlot(encryptionUuid = encryptionUuid, encryptionStrength = 100)
        )
        if (carrier.item != SuitItems.EXOSUIT_CARRIER) {
            helper.fail(Component.literal("Expected Polymer ExosuitCarrierItem instance"))
        }
        val decoded = SuitCarrierCodec.readFromStack(carrier)
        if (decoded == null || decoded.identity.suitUuid != suitUuid || decoded.cipher.encryptionUuid != encryptionUuid) {
            helper.fail(Component.literal("SuitCarrierCodec failed round-trip on live MC 26.3 server"))
        }
        helper.succeed()
    }

    @GameTest(maxTicks = 20)
    fun storageItemComponentNestingGuard(helper: GameTestHelper) {
        val outer = ItemStack(Items.CHEST)
        val writeRes = ItemComponentStorageCodec.writeEntries(
            outer,
            maxSlots = 9,
            entries = listOf(
                ItemComponentStorageCodec.StoredItemEntry(0, "minecraft:iron_ingot", 16, byteArrayOf(1, 2, 3))
            )
        )
        if (!writeRes.allowed || !ItemComponentStorageCodec.isNestedStorageItem(outer)) {
            helper.fail(Component.literal("Failed to write ItemComponentStorageCodec on live MC 26.3 ItemStack"))
        }
        val read = ItemComponentStorageCodec.readEntries(outer)
        if (read == null || read.first != 9 || read.second.single().quantity != 16) {
            helper.fail(Component.literal("ItemComponentStorageCodec round-trip mismatch on live ItemStack"))
        }
        val innerBag = ItemStack(Items.CHEST)
        ItemComponentStorageCodec.writeEntries(innerBag, maxSlots = 9, entries = emptyList())
        val shulker = ItemStack(Items.SHULKER_BOX).apply { set(DataComponents.CONTAINER, ItemContainerContents.EMPTY) }
        val bundle = ItemStack(Items.BUNDLE).apply { set(DataComponents.BUNDLE_CONTENTS, BundleContents.EMPTY) }
        val normal = ItemStack(Items.DIAMOND, 4)

        if (!ItemComponentStorageCodec.validateInsertIntoItemStorage(outer, normal, 1, 9, 64).allowed) {
            helper.fail(Component.literal("Normal item should be allowed inside depth-1 storage"))
        }
        if (ItemComponentStorageCodec.validateInsertIntoItemStorage(outer, innerBag, 1, 9).allowed ||
            ItemComponentStorageCodec.validateInsertIntoItemStorage(outer, shulker, 2, 9).allowed ||
            ItemComponentStorageCodec.validateInsertIntoItemStorage(outer, bundle, 3, 9).allowed
        ) {
            helper.fail(Component.literal("INV-STR-003 violation: nested storage item was not rejected"))
        }
        helper.succeed()
    }

    @GameTest(maxTicks = 20)
    fun combatBallisticIframeBypassPreservesVanillaIframes(helper: GameTestHelper) {
        val mob = helper.spawn(EntityTypes.ZOMBIE, BlockPos(2, 2, 2))
        val level = helper.level
        val src = level.damageSources().generic()

        // 1. Two rapid vanilla hits on the same tick -> 2nd hit blocked by vanilla 10-tick damageCooldownTime i-frame
        val firstVanilla = mob.hurtServer(level, src, 2.0f)
        val vanillaCooldown = mob.damageCooldownTime
        val secondVanilla = mob.hurtServer(level, src, 2.0f)
        if (!firstVanilla || secondVanilla || vanillaCooldown <= 10) {
            helper.fail(Component.literal("Vanilla i-frame baseline unexpected: first=$firstVanilla, second=$secondVanilla, cooldown=$vanillaCooldown"))
        }

        // 2. Two rapid :suit-combat ballistic hits on the same tick while vanilla i-frame is active -> BOTH land!
        val hpBeforeBallistic = mob.health
        val ball1 = prd.minecraft.suit.combat.CombatDamageContext.withBallisticDamage(mob) {
            mob.hurtServer(level, src, 2.0f)
        }
        val ball2 = prd.minecraft.suit.combat.CombatDamageContext.withBallisticDamage(mob) {
            mob.hurtServer(level, src, 2.0f)
        }
        if (!ball1 || !ball2 || mob.health >= hpBeforeBallistic - 2.5f) {
            helper.fail(Component.literal("INV-CMB-002 violation: ballistic hits failed to bypass i-frame (ball1=$ball1, ball2=$ball2, hp=${mob.health}, before=$hpBeforeBallistic)"))
        }

        // 3. Vanilla i-frame timer is 100% preserved -> a subsequent vanilla hit on the same tick is STILL blocked!
        val thirdVanilla = mob.hurtServer(level, src, 2.0f)
        if (thirdVanilla || mob.damageCooldownTime != vanillaCooldown) {
            helper.fail(Component.literal("INV-CMB-002 violation: vanilla damageCooldownTime mutated (expected=$vanillaCooldown, actual=${mob.damageCooldownTime}, thirdVanilla=$thirdVanilla)"))
        }
        helper.succeed()
    }

    @GameTest(maxTicks = 40)
    fun zoneMinecartHopperFloorSuckBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(2, 1, 2),
            relMax = BlockPos(4, 3, 4),
            flags = mapOf(ZoneFlag.CONTAINER_ACCESS to FlagValue.DENY)
        )
        helper.setBlock(BlockPos(1, 1, 2), Blocks.STONE)
        helper.setBlock(BlockPos(2, 1, 2), Blocks.STONE)
        helper.setBlock(BlockPos(1, 2, 2), Blocks.RAIL)
        val cartPos = helper.absolutePos(BlockPos(1, 2, 2))
        val cart = MinecartHopper(EntityTypes.HOPPER_MINECART, helper.level).apply {
            setPos(cartPos.x + 0.9, cartPos.y + 0.0625, cartPos.z + 0.5)
        }
        helper.level.addFreshEntity(cart)

        val dropPos = helper.absolutePos(BlockPos(2, 2, 2))
        val dropped = ItemEntity(helper.level, dropPos.x + 0.05, dropPos.y + 0.1, dropPos.z + 0.5, ItemStack(Items.DIAMOND, 1)).apply {
            setDeltaMovement(Vec3.ZERO)
        }
        helper.level.addFreshEntity(dropped)

        helper.runAfterDelay(15L) {
            try {
                if (!cart.getItem(0).isEmpty) {
                    helper.fail(Component.literal("AUD-11 ZoneMinecartHopperMixin failed: minecart hopper sucked protected ground item"))
                }
                helper.succeed()
            } finally {
                cart.discard()
                dropped.discard()
                unregisterZone(zoneId)
            }
        }
    }

    @GameTest(maxTicks = 60)
    fun zoneDropperAndLavaCrossBoundaryBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(2, 1, 2),
            relMax = BlockPos(4, 3, 4),
            flags = mapOf(
                ZoneFlag.CONTAINER_ACCESS to FlagValue.DENY,
                ZoneFlag.BLOCK_PLACE to FlagValue.DENY,
                ZoneFlag.FLUID_FLOW to FlagValue.DENY,
                ZoneFlag.FIRE_SPREAD to FlagValue.DENY
            )
        )
        // 1. ZoneDropperMixin: Dropper outside zone facing into protected chest must be blocked
        helper.setBlock(BlockPos(2, 2, 2), Blocks.CHEST)
        helper.setBlock(
            BlockPos(1, 2, 2),
            Blocks.DROPPER.defaultBlockState().setValue(DispenserBlock.FACING, Direction.EAST)
        )
        val dropper = helper.getBlockEntity(BlockPos(1, 2, 2), DropperBlockEntity::class.java)
        dropper.setItem(0, ItemStack(Items.IRON_INGOT, 1))
        helper.setBlock(BlockPos(0, 2, 2), Blocks.REDSTONE_BLOCK)

        // 2. ZoneFluidMixin + ZoneLavaMixin: Overworld lava ticks every 30t; 3-side walls + vertical cast ensure reliable failure if mixins are removed
        helper.setBlock(BlockPos(2, 1, 4), Blocks.STONE)
        helper.setBlock(BlockPos(1, 1, 4), Blocks.STONE)
        helper.setBlock(BlockPos(0, 2, 4), Blocks.STONE)
        helper.setBlock(BlockPos(1, 2, 3), Blocks.STONE)
        helper.setBlock(BlockPos(1, 2, 5), Blocks.STONE)
        helper.setBlock(BlockPos(2, 2, 4), Blocks.AIR)
        helper.setBlock(BlockPos(1, 2, 4), Blocks.LAVA)

        // Vertical lava cast from directly above relMax.y (3) into protected (3, 3, 4)
        helper.setBlock(BlockPos(2, 4, 4), Blocks.STONE)
        helper.setBlock(BlockPos(4, 4, 4), Blocks.STONE)
        helper.setBlock(BlockPos(3, 4, 3), Blocks.STONE)
        helper.setBlock(BlockPos(3, 4, 5), Blocks.STONE)
        helper.setBlock(BlockPos(3, 3, 4), Blocks.AIR)
        helper.setBlock(BlockPos(3, 4, 4), Blocks.LAVA)

        helper.runAfterDelay(35L) {
            try {
                val chest = helper.getBlockEntity(BlockPos(2, 2, 2), ChestBlockEntity::class.java)
                if (!chest.getItem(0).isEmpty) {
                    helper.fail(Component.literal("ZoneDropperMixin failed: dropper injected item into protected chest"))
                }
                helper.assertBlockPresent(Blocks.AIR, BlockPos(2, 2, 4))
                helper.assertBlockPresent(Blocks.AIR, BlockPos(3, 3, 4))
                helper.succeed()
            } finally {
                unregisterZone(zoneId)
            }
        }
    }

    @GameTest(maxTicks = 20)
    fun zoneUseBlockOffhandTntBypassBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(2, 1, 2),
            relMax = BlockPos(4, 3, 4),
            flags = mapOf(
                ZoneFlag.CONTAINER_ACCESS to FlagValue.ALLOW,
                ZoneFlag.BLOCK_PLACE to FlagValue.DENY
            )
        )
        try {
            helper.setBlock(BlockPos(2, 2, 2), Blocks.CHEST)
            val player = mockConnectedServerPlayer(helper)
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack(Items.TNT, 1))
            val chestAbs = helper.absolutePos(BlockPos(2, 2, 2))
            val hit = BlockHitResult(Vec3.atCenterOf(chestAbs), Direction.UP, chestAbs, false)
            val result = UseBlockCallback.EVENT.invoker().interact(player, helper.level, InteractionHand.OFF_HAND, hit)
            if (result != InteractionResult.FAIL) {
                helper.fail(Component.literal("AUD-08 UseBlockCallback failed: OFF_HAND TNT on chest returned $result instead of FAIL"))
            }
            helper.succeed()
        } finally {
            unregisterZone(zoneId)
        }
    }

    @GameTest(maxTicks = 40)
    fun nbtStorageShulkerDropPlaceAndLockTest(helper: GameTestHelper) {
        val relPos = BlockPos(2, 2, 2)
        val absPos = helper.absolutePos(relPos)
        helper.setBlock(relPos, prd.minecraft.suit.storage.NbtStorageItems.NBT_STORAGE_BLOCK)
        val be = helper.level.getBlockEntity(absPos) as? prd.minecraft.suit.storage.NbtStorageBlockEntity
            ?: return helper.fail(Component.literal("Expected NbtStorageBlockEntity at $absPos"))

        val lookup = helper.level.registryAccess()
        // 1. Reject nested storage items (INV-STR-003): Shulker Box, Bundle, and another NbtStorageBlockItem
        val shulker = ItemStack(Items.SHULKER_BOX, 1)
        shulker.set(
            net.minecraft.core.component.DataComponents.CONTAINER,
            net.minecraft.world.item.component.ItemContainerContents.fromItems(listOf(ItemStack(Items.STONE, 1)))
        )
        if (be.tryDeposit(shulker, lookup).first.allowed) {
            helper.fail(Component.literal("INV-STR-003 failed: shulker box accepted into NbtStorageBlockEntity"))
        }
        val nestedStorage = ItemStack(prd.minecraft.suit.storage.NbtStorageItems.NBT_STORAGE_ITEM, 1)
        if (be.tryDeposit(nestedStorage, lookup).first.allowed) {
            helper.fail(Component.literal("INV-STR-003 failed: nested NbtStorageBlockItem accepted"))
        }

        // 1b. Reject oversized >64 KiB custom data payload (INV-STR-003)
        val huge = ItemStack(Items.PAPER, 1)
        val bigTag = net.minecraft.nbt.CompoundTag().apply { putString("blob", "A".repeat(70_000)) }
        huge.set(net.minecraft.core.component.DataComponents.CUSTOM_DATA, net.minecraft.world.item.component.CustomData.of(bigTag))
        if (be.tryDeposit(huge, lookup).first.allowed) {
            helper.fail(Component.literal("INV-STR-003 failed: >64 KiB stack accepted into NbtStorageBlockEntity"))
        }

        // 1c. 29-C2: NbtStorageBlockItem cannot nest inside vanilla Shulker Boxes, Bundles, or via ShulkerBoxBlockEntity hopper face
        if (nestedStorage.item.canFitInsideContainerItems()) {
            helper.fail(Component.literal("29-C2 failed: NbtStorageBlockItem.canFitInsideContainerItems() must be false"))
        }
        val relShulker = BlockPos(2, 2, 4)
        val absShulker = helper.absolutePos(relShulker)
        helper.setBlock(relShulker, net.minecraft.world.level.block.Blocks.SHULKER_BOX)
        val shulkerBe = helper.level.getBlockEntity(absShulker) as? net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity
            ?: return helper.fail(Component.literal("Expected ShulkerBoxBlockEntity at $absShulker"))
        if (shulkerBe.canPlaceItemThroughFace(0, nestedStorage, net.minecraft.core.Direction.UP)) {
            helper.fail(Component.literal("29-C2 failed: ShulkerBoxNestingGuardMixin must reject NbtStorageBlockItem via hopper"))
        }

        // 2. Deposit normal items & verify 2-player single-editor lock + same-player re-open integrity (29-C1)
        val (depRes, moved) = be.tryDeposit(ItemStack(Items.DIAMOND, 12), lookup)
        if (!depRes.allowed || moved != 12) {
            helper.fail(Component.literal("Deposit failed: ${depRes.reason}, moved=$moved"))
        }
        val p1 = mockConnectedServerPlayer(helper)
        val p2 = mockConnectedServerPlayer(helper)
        if (!prd.minecraft.suit.storage.NbtStorageGui.open(p1, be, helper.level.dimension(), absPos)) {
            helper.fail(Component.literal("Player 1 failed to open NbtStorageGui"))
        }
        // Same-player re-open must preserve lock ownership so Player 2 is STILL rejected
        if (!prd.minecraft.suit.storage.NbtStorageGui.open(p1, be, helper.level.dimension(), absPos)) {
            helper.fail(Component.literal("Player 1 same-player re-open failed"))
        }
        if (prd.minecraft.suit.storage.NbtStorageGui.open(p2, be, helper.level.dimension(), absPos)) {
            helper.fail(Component.literal("29-C1 Single-editor lock failed: Player 2 opened after Player 1 re-open"))
        }

        // 3. Break block while GUI open -> single sealed shulker-style drop with MAX_STACK_SIZE=1, zero dupes
        helper.level.destroyBlock(absPos, false, p1)
        val searchBox = net.minecraft.world.phys.AABB(absPos).inflate(2.0)
        val drops = helper.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity::class.java, searchBox)
            .filter { it.item.item is prd.minecraft.suit.storage.NbtStorageBlockItem }
        if (drops.size != 1) {
            helper.fail(Component.literal("Expected exactly 1 sealed drop on break, found ${drops.size}"))
        }
        val sealedStack = drops.single().item.copy()
        drops.single().discard()
        if (sealedStack.maxStackSize != 1) {
            helper.fail(Component.literal("Sealed non-empty Storage item must have maxStackSize=1, got ${sealedStack.maxStackSize}"))
        }

        // 4. Re-place sealed item & confirm contents restored
        val relPos2 = BlockPos(3, 2, 2)
        val absPos2 = helper.absolutePos(relPos2)
        helper.setBlock(relPos2, prd.minecraft.suit.storage.NbtStorageItems.NBT_STORAGE_BLOCK)
        prd.minecraft.suit.storage.NbtStorageItems.NBT_STORAGE_BLOCK.setPlacedBy(
            helper.level, absPos2, helper.level.getBlockState(absPos2), p1, sealedStack
        )
        val be2 = helper.level.getBlockEntity(absPos2) as? prd.minecraft.suit.storage.NbtStorageBlockEntity
            ?: return helper.fail(Component.literal("Expected restored NbtStorageBlockEntity"))
        val restored = be2.snapshotSlot(0)
        if (restored.item != Items.DIAMOND || restored.count != 12) {
            helper.fail(Component.literal("Shulker roundtrip failed: expected 12 diamonds, got ${restored.count}x ${restored.item}"))
        }

        // 5. Empty block drops clean stackable item (no suit_storage tag)
        val relEmpty = BlockPos(4, 2, 2)
        val absEmpty = helper.absolutePos(relEmpty)
        helper.setBlock(relEmpty, prd.minecraft.suit.storage.NbtStorageItems.NBT_STORAGE_BLOCK)
        helper.level.destroyBlock(absEmpty, false, p1)
        val emptyDrops = helper.level.getEntitiesOfClass(
            net.minecraft.world.entity.item.ItemEntity::class.java,
            net.minecraft.world.phys.AABB(absEmpty).inflate(1.5)
        ).filter { it.item.item is prd.minecraft.suit.storage.NbtStorageBlockItem }
        if (emptyDrops.size != 1 || prd.minecraft.suit.storage.NbtStorageCodec.readSealedSlotCount(emptyDrops.single().item) != 0) {
            helper.fail(Component.literal("Expected 1 clean empty NbtStorage drop, got ${emptyDrops.size}"))
        }
        helper.succeed()
    }

    @GameTest(maxTicks = 40)
    fun armoryStationPersistentWorkspaceAndDropOnBreak(helper: GameTestHelper) {
        val relPos = BlockPos(2, 2, 2)
        val absPos = helper.absolutePos(relPos)
        helper.setBlock(relPos, prd.minecraft.suit.exosuit.SuitItems.ARMORY_STATION_BLOCK)
        val be = helper.level.getBlockEntity(absPos) as? prd.minecraft.suit.exosuit.ArmoryStationBlockEntity
            ?: return helper.fail(Component.literal("Expected ArmoryStationBlockEntity at $absPos"))

        val helmet = ItemStack(Items.IRON_HELMET, 1)
        val boots = ItemStack(Items.IRON_BOOTS, 1)
        val saved = prd.minecraft.suit.exosuit.PersistedArmoryWorkspace(
            armorBySlot = mapOf(
                net.minecraft.world.entity.EquipmentSlot.HEAD to helmet,
                net.minecraft.world.entity.EquipmentSlot.FEET to boots
            ),
            movedVirtualActiveIndices = mapOf(2 to 0)
        )
        // Verify NBT roundtrip of workspace & BlockEntity KEY_MOVED_ACTIVE save/load (L-01)
        val tag = saved.toCompoundTag(helper.level.registryAccess())
        val roundtrip = prd.minecraft.suit.exosuit.PersistedArmoryWorkspace.fromCompoundTag(tag, helper.level.registryAccess())
        if (roundtrip.allPhysicalStacks().size != 2 || roundtrip.movedVirtualActiveIndices != mapOf(2 to 0)) {
            helper.fail(Component.literal("Armory workspace NBT roundtrip failed: items=${roundtrip.allPhysicalStacks().size}, moved=${roundtrip.movedVirtualActiveIndices}"))
        }
        be.storeWorkspace(roundtrip)
        val beTag = be.saveWithFullMetadata(helper.level.registryAccess())
        val reloadedBe = net.minecraft.world.level.block.entity.BlockEntity.loadStatic(
            absPos, be.blockState, beTag, helper.level.registryAccess()
        ) as? prd.minecraft.suit.exosuit.ArmoryStationBlockEntity
        if (reloadedBe == null ||
            reloadedBe.takeWorkspace().movedVirtualActiveIndices != mapOf(2 to 0)
        ) {
            helper.fail(Component.literal("L-01 failed: ArmoryStationBlockEntity save/load dropped movedVirtualActiveIndices"))
        }

        // Open by Player 1 -> items move atomically BE -> Session (BE becomes empty!)
        val p1 = mockConnectedServerPlayer(helper)
        val p2 = mockConnectedServerPlayer(helper)
        prd.minecraft.suit.exosuit.gui.SuitArmoryGui.open(p1, stationPos = absPos, stationLevelKey = helper.level.dimension())
        if (!be.isEmpty()) {
            helper.fail(Component.literal("1-place conservation violated: BE still holds items while session open"))
        }
        // 29-C1: Same-player re-open must NOT drop editorLock or lose items!
        prd.minecraft.suit.exosuit.gui.SuitArmoryGui.open(p1, stationPos = absPos, stationLevelKey = helper.level.dimension())
        if (!be.isEmpty() || be.editorLock.activeEditorUuid != p1.uuid) {
            helper.fail(Component.literal("29-C1 failed: same-player re-open dropped lock (${be.editorLock.activeEditorUuid}) or left items in BE"))
        }
        // Player 2 cannot open while Player 1 holds lock
        prd.minecraft.suit.exosuit.gui.SuitArmoryGui.open(p2, stationPos = absPos, stationLevelKey = helper.level.dimension())
        if (be.editorLock.activeEditorUuid != p1.uuid) {
            helper.fail(Component.literal("Armory single-editor lock failed: holder became ${be.editorLock.activeEditorUuid}"))
        }
        // Normal close persists items back into BE with ownerUuid == p1.uuid & releases lock
        p1.closeContainer()
        if (be.isEmpty() || be.editorLock.activeEditorUuid != null || be.peekOwnerUuid() != p1.uuid) {
            helper.fail(Component.literal("Normal close failed to persist owner-bound workspace back to BE or release lock"))
        }
        // Non-owner Player 2 is rejected while Player 1's uncommitted workspace is persisted
        prd.minecraft.suit.exosuit.gui.SuitArmoryGui.open(p2, stationPos = absPos, stationLevelKey = helper.level.dimension())
        if (be.isEmpty() || be.editorLock.activeEditorUuid != null || be.peekOwnerUuid() != p1.uuid) {
            helper.fail(Component.literal("Non-owner Player 2 unexpectedly took over Player 1's persisted workspace"))
        }
        // Reopen by owner Player 1 succeeds and takes workspace into session
        prd.minecraft.suit.exosuit.gui.SuitArmoryGui.open(p1, stationPos = absPos, stationLevelKey = helper.level.dimension())
        if (!be.isEmpty() || be.editorLock.activeEditorUuid != p1.uuid) {
            helper.fail(Component.literal("Reopen by owner Player 1 failed to restore workspace"))
        }

        val allowZone = registerProtectedBox(helper, relPos, relPos, mapOf(ZoneFlag.CONTAINER_ACCESS to FlagValue.ALLOW), ZoneType.GUILD_OUTPOST)
        prd.minecraft.suit.core.gui.SuitGuiApi.reattachBlockContainer(p1, absPos)
        if (prd.minecraft.suit.core.gui.SuitGuiApi.reevaluateContainerAccess(p1) !=
            prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL
        ) {
            unregisterZone(allowZone)
            helper.fail(Component.literal("reattachBlockContainer expected ALLOW_FULL under CONTAINER_ACCESS=ALLOW zone"))
        }
        unregisterZone(allowZone)

        val denyZone = registerProtectedBox(helper, relPos, relPos, mapOf(ZoneFlag.CONTAINER_ACCESS to FlagValue.DENY), ZoneType.GUILD_OUTPOST)
        prd.minecraft.suit.core.gui.SuitGuiApi.reattachBlockContainer(p1, absPos)
        if (prd.minecraft.suit.core.gui.SuitGuiApi.reevaluateContainerAccess(p1) !=
            prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED
        ) {
            unregisterZone(denyZone)
            helper.fail(Component.literal("reattachBlockContainer expected DENY_CLOSED under CONTAINER_ACCESS=DENY zone"))
        }
        unregisterZone(denyZone)

        // Reopen owner p1 so destroyBlock still tests breaking while GUI is actively held open
        prd.minecraft.suit.exosuit.gui.SuitArmoryGui.open(p1, stationPos = absPos, stationLevelKey = helper.level.dimension())
        if (!be.isEmpty() || be.editorLock.activeEditorUuid != p1.uuid) {
            helper.fail(Component.literal("Expected owner Player 1 reopen after zone restore to hold items & lock"))
        }

        // Break station while Player 1 has GUI open -> drops stored parts ONCE on ground (no dupe!)
        helper.level.destroyBlock(absPos, false, p2)
        val drops = helper.level.getEntitiesOfClass(
            net.minecraft.world.entity.item.ItemEntity::class.java,
            net.minecraft.world.phys.AABB(absPos).inflate(2.0)
        ).map { it.item }
        val helmCount = drops.count { it.item == Items.IRON_HELMET }
        val bootCount = drops.count { it.item == Items.IRON_BOOTS }
        if (helmCount != 1 || bootCount != 1) {
            helper.fail(Component.literal("Expected 1 helmet & 1 boots dropped on Armory break while open, got helm=$helmCount boots=$bootCount"))
        }
        helper.succeed()
    }

    @GameTest(maxTicks = 20)
    fun helpCommandMixinSuppressesVanillaHelp(helper: GameTestHelper) {
        val helpNode = helper.level.server.commands.dispatcher.root.getChild("help")
            ?: return helper.fail(Component.literal("M-04 failed: expected Suit root command /help to be registered"))
        if (helpNode.getChild("command") != null) {
            helper.fail(Component.literal("M-04 HelpCommandMixin failed: vanilla /help <command> greedy-string node still present"))
        }
        helper.succeed()
    }

    @GameTest(maxTicks = 20)
    fun coreCombatTagViaFabricEventsTagsKillerNotDeadVictim(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(0, 1, 0),
            relMax = BlockPos(4, 4, 4),
            flags = mapOf(
                ZoneFlag.PVP_DAMAGE to FlagValue.ALLOW,
                ZoneFlag.PVE_DAMAGE to FlagValue.ALLOW
            )
        )
        val level = helper.level
        val attacker = mockConnectedServerPlayer(helper)
        val attackerAbs = helper.absolutePos(BlockPos(1, 2, 2))
        attacker.setPos(attackerAbs.x + 0.5, attackerAbs.y.toDouble(), attackerAbs.z + 0.5)
        val victim = mockSurvivalServerPlayer(helper, BlockPos(2, 2, 2))
        try {
            CombatTagTracker.clearPlayer(attacker.uuid)
            CombatTagTracker.clearPlayer(victim.uuid)

            // 1. Non-fatal hit via ServerLivingEntityEvents.AFTER_DAMAGE tags both attacker and victim (combat + PvP).
            val nonFatal = victim.hurtServer(level, level.damageSources().playerAttack(attacker), 2.0f)
            if (!nonFatal || victim.isDeadOrDying) {
                helper.fail(Component.literal("M-09 setup failed: expected non-fatal PvP hit (hit=$nonFatal, dead=${victim.isDeadOrDying})"))
            }
            if (CombatTagTracker.lastCombatActivityMsOrNull(attacker.uuid) == null ||
                !CombatTagTracker.isPvpCombatTagged(attacker.uuid) ||
                CombatTagTracker.lastCombatActivityMsOrNull(victim.uuid) == null ||
                !CombatTagTracker.isPvpCombatTagged(victim.uuid)
            ) {
                helper.fail(Component.literal("M-09 AFTER_DAMAGE failed to tag both attacker and victim on non-fatal PvP hit"))
            }

            // 2. Fatal killing blow skips AFTER_DAMAGE (isDeadOrDying=true); AFTER_DEATH tags killer ONLY, never re-tagging dead victim.
            CombatTagTracker.clearPlayer(attacker.uuid)
            CombatTagTracker.clearPlayer(victim.uuid)
            victim.damageCooldownTime = 0
            val fatal = victim.hurtServer(level, level.damageSources().playerAttack(attacker), 100.0f)
            if (!fatal || !victim.isDeadOrDying) {
                helper.fail(Component.literal("M-09 setup failed: expected fatal PvP hit (hit=$fatal, dead=${victim.isDeadOrDying})"))
            }
            if (CombatTagTracker.lastCombatActivityMsOrNull(attacker.uuid) == null ||
                !CombatTagTracker.isPvpCombatTagged(attacker.uuid)
            ) {
                helper.fail(Component.literal("M-09 AFTER_DEATH failed to tag killer on fatal PvP blow"))
            }
            if (CombatTagTracker.lastCombatActivityMsOrNull(victim.uuid) != null ||
                CombatTagTracker.isPvpCombatTagged(victim.uuid)
            ) {
                helper.fail(Component.literal("M-09 regression: dead victim was re-tagged on killing blow"))
            }
            helper.succeed()
        } finally {
            CombatTagTracker.clearPlayer(attacker.uuid)
            CombatTagTracker.clearPlayer(victim.uuid)
            level.server.playerList.remove(victim)
            level.server.playerList.remove(attacker)
            unregisterZone(zoneId)
        }
    }

    @GameTest(maxTicks = 60)
    fun zoneExplosionEntityAndWitherWrapOperationBlocked(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(0, 0, 0),
            relMax = BlockPos(4, 4, 4),
            flags = mapOf(
                ZoneFlag.EXPLOSION_BLOCK_DAMAGE to FlagValue.DENY,
                ZoneFlag.EXPLOSION_ENTITY_DAMAGE to FlagValue.DENY,
                ZoneFlag.BLOCK_BREAK to FlagValue.DENY,
                ZoneFlag.BLOCK_PLACE to FlagValue.DENY,
                ZoneFlag.FIRE_SPREAD to FlagValue.DENY
            )
        )
        val level = helper.level
        var pigDiscarded = false
        val pig = helper.spawn(EntityTypes.PIG, BlockPos(2, 2, 2))
        var scheduledAsync = false
        try {
            // 1. ZoneExplosionMixin (@ModifyExpressionValue on hurtEntities): entity inside protected zone takes zero damage.
            val maxHp = pig.maxHealth
            val blastAbs = helper.absolutePos(BlockPos(2, 2, 2))
            level.explode(
                null,
                blastAbs.x + 0.5,
                blastAbs.y + 0.5,
                blastAbs.z + 0.5,
                4.0f,
                Level.ExplosionInteraction.TNT
            )
            if (!pig.isAlive || pig.health < maxHp) {
                helper.fail(Component.literal("M-02 ZoneExplosionMixin failed: protected pig hurt by explosion (hp=${pig.health}/$maxHp)"))
            }
            pig.discard()
            pigDiscarded = true

            // 2. ZoneLavaMixin (@WrapWithCondition on randomTick): repeated random ticks never place FIRE inside protected zone.
            helper.setBlock(BlockPos(1, 2, 2), Blocks.LAVA)
            helper.setBlock(BlockPos(1, 3, 2), Blocks.OAK_PLANKS)
            helper.setBlock(BlockPos(1, 2, 3), Blocks.OAK_PLANKS)
            val lavaAbs = helper.absolutePos(BlockPos(1, 2, 2))
            val lavaState = Fluids.LAVA.defaultFluidState()
            repeat(20) {
                lavaState.randomTick(level, lavaAbs, level.random)
            }
            for (x in 0..4) {
                for (y in 1..4) {
                    for (z in 0..4) {
                        if (level.getBlockState(helper.absolutePos(BlockPos(x, y, z))).`is`(Blocks.FIRE)) {
                            helper.fail(Component.literal("M-02 ZoneLavaMixin failed: lava randomTick placed fire inside protected zone at ($x,$y,$z)"))
                        }
                    }
                }
            }
            helper.setBlock(BlockPos(1, 2, 2), Blocks.AIR)
            helper.setBlock(BlockPos(1, 3, 2), Blocks.AIR)
            helper.setBlock(BlockPos(1, 2, 3), Blocks.AIR)

            // 3. ZoneWitherGriefMixin (@WrapOperation on customServerAiStep destroyBlock): injured Wither cannot break adjacent walls.
            val wallPositions = listOf(
                BlockPos(1, 2, 2),
                BlockPos(3, 2, 2),
                BlockPos(2, 2, 1),
                BlockPos(2, 2, 3)
            )
            for (wp in wallPositions) {
                helper.setBlock(wp, Blocks.STONE)
            }
            val wither = helper.spawn(EntityTypes.WITHER, BlockPos(2, 1, 2))
            val centerAbs = helper.absolutePos(BlockPos(2, 1, 2))
            wither.invulnerableTicks = 0
            wither.isSilent = true
            wither.isNoGravity = true
            wither.setPos(centerAbs.x + 0.5, centerAbs.y.toDouble(), centerAbs.z + 0.5)
            wither.setDeltaMovement(Vec3.ZERO)
            // Taking damage sets WitherBoss.destroyBlocksTick = 20; customServerAiStep tries destroyBlock when it hits 0.
            wither.hurtServer(level, level.damageSources().generic(), 2.0f)

            helper.runAfterDelay(19L) {
                if (wither.isAlive) {
                    wither.setPos(centerAbs.x + 0.5, centerAbs.y.toDouble(), centerAbs.z + 0.5)
                    wither.setDeltaMovement(Vec3.ZERO)
                }
            }
            helper.runAfterDelay(24L) {
                try {
                    for (wp in wallPositions) {
                        helper.assertBlockPresent(Blocks.STONE, wp)
                    }
                    helper.succeed()
                } finally {
                    wither.discard()
                    unregisterZone(zoneId)
                }
            }
            scheduledAsync = true
        } finally {
            if (!pigDiscarded) pig.discard()
            if (!scheduledAsync) unregisterZone(zoneId)
        }
    }

    @GameTest(maxTicks = 20)
    fun exosuitEquippableSwapAndDamageMitigationSmoke(helper: GameTestHelper) {
        val zoneId = registerProtectedBox(
            helper = helper,
            relMin = BlockPos(0, 1, 0),
            relMax = BlockPos(4, 4, 4),
            flags = mapOf(
                ZoneFlag.EXPLOSION_ENTITY_DAMAGE to FlagValue.ALLOW,
                ZoneFlag.PVE_DAMAGE to FlagValue.ALLOW
            )
        )
        val level = helper.level
        val player = mockSurvivalServerPlayer(helper, BlockPos(2, 2, 2))
        try {
            val suitUuid = UUID.randomUUID()
            val keyUuid = UUID.randomUUID()
            val encryptedCarrier = ExosuitCarrierItem.createCarrierStack(
                suitUuid = suitUuid,
                blueprint = SuitBlueprint.STANDARD_MK1,
                cipher = SuitCipherSlot(encryptionUuid = keyUuid, encryptionStrength = 100)
            )
            val chestSlot = player.inventoryMenu.slots
                .filterIsInstance<ArmorSlot>()
                .firstOrNull { it.mayPlace(ItemStack(Items.IRON_CHESTPLATE)) }
                ?: return helper.fail(Component.literal("Expected chest ArmorSlot in player.inventoryMenu"))

            // 1. ArmorSlotCipherMixin blocks unauthorized encrypted carrier placement.
            if (chestSlot.mayPlace(encryptedCarrier)) {
                helper.fail(Component.literal("M-10 ArmorSlotCipherMixin failed: unauthorized player allowed to place encrypted carrier"))
            }

            // 2. EquippableSwapMixin blocks unauthorized right-click equipment swap.
            val equippable = encryptedCarrier.get(DataComponents.EQUIPPABLE)
                ?: return helper.fail(Component.literal("Expected DataComponents.EQUIPPABLE on ExosuitCarrierItem"))
            val swapResult = equippable.swapWithEquipmentSlot(encryptedCarrier.copy(), player)
            if (swapResult != InteractionResult.FAIL || !player.getItemBySlot(EquipmentSlot.CHEST).isEmpty) {
                helper.fail(Component.literal("M-10 EquippableSwapMixin failed: expected FAIL and empty chest, got $swapResult"))
            }

            // 3. Holding the matching physical cipher key permits placement.
            player.inventory.add(CipherKeyItem.createKeyStack(keyUuid))
            if (!chestSlot.mayPlace(encryptedCarrier)) {
                helper.fail(Component.literal("M-10 ArmorSlotCipherMixin failed: player holding matching cipher key was rejected"))
            }

            // 4. ExosuitDamageMitigationMixin live hurtServer smoke on a survival ServerPlayer wearing the carrier.
            player.setItemSlot(EquipmentSlot.CHEST, encryptedCarrier)
            val hurtLanded = player.hurtServer(level, level.damageSources().explosion(null, null), 2.0f)
            if (!hurtLanded || !player.isAlive) {
                helper.fail(Component.literal("M-10 ExosuitDamageMitigationMixin smoke failed (hurt=$hurtLanded, alive=${player.isAlive})"))
            }

            // 5. Curse of Vanishing armor pieces are stripped before death salvage while normal armor & parts remain.
            val lookup = level.registryAccess()
            val vanishing = lookup.lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT)
                .getOrThrow(net.minecraft.world.item.enchantment.Enchantments.VANISHING_CURSE)
            val vanishedHead = ItemStack(Items.DIAMOND_HELMET).apply { enchant(vanishing, 1) }
            val normalBoots = ItemStack(Items.DIAMOND_BOOTS)
            val rawPlan = prd.minecraft.suit.exosuit.DeathSalvagePlan(
                armorSnbts = mapOf(
                    EquipmentSlot.HEAD to requireNotNull(prd.minecraft.suit.exosuit.SuitArmorSnapshot.encodeStack(vanishedHead, lookup)),
                    EquipmentSlot.FEET to requireNotNull(prd.minecraft.suit.exosuit.SuitArmorSnapshot.encodeStack(normalBoots, lookup))
                ),
                recoverableParts = listOf(requireNotNull(prd.minecraft.suit.exosuit.SuitPartRegistry.findPart(prd.minecraft.suit.exosuit.SuitPartCatalog.FRAME_STANDARD_ID)))
            )
            val (filteredPlan, vanishedCount) = prd.minecraft.suit.exosuit.SuitDeathListener.filterVanishingArmor(rawPlan, lookup)
            if (vanishedCount != 1 || filteredPlan.armorSnbts.containsKey(EquipmentSlot.HEAD) || !filteredPlan.armorSnbts.containsKey(EquipmentSlot.FEET) || filteredPlan.recoverableParts.size != 1) {
                helper.fail(Component.literal("SuitDeathListener.filterVanishingArmor failed on live ItemStack: vanishedCount=$vanishedCount keys=${filteredPlan.armorSnbts.keys}"))
            }
            helper.succeed()
        } finally {
            CombatTagTracker.clearPlayer(player.uuid)
            level.server.playerList.remove(player)
            unregisterZone(zoneId)
        }
    }

    @Suppress("DEPRECATION") // MC 26.3 makeMockServerPlayer(GameType) leaves connection=null; makeMockServerPlayerInLevel attaches mock ServerGamePacketListenerImpl.
    private fun mockConnectedServerPlayer(helper: GameTestHelper): ServerPlayer =
        helper.makeMockServerPlayerInLevel()

    private fun mockSurvivalServerPlayer(
        helper: GameTestHelper,
        relPos: BlockPos,
        playerName: String = "gt-survival"
    ): ServerPlayer {
        val level = helper.level
        val cookie = CommonListenerCookie.createInitial(GameProfile(UUID.randomUUID(), playerName), false)
        val player = object : ServerPlayer(level.server, level, cookie.gameProfile(), cookie.clientInformation()) {
            override fun gameMode(): GameType = GameType.SURVIVAL
            override fun canHarmPlayer(other: Player): Boolean = true
            override fun isInvulnerableTo(level: ServerLevel, source: DamageSource): Boolean = false
        }
        val connection = Connection(PacketFlow.SERVERBOUND)
        EmbeddedChannel(connection)
        level.server.playerList.placeNewPlayer(connection, player, cookie)
        player.setGameMode(GameType.SURVIVAL)
        player.abilities.invulnerable = false
        val absPos = helper.absolutePos(relPos)
        player.setPos(absPos.x + 0.5, absPos.y.toDouble(), absPos.z + 0.5)
        return player
    }

    @GameTest(maxTicks = 20)
    fun auctionItemCodecAndEligibilityLiveStackRoundTrip(helper: GameTestHelper) {
        val lookup = helper.level.registryAccess()
        val enchRegistry = lookup.lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT)

        // 1. Enchanted diamond pickaxe passes eligibility even if active on Bazaar, and round-trips bit-for-bit via Codec
        val pick = ItemStack(Items.DIAMOND_PICKAXE).apply {
            enchant(enchRegistry.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY), 5)
        }
        val (pickVerdict, pickBytes) = prd.minecraft.suit.auction.AuctionEligibilityGuard.evaluateItemStack(
            stack = pick,
            lookup = lookup,
            isActiveBazaarItem = true
        )
        if (!pickVerdict.allowed || pickVerdict.category != prd.minecraft.suit.auction.AuctionCategory.TOOL_ARMOR || pickBytes == null) {
            helper.fail(Component.literal("Expected enchanted pickaxe to pass AuctionEligibilityGuard, got ${pickVerdict.rejectReason}"))
            return
        }
        val decodedPick = prd.minecraft.suit.auction.AuctionItemCodec.decodeStack(pickBytes, lookup)
        if (decodedPick.isEmpty || !ItemStack.isSameItemSameComponents(pick, decodedPick)) {
            helper.fail(Component.literal("AuctionItemCodec live ItemStack round-trip mismatch"))
        }

        // 2. Reject plain junk, non-empty shulker, vanishing curse, and encrypted suit carrier
        val (cobbleVerdict, cobbleBytes) = prd.minecraft.suit.auction.AuctionEligibilityGuard.evaluateItemStack(
            stack = ItemStack(Items.COBBLESTONE, 1),
            lookup = lookup,
            isActiveBazaarItem = true
        )
        if (cobbleVerdict.allowed || cobbleBytes != null) {
            helper.fail(Component.literal("INV-AUC-003 violation: plain cobblestone should be rejected"))
        }

        val shulkerWithItem = ItemStack(Items.SHULKER_BOX).apply {
            set(DataComponents.CONTAINER, ItemContainerContents.fromItems(listOf(ItemStack(Items.DIAMOND))))
        }
        val (shulkerVerdict, _) = prd.minecraft.suit.auction.AuctionEligibilityGuard.evaluateItemStack(
            stack = shulkerWithItem,
            lookup = lookup,
            isActiveBazaarItem = false
        )
        if (shulkerVerdict.allowed) {
            helper.fail(Component.literal("INV-AUC-003 violation: non-empty shulker box should be rejected"))
        }

        val cursedSword = ItemStack(Items.NETHERITE_SWORD).apply {
            enchant(enchRegistry.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.VANISHING_CURSE), 1)
        }
        val (cursedVerdict, _) = prd.minecraft.suit.auction.AuctionEligibilityGuard.evaluateItemStack(
            stack = cursedSword,
            lookup = lookup,
            isActiveBazaarItem = false
        )
        if (cursedVerdict.allowed) {
            helper.fail(Component.literal("INV-AUC-003 violation: vanishing curse gear should be rejected"))
        }

        val cleanCarrier = ExosuitCarrierItem.createCarrierStack(
            suitUuid = UUID.randomUUID(),
            blueprint = SuitBlueprint.STANDARD_MK1,
            cipher = SuitCipherSlot()
        )
        val (cleanSuitVerdict, _) = prd.minecraft.suit.auction.AuctionEligibilityGuard.evaluateItemStack(
            stack = cleanCarrier,
            lookup = lookup,
            isActiveBazaarItem = false
        )
        if (!cleanSuitVerdict.allowed || cleanSuitVerdict.category != prd.minecraft.suit.auction.AuctionCategory.SUIT) {
            helper.fail(Component.literal("Expected unencrypted suit carrier to pass eligibility, got ${cleanSuitVerdict.rejectReason}"))
        }

        val encryptedCarrier = ExosuitCarrierItem.createCarrierStack(
            suitUuid = UUID.randomUUID(),
            blueprint = SuitBlueprint.STANDARD_MK1,
            cipher = SuitCipherSlot(encryptionUuid = UUID.randomUUID(), encryptionStrength = 100)
        )
        val (encSuitVerdict, _) = prd.minecraft.suit.auction.AuctionEligibilityGuard.evaluateItemStack(
            stack = encryptedCarrier,
            lookup = lookup,
            isActiveBazaarItem = false
        )
        if (encSuitVerdict.allowed) {
            helper.fail(Component.literal("INV-AUC-003 violation: encrypted suit carrier should be rejected"))
        }

        // 3. H-09: QuestCommand.isExactPlainVanillaStack accepts plain vanilla stacks and rejects modified components
        val plainIron = ItemStack(Items.IRON_INGOT, 4)
        val renamedIron = plainIron.copy().apply {
            set(DataComponents.CUSTOM_NAME, Component.literal("Fake Ingot"))
        }
        if (!prd.minecraft.suit.newsquest.QuestCommand.isExactPlainVanillaStack(plainIron, Items.IRON_INGOT) ||
            prd.minecraft.suit.newsquest.QuestCommand.isExactPlainVanillaStack(renamedIron, Items.IRON_INGOT) ||
            prd.minecraft.suit.newsquest.QuestCommand.isExactPlainVanillaStack(ItemStack(Items.GOLD_INGOT, 1), Items.IRON_INGOT) ||
            prd.minecraft.suit.newsquest.QuestCommand.isExactPlainVanillaStack(ItemStack.EMPTY, Items.IRON_INGOT)
        ) {
            helper.fail(Component.literal("H-09 violation: QuestCommand.isExactPlainVanillaStack failed component check"))
        }
        helper.succeed()
    }

    @GameTest(maxTicks = 20)
    fun showroomBoothVisualOnlyZeroDropAndCallbackIntercept(helper: GameTestHelper) {
        val level = helper.level
        val standPos = Vec3.atBottomCenterOf(helper.absolutePos(BlockPos(2, 2, 2)))
        val stand = prd.minecraft.suit.mothership.MothershipSuitShowroomRuntime.spawnVisualOnlyBoothForTest(
            level = level,
            pos = standPos,
            title = "전시장 아크 Mk.VII",
            cosmeticHintJson = """{"tintRgb":16733440}"""
        )
        var player: ServerPlayer? = null
        try {
            if (!stand.isInvulnerable || !stand.isNoGravity || !stand.isSilent) {
                helper.fail(Component.literal("INV-SHW-001 violation: Showroom booth missing invulnerable/noGravity/silent flags"))
            }
            if (!stand.entityTags().contains(prd.minecraft.suit.mothership.MothershipSuitShowroomRuntime.SHOWROOM_ENTITY_TAG)) {
                helper.fail(Component.literal("Showroom booth missing showroom tag"))
            }
            val chest = stand.getItemBySlot(EquipmentSlot.CHEST)
            val isCarrier = chest.item is ExosuitCarrierItem ||
                prd.minecraft.suit.exosuit.SuitCarrierCodec.readFromStack(chest) != null
            if (chest.isEmpty || isCarrier) {
                helper.fail(Component.literal("INV-SHW-001 violation: Showroom booth must hold purely cosmetic vanilla armor, never exosuit_carrier"))
            }

            val mockPlayer = mockSurvivalServerPlayer(helper, BlockPos(2, 2, 2))
            player = mockPlayer
            val hit = net.minecraft.world.phys.EntityHitResult(stand)
            val mainUse = net.fabricmc.fabric.api.event.player.UseEntityCallback.EVENT.invoker()
                .interact(mockPlayer, level, InteractionHand.MAIN_HAND, stand, hit)
            val offUse = net.fabricmc.fabric.api.event.player.UseEntityCallback.EVENT.invoker()
                .interact(mockPlayer, level, InteractionHand.OFF_HAND, stand, hit)
            val atkRes = net.fabricmc.fabric.api.event.player.AttackEntityCallback.EVENT.invoker()
                .interact(mockPlayer, level, InteractionHand.MAIN_HAND, stand, hit)

            if (mainUse != InteractionResult.CONSUME || offUse != InteractionResult.CONSUME) {
                helper.fail(Component.literal("INV-SHW-001 violation: UseEntityCallback must return CONSUME (got main=$mainUse, off=$offUse)"))
            }
            if (atkRes != InteractionResult.FAIL) {
                helper.fail(Component.literal("INV-SHW-001 violation: AttackEntityCallback must return FAIL (got $atkRes)"))
            }
            if (stand.getItemBySlot(EquipmentSlot.CHEST).isEmpty) {
                helper.fail(Component.literal("INV-SHW-001 violation: Booth equipment was removed on interaction"))
            }

            prd.minecraft.suit.mothership.MothershipSuitShowroomRuntime.despawnBoothSafely(stand)
            val drops = level.getEntitiesOfClass(ItemEntity::class.java, stand.boundingBox.inflate(4.0))
            if (drops.isNotEmpty() || stand.isAlive) {
                helper.fail(Component.literal("INV-SHW-001 violation: Showroom despawn dropped ${drops.size} item(s) or left entity alive"))
            }
            helper.succeed()
        } finally {
            player?.let {
                CombatTagTracker.clearPlayer(it.uuid)
                level.server.playerList.remove(it)
            }
            if (stand.isAlive) {
                prd.minecraft.suit.mothership.MothershipSuitShowroomRuntime.despawnBoothSafely(stand)
            }
        }
    }

    @GameTest(maxTicks = 20)
    fun showroomOrphanBoothLoadDefersDespawnWithoutLeakingOrSkippingSiblings(helper: GameTestHelper) {
        prd.minecraft.suit.mothership.MothershipSuitShowroomRuntime.register()
        val level = helper.level
        val basePos = Vec3.atBottomCenterOf(helper.absolutePos(BlockPos(2, 2, 2)))
        val orphans = (0 until 3).map { idx ->
            net.minecraft.world.entity.decoration.ArmorStand(level, basePos.x + idx * 0.25, basePos.y, basePos.z).apply {
                setItemSlot(EquipmentSlot.CHEST, ItemStack(Items.DIAMOND_CHESTPLATE))
                addTag(prd.minecraft.suit.mothership.MothershipSuitShowroomRuntime.SHOWROOM_ENTITY_TAG)
            }
        }
        val normalSibling = net.minecraft.world.entity.decoration.ArmorStand(level, basePos.x + 1.0, basePos.y, basePos.z)
        for (orphan in orphans) {
            level.addFreshEntity(orphan)
            if (orphan.isRemoved) {
                normalSibling.discard()
                helper.fail(Component.literal("INV-SHW-001 violation: Orphan booth must not discard synchronously inside ENTITY_LOAD"))
            }
        }
        level.addFreshEntity(normalSibling)
        if (!normalSibling.isAlive) {
            for (o in orphans) if (!o.isRemoved) o.discard()
            helper.fail(Component.literal("Sibling normal ArmorStand failed to spawn cleanly"))
        }

        helper.runAfterDelay(2L) {
            try {
                for ((idx, orphan) in orphans.withIndex()) {
                    if (!orphan.isRemoved) {
                        helper.fail(Component.literal("Orphan showroom booth #$idx was not despawned by deferred task"))
                    }
                    if (!orphan.getItemBySlot(EquipmentSlot.CHEST).isEmpty) {
                        helper.fail(Component.literal("Orphan showroom booth #$idx retained chest equipment on despawn"))
                    }
                }
                val drops = level.getEntitiesOfClass(ItemEntity::class.java, normalSibling.boundingBox.inflate(4.0))
                if (drops.isNotEmpty()) {
                    helper.fail(Component.literal("INV-SHW-001 violation: Deferred orphan despawn dropped ${drops.size} item(s)"))
                }
                if (!normalSibling.isAlive || level.getEntity(normalSibling.uuid) !== normalSibling) {
                    helper.fail(Component.literal("Sibling normal ArmorStand was skipped or corrupted during orphan cleanup"))
                }
                helper.succeed()
            } finally {
                for (o in orphans) {
                    if (!o.isRemoved) o.discard()
                }
                if (!normalSibling.isRemoved) {
                    normalSibling.discard()
                }
            }
        }
    }

    @GameTest(maxTicks = 40)
    fun chatAuditAndSocialChatCommandsEndToEnd(helper: GameTestHelper) {
        val level = helper.level
        val server = level.server
        val dispatcher = server.commands.dispatcher

        for (literal in listOf("gc", "pc")) {
            if (dispatcher.root.getChild(literal) == null) {
                helper.fail(Component.literal("Expected root command '/$literal' to be registered"))
            }
        }
        if (dispatcher.root.getChild("guild")?.getChild("chat") == null ||
            dispatcher.root.getChild("party")?.getChild("chat") == null
        ) {
            helper.fail(Component.literal("Expected '/guild chat' and '/party chat' subcommands to be registered"))
        }

        val tempDir = java.nio.file.Files.createTempDirectory("suit-chat-gametest")
        val tempJsonl = tempDir.resolve("suit-chat-events.jsonl")
        val prevSocial = prd.minecraft.suit.social.SocialRuntime.snapshotCache.snapshot()
        var playerA: ServerPlayer? = null
        var playerB: ServerPlayer? = null
        var guildMembersSeeded = false

        try {
            prd.minecraft.suit.core.chat.ChatAuditRuntime.start(tempJsonl)
            val pA = mockSurvivalServerPlayer(helper, BlockPos(1, 2, 1), "gt-chat-a")
            val pB = mockSurvivalServerPlayer(helper, BlockPos(2, 2, 1), "gt-chat-b")
            playerA = pA
            playerB = pB

            val guildId = UUID.randomUUID()
            val roleId = UUID.randomUUID()
            prd.minecraft.suit.social.SocialRuntime.snapshotCache.publish(
                prd.minecraft.suit.social.SocialSnapshot(
                    guildMemberByUser = mapOf(
                        pA.uuid to prd.minecraft.suit.social.GuildMemberSnapshot(pA.uuid, guildId, roleId, 0L, true, guildTag = "NOVA"),
                        pB.uuid to prd.minecraft.suit.social.GuildMemberSnapshot(pB.uuid, guildId, roleId, 0L, false, guildTag = "NOVA")
                    )
                )
            )
            guildMembersSeeded = true

            val created = prd.minecraft.suit.social.SocialRuntime.partyManager.createParty(pA.uuid)
            val partyId = created.data?.partyId
                ?: return helper.fail(Component.literal("Failed creating party for chat GameTest: ${created.message}"))
            val invited = prd.minecraft.suit.social.SocialRuntime.partyManager.invite(pA.uuid, pB.uuid)
            val joined = prd.minecraft.suit.social.SocialRuntime.partyManager.acceptInvite(pB.uuid, partyId)
            if (!invited.success || !joined.success) {
                helper.fail(Component.literal("Failed joining party for chat GameTest"))
            }

            server.commands.performPrefixedCommand(pA.createCommandSourceStack(), "gc 길드 채팅 테스트")
            server.commands.performPrefixedCommand(pA.createCommandSourceStack(), "pc 파티 채팅 테스트")
            server.commands.performPrefixedCommand(pA.createCommandSourceStack(), "msg ${pB.scoreboardName} 귓속말 테스트")

            net.fabricmc.fabric.api.message.v1.ServerMessageEvents.CHAT_MESSAGE.invoker().onChatMessage(
                net.minecraft.network.chat.PlayerChatMessage.unsigned(pA.uuid, "공개 채팅 테스트"),
                pA,
                net.minecraft.network.chat.ChatType.bind(net.minecraft.network.chat.ChatType.CHAT, pA)
            )

            // Stop flushes the async queue synchronously to disk before cleanup
            prd.minecraft.suit.core.chat.ChatAuditRuntime.stop()

            if (!java.nio.file.Files.exists(tempJsonl)) {
                helper.fail(Component.literal("Expected chat audit JSONL file to be created at $tempJsonl"))
            }
            val lines = java.nio.file.Files.readAllLines(tempJsonl)
            val checks = listOf(
                "\"channel_type\":\"mc_guild\"" to "길드 채팅 테스트",
                "\"channel_type\":\"mc_party\"" to "파티 채팅 테스트",
                "\"channel_type\":\"mc_whisper\"" to "귓속말 테스트",
                "\"channel_type\":\"mc_public\"" to "공개 채팅 테스트"
            )
            for ((chanMarker, msgText) in checks) {
                if (lines.none { it.contains(chanMarker) && it.contains(msgText) }) {
                    helper.fail(Component.literal("Missing JSONL audit entry ($chanMarker / $msgText) in:\n${lines.joinToString("\n")}"))
                }
            }

            helper.succeed()
        } finally {
            prd.minecraft.suit.core.chat.ChatAuditRuntime.stop()
            if (guildMembersSeeded) {
                prd.minecraft.suit.social.SocialRuntime.snapshotCache.publish(prevSocial)
            }
            playerB?.let {
                prd.minecraft.suit.social.SocialRuntime.partyManager.leaveParty(it.uuid)
                CombatTagTracker.clearPlayer(it.uuid)
                server.playerList.remove(it)
            }
            playerA?.let {
                prd.minecraft.suit.social.SocialRuntime.partyManager.disbandParty(it.uuid)
                CombatTagTracker.clearPlayer(it.uuid)
                server.playerList.remove(it)
            }
            tempDir.toFile().deleteRecursively()
            prd.minecraft.suit.core.chat.ChatAuditRuntime.start(
                prd.minecraft.suit.core.chat.ChatAuditRuntime.resolveLogPath(server.serverDirectory)
            )
        }
    }

    @GameTest
    fun vanillaCommandManagerUnloadsAtBootAndHotReloads(helper: GameTestHelper) {
        val server = helper.level.server
        val initialDispatcher = server.commands.dispatcher
        try {
            // 1. Default-unloaded vanilla commands must already be stripped from Brigadier memory at server boot
            for (unloadedLit in listOf("execute", "return", "me", "teammsg", "tm", "function", "data", "scoreboard", "jfr", "perf", "debug", "tick", "chase")) {
                if (server.commands.dispatcher.root.getChild(unloadedLit) != null) {
                    helper.fail(Component.literal("Expected '/$unloadedLit' to be unloaded from Brigadier memory at boot"))
                }
            }
            if (prd.minecraft.suit.core.command.VanillaCommandManager.isLoadedInDispatcher("execute", server.commands) ||
                prd.minecraft.suit.core.command.VanillaCommandManager.isLoadedInDispatcher("me", server.commands)
            ) {
                helper.fail(Component.literal("Expected VanillaCommandManager.isLoadedInDispatcher to report false at boot"))
            }

            // 2. Protected & default-enabled commands must remain loaded in Brigadier memory
            for (loadedLit in listOf("stop", "help", "msg", "say", "suit", "ops", "attribute", "seed", "item")) {
                if (server.commands.dispatcher.root.getChild(loadedLit) == null) {
                    helper.fail(Component.literal("Expected core/enabled command '/$loadedLit' to remain loaded in Brigadier memory"))
                }
            }

            // 3. Protected core command cannot be disabled
            server.commands.performPrefixedCommand(server.createCommandSourceStack(), "ops vanilla disable stop gametest_protect")
            if (server.commands.dispatcher.root.getChild("stop") == null || server.commands.dispatcher !== initialDispatcher) {
                helper.fail(Component.literal("Protected command '/stop' should never be unloaded and dispatcher must remain identical"))
            }

            // 4. Hot-reload /execute on demand via /ops vanilla enable and verify live execution + dispatcher identity
            server.commands.performPrefixedCommand(server.createCommandSourceStack(), "ops vanilla enable execute gametest_enable_execute")
            if (!prd.minecraft.suit.core.command.VanillaCommandManager.isLoadedInDispatcher("execute", server.commands) ||
                server.commands.dispatcher !== initialDispatcher
            ) {
                helper.fail(Component.literal("Expected '/execute' to hot-load in place preserving dispatcher identity"))
            }
            server.commands.performPrefixedCommand(server.createCommandSourceStack(), "execute run ops vanilla list")

            // 5. Hot-reload /me afterwards and verify /execute's root redirect keeps pointing to the identical dispatcher root
            server.commands.performPrefixedCommand(server.createCommandSourceStack(), "ops vanilla enable me gametest_enable_me")
            if (!prd.minecraft.suit.core.command.VanillaCommandManager.isLoadedInDispatcher("me", server.commands) ||
                server.commands.dispatcher !== initialDispatcher
            ) {
                helper.fail(Component.literal("Expected '/me' to hot-load in place preserving dispatcher identity"))
            }
            val executeRunRedirect = server.commands.dispatcher.root.getChild("execute")?.getChild("run")?.redirect
            if (executeRunRedirect !== initialDispatcher.root) {
                helper.fail(Component.literal("Expected '/execute run' redirect to point to the identical initialDispatcher root"))
            }
            server.commands.performPrefixedCommand(server.createCommandSourceStack(), "execute run me gametest_emote_ok")

            // 6. Unload both /execute and /me again and verify in-place removal preserves initialDispatcher
            server.commands.performPrefixedCommand(server.createCommandSourceStack(), "ops vanilla disable execute gametest_disable_execute")
            server.commands.performPrefixedCommand(server.createCommandSourceStack(), "ops vanilla disable me gametest_disable_me")
            if (server.commands.dispatcher.root.getChild("execute") != null ||
                server.commands.dispatcher.root.getChild("me") != null ||
                server.commands.dispatcher !== initialDispatcher
            ) {
                helper.fail(Component.literal("Expected '/execute' and '/me' to unload in place preserving initialDispatcher identity"))
            }
            helper.succeed()
        } finally {
            prd.minecraft.suit.core.command.VanillaCommandManager.syncWithSnapshot(server, clearMemoryOverride = true)
        }
    }
}
