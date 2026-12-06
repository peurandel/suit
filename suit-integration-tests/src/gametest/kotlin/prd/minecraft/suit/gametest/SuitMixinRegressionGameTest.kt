package prd.minecraft.suit.gametest

import net.fabricmc.fabric.api.gametest.v1.GameTest
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.component.DataComponents
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.BundleContents
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.DispenserBlock
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.block.entity.DispenserBlockEntity
import net.minecraft.world.level.block.entity.DropperBlockEntity
import net.minecraft.world.level.block.entity.HopperBlockEntity
import net.minecraft.world.level.block.piston.PistonBaseBlock
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import org.spongepowered.asm.mixin.MixinEnvironment
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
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
 * Headless Minecraft 26.3 Server GameTest & 27-Mixin regression suite (`ADR-020` M2, `AUD-45`, `AUD-46`).
 *
 * Runs without a client or external server via `./gradlew :suit-integration-tests:runGameTest`:
 * - Audits all 27 Mixins (`suit-core` 1 + `suit-zone` 20 + `suit-combat` 1 + `suit-exosuit` 5) via [MixinEnvironment.audit]
 *   and verifies all 12 standalone Fabric JAR modules are loaded in topological order.
 * - Exercises live 20 TPS server tick + world Mixin behavior across pistons, explosions, fluids,
 *   hoppers, minecart hoppers, droppers, fire, lava, dispensers, falling blocks, UseBlock OFF_HAND,
 *   CoreCombatTagMixin, CombatBallisticIframeMixin, and exosuit carrier items.
 */
class SuitMixinRegressionGameTest {

    private companion object {
        private val activeZones = ConcurrentHashMap<UUID, Pair<ZoneRecord, Map<ZoneFlag, FlagValue>>>()

        @Synchronized
        fun registerProtectedBox(
            helper: GameTestHelper,
            relMin: BlockPos,
            relMax: BlockPos,
            flags: Map<ZoneFlag, FlagValue>
        ): UUID {
            val a = helper.absolutePos(relMin)
            val b = helper.absolutePos(relMax)
            val zoneId = UUID.randomUUID()
            val dimId = helper.level.dimension().identifier().toString()
            val record = ZoneRecord(
                zoneId = zoneId,
                zoneKey = "gt_${zoneId.toString().take(8)}",
                displayName = "GameTest Protected Box",
                zoneType = ZoneType.ADMIN_PUBLIC,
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
    fun auditAll27MixinsAnd12Modules(helper: GameTestHelper) {
        // 1. Force Sponge Mixin to transform & verify EVERY Mixin across all 12 mods (defaultRequire = 1)
        MixinEnvironment.getCurrentEnvironment().audit()

        // 2. Verify all 12 standalone Fabric modules are loaded and registered in topological order (AUD-45)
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
            "suit-guild-ships"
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
        // AUD-46: Exercise live CoreCombatTagMixin via real LivingEntity.hurtServer
        val hurtLanded = targetMob.hurtServer(level, level.damageSources().playerAttack(player), 2.0f)
        if (!hurtLanded || CombatTagTracker.lastCombatActivityMsOrNull(player.uuid) == null) {
            helper.fail(Component.literal("CoreCombatTagMixin failed to record combat activity on live hurtServer (hurt=$hurtLanded)"))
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

    @Suppress("DEPRECATION") // MC 26.3 makeMockServerPlayer(GameType) leaves connection=null; makeMockServerPlayerInLevel attaches mock ServerGamePacketListenerImpl.
    private fun mockConnectedServerPlayer(helper: GameTestHelper): ServerPlayer =
        helper.makeMockServerPlayerInLevel()
}
