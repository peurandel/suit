package prd.minecraft.suit.gametest

import eu.pb4.sgui.api.ClickType
import eu.pb4.sgui.api.containerwrappers.SlotBasedWrapperMenu
import eu.pb4.sgui.api.elements.GuiElementBuilder
import io.netty.channel.embedded.EmbeddedChannel
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.fabricmc.fabric.api.gametest.v1.GameTest
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.component.DataComponents
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.network.Connection
import net.minecraft.network.HashedStack
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket
import net.minecraft.network.protocol.game.ServerboundUseItemPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.network.ServerCommonPacketListenerImpl
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.ItemStackTemplate
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.BundleContents
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.DispenserBlock
import net.minecraft.world.level.block.HopperBlock
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.block.entity.DispenserBlockEntity
import net.minecraft.world.level.block.entity.DropperBlockEntity
import net.minecraft.world.level.block.entity.HopperBlockEntity
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity
import net.minecraft.world.level.block.piston.PistonBaseBlock
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.spongepowered.asm.mixin.MixinEnvironment
import prd.minecraft.suit.combat.CombatWorldRuntime
import prd.minecraft.suit.combat.FireMode
import prd.minecraft.suit.combat.SfAmmoItem
import prd.minecraft.suit.combat.SfWeaponItem
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.gui.ContainerAccessLevel
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.world.LoadedChunkRaycast
import prd.minecraft.suit.exosuit.ArmoryStationBlockEntity
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.PersistedArmoryWorkspace
import prd.minecraft.suit.exosuit.SuitAssemblyComposer
import prd.minecraft.suit.exosuit.SuitBlueprint
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitCipherSlot
import prd.minecraft.suit.exosuit.SuitCombatModeController
import prd.minecraft.suit.exosuit.SuitCoreItem
import prd.minecraft.suit.exosuit.SuitFlightController
import prd.minecraft.suit.exosuit.SuitItems
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintCodec
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintPayload
import prd.minecraft.suit.exosuit.SuitPartCatalog
import prd.minecraft.suit.exosuit.SuitPartItem
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.gui.ArmoryBlueprintGui
import prd.minecraft.suit.exosuit.gui.ArmorySoftwareGui
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import prd.minecraft.suit.storage.ItemComponentStorageCodec
import prd.minecraft.suit.storage.NbtStorageBlockEntity
import prd.minecraft.suit.storage.NbtStorageCodec
import prd.minecraft.suit.storage.NbtStorageGui
import prd.minecraft.suit.storage.NbtStorageItems
import prd.minecraft.suit.zone.FlagValue
import prd.minecraft.suit.zone.LeaseType
import prd.minecraft.suit.zone.TrespassPolicy
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneFlag
import prd.minecraft.suit.zone.ZoneLeaseRecord
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZonePermission
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneSnapshot
import prd.minecraft.suit.zone.ZoneType
import prd.minecraft.suit.zone.world.ZoneEnforcementController
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Headless Minecraft 26.3 Server GameTest & 29-Mixin regression suite (`ADR-020` M2, `AUD-45`, `AUD-46`).
 *
 * Runs without a client or external server via `./gradlew :suit-integration-tests:runGameTest`:
 * - Audits all 29 Mixins (`suit-core` 1 + `suit-zone` 20 + `suit-combat` 2 + `suit-storage` 1 + `suit-exosuit` 5)
 *   via [MixinEnvironment.audit] and verifies all 14 standalone Fabric JAR modules are loaded in topological order.
 * - Exercises live 20 TPS server tick + world Mixin behavior across pistons, explosions, fluids,
 *   hoppers, minecart hoppers, droppers, fire, lava, dispensers, falling blocks, UseBlock OFF_HAND,
 *   CoreCombatTagMixin, CombatBallisticIframeMixin, CombatWeaponInputMixin, ShulkerBoxNestingGuardMixin,
 *   NbtStorage/Armory stateless WITHDRAW_ONLY/DENY access, and exosuit carrier items.
 */
class SuitMixinRegressionGameTest {

    private companion object {
        private data class RegisteredTestZone(
            val record: ZoneRecord,
            val flags: Map<ZoneFlag, FlagValue>,
            val leases: List<ZoneLeaseRecord> = emptyList()
        )

        private val activeZones = ConcurrentHashMap<UUID, RegisteredTestZone>()

        @Synchronized
        fun registerProtectedBox(
            helper: GameTestHelper,
            relMin: BlockPos,
            relMax: BlockPos,
            flags: Map<ZoneFlag, FlagValue>,
            leases: List<ZoneLeaseRecord> = emptyList(),
            zoneIdOverride: UUID? = null
        ): UUID {
            val a = helper.absolutePos(relMin)
            val b = helper.absolutePos(relMax)
            val zoneId = zoneIdOverride ?: UUID.randomUUID()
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
            activeZones[zoneId] = RegisteredTestZone(record, flags, leases)
            republishZones()
            return zoneId
        }

        @Synchronized
        fun updateProtectedBoxLeases(zoneId: UUID, leases: List<ZoneLeaseRecord>) {
            val existing = activeZones[zoneId] ?: return
            activeZones[zoneId] = existing.copy(leases = leases)
            republishZones()
        }

        @Synchronized
        fun unregisterZone(zoneId: UUID) {
            activeZones.remove(zoneId)
            republishZones()
        }

        private fun republishZones() {
            val records = activeZones.values.map { it.record }
            val flagMap = activeZones.entries.associate { it.key to it.value.flags }
            val leaseMap = activeZones.entries
                .filter { it.value.leases.isNotEmpty() }
                .associate { it.key to it.value.leases }
            ZoneRuntime.snapshotCache.publish(
                ZoneSnapshot.buildFromRecords(
                    zones = records,
                    flagsByZone = flagMap,
                    leasesByZone = leaseMap
                )
            )
        }
    }

    @GameTest(maxTicks = 20)
    fun auditAll29MixinsAnd14Modules(helper: GameTestHelper) {
        // 1. Force Sponge Mixin to transform & verify EVERY Mixin across all 14 mods (defaultRequire = 1)
        MixinEnvironment.getCurrentEnvironment().audit()

        // 2. Verify all 5 Mixin JSON configs declaring all 29 Mixins are present
        val cl = this::class.java.classLoader
        val expectedMixinsByJson = mapOf(
            "suit-core.mixins.json" to 1,
            "suit-zone.mixins.json" to 20,
            "suit-combat.mixins.json" to 2,
            "suit-storage.mixins.json" to 1,
            "suit-exosuit.mixins.json" to 5
        )
        var verifiedMixinDeclCount = 0
        for ((jsonName, expectedCount) in expectedMixinsByJson) {
            val stream = cl.getResourceAsStream(jsonName)
            if (stream == null) {
                helper.fail(Component.literal("Expected Mixin config '$jsonName' on classpath"))
                return
            }
            val text = stream.bufferedReader().use { it.readText() }
            val serverBlock = text.substringAfter("\"server\"", "").substringBefore("]", "")
            val count = Regex("\"([A-Za-z0-9_]+Mixin)\"").findAll(serverBlock).count()
            if (count != expectedCount) {
                helper.fail(Component.literal("Expected $expectedCount Mixins in $jsonName, found $count"))
                return
            }
            verifiedMixinDeclCount += count
        }
        if (verifiedMixinDeclCount != 29) {
            helper.fail(Component.literal("Expected 29 Mixins across 5 Mixin configs, found $verifiedMixinDeclCount"))
            return
        }

        // 3. Verify all 14 standalone Fabric modules are loaded and registered in topological order (AUD-45)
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
        helper.setBlock(relPos, SuitItems.ARMORY_STATION_BLOCK)
        val be = helper.level.getBlockEntity(absPos) as? ArmoryStationBlockEntity
            ?: return helper.fail(Component.literal("Expected ArmoryStationBlockEntity at $absPos"))

        val helmet = ItemStack(Items.IRON_HELMET, 1)
        val boots = ItemStack(Items.IRON_BOOTS, 1)
        val saved = PersistedArmoryWorkspace(
            armorBySlot = mapOf(
                EquipmentSlot.HEAD to helmet,
                EquipmentSlot.FEET to boots
            )
        )
        // Verify NBT roundtrip of workspace
        val tag = saved.toCompoundTag(helper.level.registryAccess())
        val roundtrip = PersistedArmoryWorkspace.fromCompoundTag(tag, helper.level.registryAccess())
        if (roundtrip.allPhysicalStacks().size != 2) {
            helper.fail(Component.literal("Armory workspace NBT roundtrip failed: expected 2 items, got ${roundtrip.allPhysicalStacks().size}"))
        }
        be.storeWorkspace(roundtrip)

        // Players beyond 8-block reach are rejected before taking BE workspace or acquiring lock
        val pFar = mockConnectedServerPlayer(helper).apply {
            setPos(absPos.x + 20.0, absPos.y.toDouble(), absPos.z + 0.5)
        }
        SuitArmoryGui.open(pFar, stationPos = absPos, stationLevelKey = helper.level.dimension())
        if (be.isEmpty() || be.editorLock.activeEditorUuid != null) {
            helper.fail(Component.literal("Reach guard failed: out-of-range player opened SuitArmoryGui"))
            return
        }

        // Open by Player 1 within 8-block reach -> items move atomically BE -> Session (BE becomes empty!)
        val p1 = mockConnectedServerPlayer(helper).apply {
            setPos(absPos.x + 1.5, absPos.y.toDouble(), absPos.z + 0.5)
        }
        val p2 = mockConnectedServerPlayer(helper).apply {
            setPos(absPos.x + 0.5, absPos.y.toDouble(), absPos.z + 1.5)
        }
        try {
            SuitArmoryGui.open(p1, stationPos = absPos, stationLevelKey = helper.level.dimension())
            if (!be.isEmpty() || p1.containerMenu !is SlotBasedWrapperMenu) {
                helper.fail(Component.literal("1-place conservation violated: BE still holds items or GUI failed to open"))
                return
            }
            // 29-C1: Same-player re-open must NOT drop editorLock or lose items!
            SuitArmoryGui.open(p1, stationPos = absPos, stationLevelKey = helper.level.dimension())
            if (!be.isEmpty() || be.editorLock.activeEditorUuid != p1.uuid) {
                helper.fail(Component.literal("29-C1 failed: same-player re-open dropped lock (${be.editorLock.activeEditorUuid}) or left items in BE"))
                return
            }
            // Player 2 cannot open while Player 1 holds lock
            SuitArmoryGui.open(p2, stationPos = absPos, stationLevelKey = helper.level.dimension())
            if (be.editorLock.activeEditorUuid != p1.uuid) {
                helper.fail(Component.literal("Armory single-editor lock failed: holder became ${be.editorLock.activeEditorUuid}"))
                return
            }
            // Normal close persists items back into BE & releases lock
            p1.closeContainer()
            if (be.isEmpty() || be.editorLock.activeEditorUuid != null) {
                helper.fail(Component.literal("Normal close failed to persist workspace back to BE or release lock"))
                return
            }
            // Reopen by Player 2 now succeeds and takes workspace into session
            SuitArmoryGui.open(p2, stationPos = absPos, stationLevelKey = helper.level.dimension())
            if (!be.isEmpty() || be.editorLock.activeEditorUuid != p2.uuid || p2.containerMenu !is SlotBasedWrapperMenu) {
                helper.fail(Component.literal("Reopen by Player 2 failed to restore workspace"))
                return
            }

            // Break station while Player 2 has GUI open -> drops stored parts ONCE on ground (no dupe!)
            helper.level.destroyBlock(absPos, false, p1)
            val drops = helper.level.getEntitiesOfClass(
                ItemEntity::class.java,
                AABB(absPos).inflate(2.0)
            ).map { it.item }
            val helmCount = drops.count { it.item == Items.IRON_HELMET }
            val bootCount = drops.count { it.item == Items.IRON_BOOTS }
            if (helmCount != 1 || bootCount != 1) {
                helper.fail(Component.literal("Expected 1 helmet & 1 boots dropped on Armory break while open, got helm=$helmCount boots=$bootCount"))
                return
            }
            helper.succeed()
        } finally {
            p1.closeContainer()
            p2.closeContainer()
            pFar.closeContainer()
        }
    }

    @GameTest(maxTicks = 60)
    fun shulkerBoxNestingGuardBlocksHopperAndDropper(helper: GameTestHelper) {
        val blockedShulkerRel = BlockPos(3, 2, 2)
        val blockedHopperRel = BlockPos(3, 3, 2)
        val blockedDropperRel = BlockPos(2, 2, 2)
        val blockedRedstoneRel = BlockPos(1, 2, 2)

        val allowedShulkerRel = BlockPos(3, 2, 4)
        val allowedHopperRel = BlockPos(3, 3, 4)
        val allowedDropperRel = BlockPos(2, 2, 4)
        val allowedRedstoneRel = BlockPos(1, 2, 4)

        helper.setBlock(blockedShulkerRel, Blocks.SHULKER_BOX)
        helper.setBlock(
            blockedHopperRel,
            Blocks.HOPPER.defaultBlockState()
                .setValue(HopperBlock.FACING, Direction.DOWN)
                .setValue(HopperBlock.ENABLED, true)
        )
        helper.setBlock(
            blockedDropperRel,
            Blocks.DROPPER.defaultBlockState().setValue(DispenserBlock.FACING, Direction.EAST)
        )

        helper.setBlock(allowedShulkerRel, Blocks.SHULKER_BOX)
        helper.setBlock(
            allowedHopperRel,
            Blocks.HOPPER.defaultBlockState()
                .setValue(HopperBlock.FACING, Direction.DOWN)
                .setValue(HopperBlock.ENABLED, true)
        )
        helper.setBlock(
            allowedDropperRel,
            Blocks.DROPPER.defaultBlockState().setValue(DispenserBlock.FACING, Direction.EAST)
        )

        val blockedShulkerBe = helper.getBlockEntity(blockedShulkerRel, ShulkerBoxBlockEntity::class.java)
        val blockedHopperBe = helper.getBlockEntity(blockedHopperRel, HopperBlockEntity::class.java)
        val blockedDropperBe = helper.getBlockEntity(blockedDropperRel, DropperBlockEntity::class.java)

        val allowedShulkerBe = helper.getBlockEntity(allowedShulkerRel, ShulkerBoxBlockEntity::class.java)
        val allowedHopperBe = helper.getBlockEntity(allowedHopperRel, HopperBlockEntity::class.java)
        val allowedDropperBe = helper.getBlockEntity(allowedDropperRel, DropperBlockEntity::class.java)

        val lookup = helper.level.registryAccess()
        val payloadSlots = Array(NbtStorageItems.SLOTS) { idx ->
            if (idx == 0) ItemStack(Items.DIAMOND, 3) else ItemStack.EMPTY
        }
        val sealedForHopper = NbtStorageCodec.sealToDropItem(payloadSlots, lookup)
        val sealedForDropper = NbtStorageCodec.sealToDropItem(payloadSlots, lookup)
        val filledBundle = ItemStack(Items.BUNDLE, 1).apply {
            set(
                DataComponents.BUNDLE_CONTENTS,
                BundleContents(listOf(ItemStackTemplate.fromNonEmptyStack(ItemStack(Items.STONE, 1))))
            )
        }
        val filledChest = ItemStack(Items.CHEST, 1).apply {
            set(
                DataComponents.CONTAINER,
                ItemContainerContents.fromItems(listOf(ItemStack(Items.GOLD_INGOT, 1)))
            )
        }

        if (NbtStorageCodec.readSealedSlotCount(sealedForHopper) != 1 ||
            !ItemComponentStorageCodec.isNestedStorageItem(sealedForHopper)
        ) {
            helper.fail(Component.literal("Failed to construct sealed suit:nbt_storage item for nesting guard test"))
            return
        }
        for (blockedStack in listOf(sealedForHopper, filledBundle, filledChest)) {
            if (blockedShulkerBe.canPlaceItemThroughFace(0, blockedStack, Direction.UP)) {
                helper.fail(Component.literal("INV-STR-003 failed: ShulkerBoxNestingGuardMixin allowed ${blockedStack.item}"))
                return
            }
        }
        val emptyVanillaContainers = listOf(
            ItemStack(Items.CHEST, 1),
            ItemStack(Items.HOPPER, 1),
            ItemStack(Items.BARREL, 1),
            ItemStack(Items.FURNACE, 1),
            ItemStack(Items.BUNDLE, 1)
        )
        for (allowedStack in emptyVanillaContainers + listOf(ItemStack(Items.EMERALD, 1))) {
            if (!allowedShulkerBe.canPlaceItemThroughFace(0, allowedStack, Direction.UP)) {
                helper.fail(Component.literal("ShulkerBoxNestingGuardMixin falsely rejected empty/normal ${allowedStack.item}"))
                return
            }
        }

        blockedHopperBe.setItem(0, sealedForHopper)
        blockedHopperBe.setItem(1, filledBundle)
        blockedHopperBe.setItem(2, filledChest)
        blockedDropperBe.setItem(0, sealedForDropper)

        allowedHopperBe.setItem(0, emptyVanillaContainers[0]) // CHEST
        allowedHopperBe.setItem(1, emptyVanillaContainers[1]) // HOPPER
        allowedHopperBe.setItem(2, emptyVanillaContainers[2]) // BARREL
        allowedHopperBe.setItem(3, emptyVanillaContainers[3]) // FURNACE
        allowedDropperBe.setItem(0, emptyVanillaContainers[4]) // BUNDLE

        helper.setBlock(blockedRedstoneRel, Blocks.REDSTONE_BLOCK)
        helper.setBlock(allowedRedstoneRel, Blocks.REDSTONE_BLOCK)

        helper.runAfterDelay(35L) {
            val blockedShulkerEmpty = (0 until blockedShulkerBe.containerSize).all { blockedShulkerBe.getItem(it).isEmpty }
            if (!blockedShulkerEmpty) {
                helper.fail(Component.literal("INV-STR-003 failed: blocked nested storage entered vanilla ShulkerBox"))
                return@runAfterDelay
            }
            val hopperSlot0 = blockedHopperBe.getItem(0)
            val hopperSlot1 = blockedHopperBe.getItem(1)
            val hopperSlot2 = blockedHopperBe.getItem(2)
            if (hopperSlot0.item != NbtStorageItems.NBT_STORAGE_ITEM ||
                NbtStorageCodec.readSealedSlotCount(hopperSlot0) != 1 ||
                hopperSlot1.item != Items.BUNDLE ||
                hopperSlot2.item != Items.CHEST
            ) {
                helper.fail(
                    Component.literal(
                        "Expected sealed nbt_storage, filled bundle, and filled chest to remain blocked in Hopper (got $hopperSlot0, $hopperSlot1, $hopperSlot2)"
                    )
                )
                return@runAfterDelay
            }
            val dropperRemaining = blockedDropperBe.getItem(0)
            if (dropperRemaining.isEmpty || dropperRemaining.item != NbtStorageItems.NBT_STORAGE_ITEM ||
                NbtStorageCodec.readSealedSlotCount(dropperRemaining) != 1
            ) {
                helper.fail(Component.literal("Expected sealed nbt_storage to remain blocked in Dropper, got $dropperRemaining"))
                return@runAfterDelay
            }

            val insertedItems = (0 until allowedShulkerBe.containerSize)
                .map { allowedShulkerBe.getItem(it) }
                .filter { !it.isEmpty }
                .map { it.item }
                .toSet()
            val expectedEmptyTypes = setOf(Items.CHEST, Items.HOPPER, Items.BARREL, Items.FURNACE, Items.BUNDLE)
            if (!insertedItems.containsAll(expectedEmptyTypes)) {
                helper.fail(
                    Component.literal(
                        "Expected empty vanilla containers $expectedEmptyTypes in ShulkerBox via live hopper/dropper transfer, got $insertedItems"
                    )
                )
                return@runAfterDelay
            }
            if (!allowedHopperBe.isEmpty || !allowedDropperBe.isEmpty) {
                helper.fail(Component.literal("Expected allowed empty vanilla containers to fully drain from hopper & dropper"))
                return@runAfterDelay
            }
            helper.succeed()
        }
    }

    @GameTest(maxTicks = 40)
    fun nbtStorageAndArmoryEnforceWithdrawOnlyAndExplosionSafety(helper: GameTestHelper) {
        val relStorage = BlockPos(2, 2, 2)
        val relArmory = BlockPos(4, 2, 2)
        val relCobble = BlockPos(3, 2, 3)
        val relPig = BlockPos(2, 2, 3)

        val absStorage = helper.absolutePos(relStorage)
        val absArmory = helper.absolutePos(relArmory)
        val absCobble = helper.absolutePos(relCobble)
        val dim = helper.level.dimension()

        helper.setBlock(relStorage, NbtStorageItems.NBT_STORAGE_BLOCK)
        helper.setBlock(relArmory, SuitItems.ARMORY_STATION_BLOCK)
        helper.setBlock(relCobble, Blocks.COBBLESTONE)

        val storageBe = helper.level.getBlockEntity(absStorage) as? NbtStorageBlockEntity
            ?: return helper.fail(Component.literal("Expected NbtStorageBlockEntity at $absStorage"))
        val armoryBe = helper.level.getBlockEntity(absArmory) as? ArmoryStationBlockEntity
            ?: return helper.fail(Component.literal("Expected ArmoryStationBlockEntity at $absArmory"))

        val lookup = helper.level.registryAccess()
        val (depRes, depMoved) = storageBe.tryDeposit(ItemStack(Items.DIAMOND, 4), lookup)
        if (!depRes.allowed || depMoved != 4) {
            return helper.fail(Component.literal("Failed to seed NbtStorageBlockEntity: ${depRes.reason}"))
        }
        val coreDef = SuitPartRegistry.findCore(SuitPartCatalog.CORE_STANDARD_MK1_ID)
            ?: return helper.fail(Component.literal("Missing core_standard_mk1 in SuitPartRegistry"))
        armoryBe.storeWorkspace(
            PersistedArmoryWorkspace(
                primary = SuitCoreItem.createCoreStack(UUID.randomUUID(), coreDef),
                armorBySlot = mapOf(EquipmentSlot.HEAD to ItemStack(Items.IRON_HELMET, 1)),
                coreParts = listOf(
                    SuitPartItem.createPartStack(SuitPartCatalog.ARMOR_STF_NANOMESH_ID),
                    SuitPartItem.createPartStack(SuitPartCatalog.PROP_TVC_VECTOR_ID),
                    SuitPartItem.createPartStack(SuitPartCatalog.FRAME_SERVO_STABILIZER_ID)
                ),
                softwareParts = listOf(
                    SuitPartItem.createPartStack(SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID)
                )
            )
        )

        val protectedPig = helper.spawn(EntityTypes.PIG, relPig).apply { isNoAi = true }
        val tenant = mockConnectedServerPlayer(helper)
        val outsider = mockConnectedServerPlayer(helper)
        val tenantPos = helper.absolutePos(BlockPos(3, 2, 1))
        tenant.setPos(tenantPos.x + 0.5, tenantPos.y.toDouble(), tenantPos.z + 0.5)
        outsider.setPos(tenantPos.x + 0.5, tenantPos.y.toDouble(), tenantPos.z + 0.5)

        val now = Instant.now()
        val zoneId = UUID.randomUUID()
        val graceLease = ZoneLeaseRecord(
            leaseId = UUID.randomUUID(),
            zoneId = zoneId,
            tenantUuid = tenant.uuid,
            leaseType = LeaseType.CABIN_LEASE,
            permissionsMask = ZonePermission.ALL_MASK,
            grantedBy = outsider.uuid,
            createdAt = now.minusSeconds(120),
            expiresAt = now.minusSeconds(60),
            graceEndsAt = now.plusSeconds(3600),
            revokedAt = null,
            evictionDispatchedAt = null
        )
        registerProtectedBox(
            helper = helper,
            relMin = BlockPos(1, 1, 1),
            relMax = BlockPos(4, 3, 4),
            flags = mapOf(
                ZoneFlag.EXPLOSION_BLOCK_DAMAGE to FlagValue.DENY,
                ZoneFlag.EXPLOSION_ENTITY_DAMAGE to FlagValue.DENY,
                ZoneFlag.BLOCK_BREAK to FlagValue.DENY,
                ZoneFlag.CONTAINER_ACCESS to FlagValue.DENY,
                ZoneFlag.ARMORY_STATION to FlagValue.ALLOW
            ),
            leases = listOf(graceLease),
            zoneIdOverride = zoneId
        )

        var unprotectedPig: net.minecraft.world.entity.animal.pig.Pig? = null
        var zoneUnregistered = false
        try {
            // 1. Stateless SuitGuiApi.evaluateBlockContainerAccess: outsider = DENY, tenant = WITHDRAW_ONLY
            if (SuitGuiApi.evaluateBlockContainerAccess(outsider, helper.level, absStorage) != ContainerAccessLevel.DENY ||
                SuitGuiApi.evaluateBlockContainerAccess(outsider, helper.level, absArmory) != ContainerAccessLevel.DENY
            ) {
                helper.fail(Component.literal("INV-ZONE-002/005 failed: outsider must receive DENY on NbtStorage and ArmoryStation"))
                return
            }
            if (SuitGuiApi.evaluateBlockContainerAccess(tenant, helper.level, absStorage) != ContainerAccessLevel.WITHDRAW_ONLY ||
                SuitGuiApi.evaluateBlockContainerAccess(tenant, helper.level, absArmory) != ContainerAccessLevel.WITHDRAW_ONLY
            ) {
                helper.fail(Component.literal("INV-ZONE-002/005 failed: grace tenant must receive WITHDRAW_ONLY"))
                return
            }

            // Outsider blocked on both UseBlockCallback and direct NbtStorageGui.open
            val storageHit = BlockHitResult(Vec3.atCenterOf(absStorage), Direction.UP, absStorage, false)
            val armoryHit = BlockHitResult(Vec3.atCenterOf(absArmory), Direction.UP, absArmory, false)
            if (UseBlockCallback.EVENT.invoker().interact(outsider, helper.level, InteractionHand.MAIN_HAND, storageHit) != InteractionResult.FAIL ||
                UseBlockCallback.EVENT.invoker().interact(outsider, helper.level, InteractionHand.MAIN_HAND, armoryHit) != InteractionResult.FAIL ||
                NbtStorageGui.open(outsider, storageBe, dim, absStorage)
            ) {
                helper.fail(Component.literal("INV-ZONE-005 failed: outsider was not denied access to NbtStorage / ArmoryStation"))
                return
            }

            // 2. Tenant WITHDRAW_ONLY on NbtStorageGui via real ServerboundContainerClickPacket dispatch
            tenant.inventory.setItem(0, ItemStack(Items.GOLD_INGOT, 1))
            if (!NbtStorageGui.open(tenant, storageBe, dim, absStorage)) {
                helper.fail(Component.literal("Grace tenant failed to open NbtStorageGui in WITHDRAW_ONLY"))
                return
            }
            val nbtGui = (tenant.containerMenu as? SlotBasedWrapperMenu)?.backingGui as? NbtStorageGui
                ?: return helper.fail(Component.literal("Expected NbtStorageGui backing"))
            // 9x3 NbtStorageGui: slot 54 maps to hotbar slot 0 (PICKUP & QUICK_MOVE deposits blocked)
            sendContainerClickPacket(tenant, slot = 54, button = 0, input = ContainerInput.PICKUP)
            sendContainerClickPacket(tenant, slot = 54, button = 0, input = ContainerInput.QUICK_MOVE)
            if (tenant.inventory.getItem(0).item != Items.GOLD_INGOT || !storageBe.snapshotSlot(1).isEmpty) {
                helper.fail(Component.literal("WITHDRAW_ONLY failed: bottom-slot deposit into NbtStorage was not blocked"))
                return
            }
            // Non-PICKUP/QUICK_MOVE click (THROW) on top slot 0 must not withdraw
            sendContainerClickPacket(tenant, slot = 0, button = 0, input = ContainerInput.THROW)
            if (storageBe.snapshotSlot(0).isEmpty || tenant.inventory.countItem(Items.DIAMOND) != 0) {
                helper.fail(Component.literal("NbtStorageGui click gate allowed THROW action on top slot"))
                return
            }
            // Withdraw 4 diamonds from storage slot 0 via real PICKUP packet
            sendContainerClickPacket(tenant, slot = 0, button = 0, input = ContainerInput.PICKUP)
            if (!storageBe.snapshotSlot(0).isEmpty || tenant.inventory.countItem(Items.DIAMOND) != 4) {
                helper.fail(Component.literal("WITHDRAW_ONLY failed: tenant could not withdraw diamonds from NbtStorage"))
                return
            }
            tenant.closeContainer()

            // 3. Tenant WITHDRAW_ONLY on SuitArmoryGui, ArmorySoftwareGui, and ArmoryBlueprintGui via real packet dispatch
            tenant.inventory.setItem(1, ItemStack(Items.IRON_CHESTPLATE, 1))
            tenant.inventory.setItem(2, SuitPartItem.createPartStack(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID))
            tenant.inventory.setItem(
                3,
                SuitLoadoutBlueprintCodec.createPaperStack(
                    SuitLoadoutBlueprintPayload.fromPreset(SuitPartCatalog.PRESET_MOBILITY)
                )
            )
            tenant.inventory.setItem(4, SuitPartItem.createPartStack(SuitPartCatalog.SOFTWARE_BALLISTIC_COPILOT_ID))
            tenant.inventory.setItem(5, ItemStack(Items.PAPER, 1))

            SuitArmoryGui.open(tenant, stationPos = absArmory, stationLevelKey = dim)
            val armoryGui = (tenant.containerMenu as? SlotBasedWrapperMenu)?.backingGui as? SuitArmoryGui
                ?: return helper.fail(Component.literal("Expected SuitArmoryGui to open for WITHDRAW_ONLY tenant"))

            // Bottom-slot deposit into SuitArmoryGui (screen slot 82 -> hotbar slot 1) blocked for PICKUP & QUICK_MOVE
            sendContainerClickPacket(tenant, slot = 82, button = 0, input = ContainerInput.PICKUP)
            sendContainerClickPacket(tenant, slot = 82, button = 0, input = ContainerInput.QUICK_MOVE)
            if (tenant.inventory.getItem(1).item != Items.IRON_CHESTPLATE ||
                !armoryGui.session.armorStack(EquipmentSlot.CHEST).isEmpty
            ) {
                helper.fail(Component.literal("WITHDRAW_ONLY failed: deposit into SuitArmoryGui was not blocked"))
                return
            }
            // Withdraw stored helmet from slot 0 via real PICKUP packet
            sendContainerClickPacket(tenant, slot = 0, button = 0, input = ContainerInput.PICKUP)
            if (tenant.inventory.countItem(Items.IRON_HELMET) != 1 ||
                !armoryGui.session.armorStack(EquipmentSlot.HEAD).isEmpty
            ) {
                helper.fail(Component.literal("WITHDRAW_ONLY failed: tenant could not withdraw stored helmet from SuitArmoryGui"))
                return
            }

            // Slot 49 (Commit button, armed with ANVIL) must NEVER execute on THROW (Q) or SWAP (1 / F)
            val original49 = armoryGui.getGuiElement(49)
                ?: return helper.fail(Component.literal("Expected Commit element at SuitArmoryGui slot 49"))
            if (original49.itemStack.item != Items.ANVIL) {
                helper.fail(Component.literal("Expected armed Commit button (ANVIL) at slot 49, got ${original49.itemStack.item}"))
                return
            }
            var slot49Callbacks = 0
            armoryGui.setSlot(
                49,
                GuiElementBuilder.from(original49.itemStack)
                    .setCallback { idx, clickType, action, gui ->
                        slot49Callbacks++
                        original49.guiCallback.click(idx, clickType, action, gui)
                    }
                    .build()
            )
            sendContainerClickPacket(tenant, slot = 49, button = 0, input = ContainerInput.THROW)
            sendContainerClickPacket(tenant, slot = 49, button = 0, input = ContainerInput.SWAP)
            sendContainerClickPacket(tenant, slot = 49, button = 40, input = ContainerInput.SWAP)
            if (armoryGui.click(49, ClickType.DROP, ContainerInput.THROW) ||
                armoryGui.click(49, ClickType.NUM_KEY_1, ContainerInput.SWAP) ||
                slot49Callbacks != 0 ||
                armoryGui.session.isCommitting ||
                armoryGui.session.committed ||
                !armoryGui.session.escrow.isEditable
            ) {
                helper.fail(Component.literal("SuitArmoryGui slot 49 allowed THROW/SWAP to trigger Commit callback ($slot49Callbacks)"))
                return
            }

            // Switch to ArmorySoftwareGui via slot 41 and verify WITHDRAW_ONLY bottom-deposit block + top-slot withdrawal
            sendContainerClickPacket(tenant, slot = 41, button = 0, input = ContainerInput.PICKUP)
            val softwareGui = (tenant.containerMenu as? SlotBasedWrapperMenu)?.backingGui as? ArmorySoftwareGui
                ?: return helper.fail(Component.literal("Expected ArmorySoftwareGui after clicking slot 41"))
            // Bottom slot 85 = 54 + 27 + 4 -> hotbar slot 4 (SOFTWARE_BALLISTIC_COPILOT_ID)
            sendContainerClickPacket(tenant, slot = 85, button = 0, input = ContainerInput.PICKUP)
            sendContainerClickPacket(tenant, slot = 85, button = 0, input = ContainerInput.QUICK_MOVE)
            if (SuitPartItem.readPartId(tenant.inventory.getItem(4)) != SuitPartCatalog.SOFTWARE_BALLISTIC_COPILOT_ID ||
                armoryGui.session.softwareInstalledCount() != 1
            ) {
                helper.fail(Component.literal("WITHDRAW_ONLY failed: bottom-slot chip deposit into ArmorySoftwareGui was not blocked"))
                return
            }
            // Withdraw preloaded SOFTWARE_THERMAL_GOVERNOR_ID from top slot 9
            sendContainerClickPacket(tenant, slot = 9, button = 0, input = ContainerInput.PICKUP)
            val retrievedGovernor = (0 until tenant.inventory.containerSize).any { idx ->
                SuitPartItem.readPartId(tenant.inventory.getItem(idx)) == SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID
            }
            if (armoryGui.session.softwareInstalledCount() != 0 || !retrievedGovernor) {
                helper.fail(Component.literal("WITHDRAW_ONLY failed: tenant could not withdraw software chip from ArmorySoftwareGui"))
                return
            }
            // THROW on back button (45) must not switch GUIs; PICKUP returns to SuitArmoryGui
            sendContainerClickPacket(tenant, slot = 45, button = 0, input = ContainerInput.THROW)
            if (!softwareGui.isOpen) {
                helper.fail(Component.literal("ArmorySoftwareGui slot 45 reacted to ContainerInput.THROW"))
                return
            }
            sendContainerClickPacket(tenant, slot = 45, button = 0, input = ContainerInput.PICKUP)
            val returnedArmoryGui = (tenant.containerMenu as? SlotBasedWrapperMenu)?.backingGui as? SuitArmoryGui
                ?: return helper.fail(Component.literal("Expected SuitArmoryGui after clicking ArmorySoftwareGui slot 45"))

            // Switch to ArmoryBlueprintGui via slot 39 and verify WITHDRAW_ONLY blocks official preset (0) & paper (84)
            sendContainerClickPacket(tenant, slot = 39, button = 0, input = ContainerInput.PICKUP)
            val bpGui = (tenant.containerMenu as? SlotBasedWrapperMenu)?.backingGui as? ArmoryBlueprintGui
                ?: return helper.fail(Component.literal("Expected ArmoryBlueprintGui after clicking slot 39"))
            sendContainerClickPacket(tenant, slot = 0, button = 0, input = ContainerInput.PICKUP)
            sendContainerClickPacket(tenant, slot = 84, button = 0, input = ContainerInput.PICKUP)
            if (returnedArmoryGui.session.hasPartLoaded(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID) ||
                SuitPartItem.readPartId(tenant.inventory.getItem(2)) != SuitPartCatalog.TACTICAL_PHASE_BLINK_ID
            ) {
                helper.fail(Component.literal("INV-ZONE-005 failed: ArmoryBlueprintGui auto-fill bypassed WITHDRAW_ONLY"))
                return
            }

            // Transition lease to EXPIRED -> tenant becomes DENY -> real click packet closes open GUI immediately
            updateProtectedBoxLeases(
                zoneId,
                listOf(graceLease.copy(graceEndsAt = now.minusSeconds(1)))
            )
            if (SuitGuiApi.evaluateBlockContainerAccess(tenant, helper.level, absArmory) != ContainerAccessLevel.DENY) {
                helper.fail(Component.literal("INV-ZONE-002 failed: expired lease did not transition tenant to DENY"))
                return
            }
            sendContainerClickPacket(tenant, slot = 0, button = 0, input = ContainerInput.PICKUP)
            if (bpGui.isOpen || tenant.containerMenu !== tenant.inventoryMenu) {
                helper.fail(Component.literal("INV-ZONE-002 failed: DENY click did not close open ArmoryBlueprintGui"))
                return
            }

            // Post-DENY closed-GUI guard: callbacks on 9..26, 49, 50, 51 (plus 0, 45) must NOT execute or mutate state
            drainOutboundPackets(tenant)
            for (slot in (9..26) + listOf(0, 45, 49, 50, 51)) {
                if (bpGui.click(slot, ClickType.MOUSE_LEFT, ContainerInput.PICKUP)) {
                    helper.fail(Component.literal("Closed ArmoryBlueprintGui click($slot) returned true after DENY"))
                    return
                }
                val callback = bpGui.getGuiElement(slot)?.guiCallback
                if (callback != null) {
                    callback.click(slot, ClickType.MOUSE_LEFT, ContainerInput.PICKUP, bpGui)
                    if (slot in 9..26) {
                        callback.click(slot, ClickType.MOUSE_RIGHT, ContainerInput.PICKUP, bpGui)
                        callback.click(slot, ClickType.MOUSE_LEFT_SHIFT, ContainerInput.QUICK_MOVE, bpGui)
                    }
                }
            }
            val leakedPackets = drainOutboundPackets(tenant)
            if (leakedPackets.isNotEmpty() ||
                tenant.inventory.getItem(5).item != Items.PAPER ||
                tenant.inventory.getItem(5).count != 1 ||
                SuitLoadoutBlueprintCodec.readPaperStack(tenant.inventory.getItem(5)) != null ||
                returnedArmoryGui.session.hasPartLoaded(SuitPartCatalog.TACTICAL_PHASE_BLINK_ID) ||
                bpGui.isOpen ||
                tenant.containerMenu !== tenant.inventoryMenu
            ) {
                helper.fail(
                    Component.literal(
                        "INV-ZONE-002 failed: post-DENY ArmoryBlueprintGui callbacks mutated state or emitted ${leakedPackets.size} packets"
                    )
                )
                return
            }

            // 4. ZoneExplosionMixin (@WrapOperation hurtEntities + interactWithBlocks) protection inside zone
            helper.level.explode(
                null,
                absCobble.x + 0.5,
                absCobble.y + 1.5,
                absCobble.z + 0.5,
                4.0f,
                Level.ExplosionInteraction.TNT
            )
            helper.assertBlockPresent(Blocks.COBBLESTONE, relCobble)
            helper.assertBlockPresent(NbtStorageItems.NBT_STORAGE_BLOCK, relStorage)
            helper.assertBlockPresent(SuitItems.ARMORY_STATION_BLOCK, relArmory)
            if (!protectedPig.isAlive || protectedPig.health < protectedPig.maxHealth) {
                helper.fail(Component.literal("ZoneExplosionMixin @WrapOperation failed: protected entity took explosion damage"))
                return
            }

            // 5. Unprotected explosion destroys blocks, spawns normal cobblestone drops, and hits unprotected entities
            helper.setBlock(relStorage, Blocks.AIR)
            helper.setBlock(relArmory, Blocks.AIR)
            protectedPig.discard()
            unregisterZone(zoneId)
            zoneUnregistered = true

            helper.level.getEntitiesOfClass(ItemEntity::class.java, AABB(absCobble).inflate(5.0))
                .forEach { it.discard() }
            val spawnedUnprotectedPig = helper.spawn(EntityTypes.PIG, relPig).apply { isNoAi = true }
            unprotectedPig = spawnedUnprotectedPig

            helper.level.explode(
                null,
                absCobble.x + 0.5,
                absCobble.y + 1.5,
                absCobble.z + 0.5,
                4.0f,
                Level.ExplosionInteraction.TNT
            )

            helper.runAfterDelay(5L) {
                try {
                    helper.assertBlockNotPresent(Blocks.COBBLESTONE, relCobble)
                    val cobbleDrops = helper.level.getEntitiesOfClass(ItemEntity::class.java, AABB(absCobble).inflate(6.0))
                        .filter { it.item.item == Items.COBBLESTONE }
                    if (cobbleDrops.isEmpty()) {
                        helper.fail(Component.literal("ZoneExplosionMixin failed: unprotected explosion did not produce normal block drops"))
                        return@runAfterDelay
                    }
                    if (spawnedUnprotectedPig.isAlive) {
                        helper.fail(Component.literal("ZoneExplosionMixin @WrapOperation failed: unprotected entity was shielded from explosion"))
                        return@runAfterDelay
                    }
                    helper.succeed()
                } finally {
                    spawnedUnprotectedPig.discard()
                    tenant.closeContainer()
                    outsider.closeContainer()
                }
            }
        } catch (t: Throwable) {
            protectedPig.discard()
            unprotectedPig?.discard()
            tenant.closeContainer()
            outsider.closeContainer()
            if (!zoneUnregistered) unregisterZone(zoneId)
            throw t
        }
    }

    @GameTest(maxTicks = 400)
    fun combatWeaponInputDoesNotFireHiddenGunInExosuitCombatMode(helper: GameTestHelper) {
        val player = mockConnectedServerPlayer(helper)
        val spawnPos = helper.absolutePos(BlockPos(2, 2, 2))
        player.setPos(spawnPos.x + 0.5, spawnPos.y.toDouble(), spawnPos.z + 0.5)

        val assembly = SuitAssemblyComposer.composePreset(SuitPartCatalog.PRESET_MOBILITY)
        val suitStack = ExosuitCarrierItem.createAssembledCarrierStack(
            suitUuid = UUID.randomUUID(),
            assembly = assembly
        )
        player.setItemSlot(EquipmentSlot.CHEST, suitStack)

        val gunStack = SfWeaponItem.createStack("pulse_carbine_mk1").also { stack ->
            val st = requireNotNull(SfWeaponItem.readState(stack))
            SfWeaponItem.writeState(stack, st.copy(fireMode = FireMode.AUTO))
        }
        val initialRounds = requireNotNull(SfWeaponItem.readState(gunStack)).rounds
        player.inventory.setItem(0, gunStack)
        player.inventory.setItem(5, SfAmmoItem.createStack("pulse_cell_std", 16))
        player.inventory.selectedSlot = 0

        fun cleanupCombatTestPlayer() {
            player.isShiftKeyDown = false
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY)
            player.inventory.setItem(5, ItemStack.EMPTY)
            player.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY)
            SuitCombatModeController.clearPlayer(player.uuid)
            SuitFlightController.onSuitUnequipped(player)
            CombatWorldRuntime.clearPlayer(player)
        }

        // Wait >= 10 ticks AND >= 450ms (> 400ms weapon drawTimeMs, immune to GameTestServer catch-up ticks)
        val equipStartMs = CombatTagTracker.monotonicMillis()
        runAfterTicksAndMs(helper, minTicks = 10L, startMs = equipStartMs, minElapsedMs = 450L) {
            try {
                if (!CombatWorldRuntime.isHoldingSfWeapon(player) || SuitCombatModeController.isInCombatMode(player.uuid)) {
                    cleanupCombatTestPlayer()
                    helper.fail(Component.literal("Expected player to hold SF weapon outside Combat Mode before toggle"))
                    return@runAfterTicksAndMs
                }

                // 1. Fire once & latch triggerDown = true via CombatWeaponInputMixin
                player.connection.handleUseItem(
                    ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 1, player.yRot, player.xRot)
                )
                val roundsAfterInitialShot = SfWeaponItem.readState(player.mainHandItem)?.rounds ?: -1
                if (roundsAfterInitialShot != initialRounds - 1) {
                    cleanupCombatTestPlayer()
                    helper.fail(
                        Component.literal(
                            "Expected SfWeaponItem to fire 1 shot before Combat Mode (initial=$initialRounds, after=$roundsAfterInitialShot)"
                        )
                    )
                    return@runAfterTicksAndMs
                }

                // 2. Start tactical reload (unsneaked F) BEFORE entering Combat Mode -> Combat Mode must cancel reload
                player.isShiftKeyDown = false
                player.connection.handlePlayerAction(
                    ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
                        BlockPos.ZERO,
                        Direction.DOWN,
                        2
                    )
                )

                // 3. Toggle Exosuit Combat Mode via Sneak + F (ServerGamePacketListenerCombatMixin)
                player.isShiftKeyDown = true
                player.connection.handlePlayerAction(
                    ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
                        BlockPos.ZERO,
                        Direction.DOWN,
                        3
                    )
                )
                player.isShiftKeyDown = false

                if (!SuitCombatModeController.isInCombatMode(player.uuid)) {
                    cleanupCombatTestPlayer()
                    helper.fail(Component.literal("Expected Sneak+F to activate Exosuit Combat Mode"))
                    return@runAfterTicksAndMs
                }
                if (CombatWorldRuntime.isHoldingSfWeapon(player)) {
                    cleanupCombatTestPlayer()
                    helper.fail(Component.literal("INV-COMBAT-HUD-SAFE failed: CombatWorldRuntime.isHoldingSfWeapon remained true in Combat Mode"))
                    return@runAfterTicksAndMs
                }

                // 4. Simulate held right-click / use-on / left-click / drop packets while in Combat Mode
                val blockAbs = helper.absolutePos(BlockPos(2, 1, 2))
                player.connection.handleUseItem(
                    ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 4, player.yRot, player.xRot)
                )
                player.connection.handleUseItemOn(
                    ServerboundUseItemOnPacket(
                        InteractionHand.MAIN_HAND,
                        BlockHitResult(Vec3.atCenterOf(blockAbs), Direction.UP, blockAbs, false),
                        5
                    )
                )
                player.connection.handlePlayerAction(
                    ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                        blockAbs,
                        Direction.UP,
                        6
                    )
                )
                player.connection.handlePlayerAction(
                    ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.DROP_ITEM,
                        BlockPos.ZERO,
                        Direction.DOWN,
                        7
                    )
                )

                // 5. Advance >= 25 ticks AND >= 1250ms (> 1150ms tacticalFeedMs): neither hidden fire nor free reload occurs
                val combatEnteredMs = CombatTagTracker.monotonicMillis()
                runAfterTicksAndMs(helper, minTicks = 25L, startMs = combatEnteredMs, minElapsedMs = 1250L) {
                    try {
                        player.connection.handleUseItem(
                            ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 8, player.yRot, player.xRot)
                        )
                        val roundsDuringCombatMode = SfWeaponItem.readState(player.inventory.getItem(0))?.rounds ?: -1
                        val reserveAmmoCount = player.inventory.getItem(5).count
                        if (roundsDuringCombatMode != roundsAfterInitialShot || reserveAmmoCount != 16) {
                            cleanupCombatTestPlayer()
                            helper.fail(
                                Component.literal(
                                    "INV-COMBAT-HUD-SAFE/CMB-004 failed: hidden gun fired or reloaded in Combat Mode (expectedRounds=$roundsAfterInitialShot, actualRounds=$roundsDuringCombatMode, reserve=$reserveAmmoCount)"
                                )
                            )
                            return@runAfterTicksAndMs
                        }
                        if (CombatWorldRuntime.isHoldingSfWeapon(player) || !SuitCombatModeController.isInCombatMode(player.uuid)) {
                            cleanupCombatTestPlayer()
                            helper.fail(Component.literal("Expected Combat Mode to remain active and suppress CombatWorldRuntime"))
                            return@runAfterTicksAndMs
                        }

                        // 6. Exit Combat Mode via Sneak + F -> same-tick UseItem suppressed (M-6), 1L blocked by drawTimeMs=400ms, >=9L & >=450ms fires
                        player.isShiftKeyDown = true
                        player.connection.handlePlayerAction(
                            ServerboundPlayerActionPacket(
                                ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
                                BlockPos.ZERO,
                                Direction.DOWN,
                                9
                            )
                        )
                        player.isShiftKeyDown = false

                        if (SuitCombatModeController.isInCombatMode(player.uuid) || !CombatWorldRuntime.isHoldingSfWeapon(player)) {
                            cleanupCombatTestPlayer()
                            helper.fail(Component.literal("Expected Sneak+F exit to restore SF weapon handling"))
                            return@runAfterTicksAndMs
                        }
                        player.connection.handleUseItem(
                            ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 10, player.yRot, player.xRot)
                        )
                        val roundsSameTickAfterExit = SfWeaponItem.readState(player.mainHandItem)?.rounds ?: -1
                        if (roundsSameTickAfterExit != roundsAfterInitialShot) {
                            cleanupCombatTestPlayer()
                            helper.fail(
                                Component.literal(
                                    "M-6 failed: same-tick UseItem was not suppressed on Combat Mode exit (expected=$roundsAfterInitialShot, actual=$roundsSameTickAfterExit)"
                                )
                            )
                            return@runAfterTicksAndMs
                        }

                        helper.runAfterDelay(1L) {
                            try {
                                // At 1 tick (< 400ms drawTimeMs): must NOT fire yet
                                player.connection.handleUseItem(
                                    ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 11, player.yRot, player.xRot)
                                )
                                val roundsAt1Tick = SfWeaponItem.readState(player.mainHandItem)?.rounds ?: -1
                                if (roundsAt1Tick != roundsAfterInitialShot) {
                                    cleanupCombatTestPlayer()
                                    helper.fail(
                                        Component.literal(
                                            "drawTimeMs=400ms failed after Combat Mode exit: fired early at 1L (expected=$roundsAfterInitialShot, actual=$roundsAt1Tick)"
                                        )
                                    )
                                    return@runAfterDelay
                                }

                                // Wait >= 9 more ticks AND >= 450ms (>= 400ms drawTimeMs and > 250ms hold timeout): fires cleanly
                                val click1Ms = CombatTagTracker.monotonicMillis()
                                runAfterTicksAndMs(helper, minTicks = 9L, startMs = click1Ms, minElapsedMs = 450L) {
                                    try {
                                        player.connection.handleUseItem(
                                            ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 12, player.yRot, player.xRot)
                                        )
                                        val roundsAfterDrawDelay = SfWeaponItem.readState(player.mainHandItem)?.rounds ?: -1
                                        if (roundsAfterDrawDelay != roundsAfterInitialShot - 1) {
                                            helper.fail(
                                                Component.literal(
                                                    "Expected SfWeaponItem to resume normal firing after >=9L ticks post Combat Mode exit (expected=${roundsAfterInitialShot - 1}, actual=$roundsAfterDrawDelay)"
                                                )
                                            )
                                            return@runAfterTicksAndMs
                                        }
                                        helper.succeed()
                                    } finally {
                                        cleanupCombatTestPlayer()
                                    }
                                }
                            } catch (t: Throwable) {
                                cleanupCombatTestPlayer()
                                throw t
                            }
                        }
                    } catch (t: Throwable) {
                        cleanupCombatTestPlayer()
                        throw t
                    }
                }
            } catch (t: Throwable) {
                cleanupCombatTestPlayer()
                throw t
            }
        }
    }

    private fun runAfterTicksAndMs(
        helper: GameTestHelper,
        minTicks: Long,
        startMs: Long,
        minElapsedMs: Long,
        action: () -> Unit
    ) {
        fun step(remainingTicks: Long) {
            if (remainingTicks > 0L) {
                helper.runAfterDelay(remainingTicks) { step(0L) }
                return
            }
            if (CombatTagTracker.monotonicMillis() - startMs >= minElapsedMs) {
                action()
            } else {
                helper.runAfterDelay(1L) { step(0L) }
            }
        }
        step(minTicks)
    }

    @GameTest(maxTicks = 20)
    fun highAltitudeRaycastAndExplosionWorkAboveBuildHeight(helper: GameTestHelper) {
        val absBase = helper.absolutePos(BlockPos(2, 2, 2))
        val shooter = mockConnectedServerPlayer(helper).apply {
            setPos(absBase.x + 0.5, 325.0, absBase.z + 0.5)
            yRot = -90.0f
            xRot = 0.0f
            inventory.clearContent()
        }
        val directZombie = helper.spawn(EntityTypes.ZOMBIE, BlockPos(2, 2, 2)).apply {
            isNoAi = true
            isNoGravity = true
            setPos(absBase.x + 2.5, 325.0, absBase.z + 0.5)
        }
        val splashZombie = helper.spawn(EntityTypes.ZOMBIE, BlockPos(2, 2, 2)).apply {
            isNoAi = true
            isNoGravity = true
            setPos(absBase.x + 2.5, 325.0, absBase.z + 1.8)
        }

        try {
            // 1. LoadedChunkRaycast.clipLoaded at y = 325.0 (> maxY = 319) must return MISS (no synthetic wall/ceiling)
            val highFrom = Vec3(absBase.x + 0.5, 325.0, absBase.z + 0.5)
            val highTo = Vec3(absBase.x + 25.5, 325.0, absBase.z + 0.5)
            val highBlockPos = BlockPos.containing(highFrom)
            if (!helper.level.isOutsideBuildHeight(highBlockPos) || helper.level.isLoaded(highBlockPos)) {
                helper.fail(Component.literal("Precondition failed: expected y=325 to be outside build height and !level.isLoaded"))
                return
            }
            val highClip = LoadedChunkRaycast.clipLoaded(
                helper.level,
                ClipContext(highFrom, highTo, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, shooter)
            )
            if (highClip.type != HitResult.Type.MISS) {
                helper.fail(Component.literal("LoadedChunkRaycast at y=325 returned ${highClip.type} instead of MISS"))
                return
            }

            // 2. Exosuit/Combat HE explosion splash at y = 325.0 deals damage to nearby target cleanly
            val fired = CombatWorldRuntime.fireExosuitBallisticMuzzle(
                shooter = shooter,
                level = helper.level,
                partId = SuitPartCatalog.MUZZLE_ETC_RAIL_ID,
                weaponKey = "exosuit_etc_rail_mk1",
                defaultAmmoKey = "pulse_cell_he",
                bakedDamage = 8.0,
                maxRange = 32.0,
                origin = Vec3(absBase.x + 0.5, 325.9, absBase.z + 0.5),
                aimDir = Vec3(1.0, 0.0, 0.0)
            )
            if (!fired || directZombie.health >= directZombie.maxHealth || splashZombie.health >= splashZombie.maxHealth) {
                helper.fail(
                    Component.literal(
                        "High-altitude HE explosion failed at y=325.0 (fired=$fired, directHp=${directZombie.health}/${directZombie.maxHealth}, splashHp=${splashZombie.health}/${splashZombie.maxHealth})"
                    )
                )
                return
            }

            // 3. ZoneEnforcementController UseItemCallback fails closed across horizontal unloaded chunk boundaries without sync-loading
            val probeY = 200
            val startCx = absBase.x shr 4
            var loadedBoundaryCx: Int? = null
            for (dx in 0..64) {
                val cx = startCx + dx
                val loadedHere = helper.level.isLoaded(BlockPos((cx shl 4) + 15, probeY, absBase.z))
                val loadedNext = helper.level.isLoaded(BlockPos((cx + 1) shl 4, probeY, absBase.z))
                if (loadedHere && !loadedNext) {
                    loadedBoundaryCx = cx
                    break
                }
            }
            val cx = loadedBoundaryCx
                ?: return helper.fail(Component.literal("Could not locate loaded->unloaded chunk boundary along +X"))
            val edgeX = (cx shl 4) + 15
            val unloadedProbePos = BlockPos((cx + 1) shl 4, probeY, absBase.z)
            if (!helper.level.getBlockState(BlockPos(edgeX, probeY, absBase.z)).isAir ||
                !helper.level.getBlockState(BlockPos(edgeX, probeY + 1, absBase.z)).isAir
            ) {
                helper.fail(Component.literal("Expected open air at chunk boundary edge ($edgeX, $probeY, ${absBase.z})"))
                return
            }

            shooter.setPos(edgeX - 0.5, probeY.toDouble(), absBase.z + 0.5)
            shooter.yRot = -90.0f
            shooter.xRot = 0.0f
            shooter.setItemInHand(InteractionHand.MAIN_HAND, ItemStack(Items.WATER_BUCKET, 1))
            if (ZoneEnforcementController.isZoneAdmin(shooter)) {
                helper.fail(Component.literal("Mock test player unexpectedly has zone admin bypass"))
                return
            }
            val useResult = UseItemCallback.EVENT.invoker().interact(shooter, helper.level, InteractionHand.MAIN_HAND)
            if (useResult != InteractionResult.FAIL) {
                helper.fail(Component.literal("ZoneEnforcementController UseItemCallback failed open across unloaded chunk boundary: $useResult"))
                return
            }
            if (helper.level.isLoaded(unloadedProbePos)) {
                helper.fail(Component.literal("UseItemCallback synchronously loaded horizontal unloaded chunk at $unloadedProbePos"))
                return
            }
            helper.succeed()
        } finally {
            directZombie.discard()
            splashZombie.discard()
            shooter.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY)
            shooter.inventory.clearContent()
            CombatWorldRuntime.clearPlayer(shooter)
        }
    }

    private fun sendContainerClickPacket(
        player: ServerPlayer,
        slot: Int,
        button: Int,
        input: ContainerInput
    ) {
        val menu = player.containerMenu
        player.connection.handleContainerClick(
            ServerboundContainerClickPacket(
                menu.containerId,
                menu.stateId,
                slot.toShort(),
                button.toByte(),
                input,
                Int2ObjectMaps.emptyMap(),
                HashedStack.EMPTY
            )
        )
    }

    private fun drainOutboundPackets(player: ServerPlayer): List<Any> {
        val connField = ServerCommonPacketListenerImpl::class.java.getDeclaredField("connection").apply { isAccessible = true }
        val connection = connField.get(player.connection) as Connection
        val chField = Connection::class.java.getDeclaredField("channel").apply { isAccessible = true }
        val channel = chField.get(connection) as? EmbeddedChannel ?: return emptyList()
        val out = mutableListOf<Any>()
        while (true) {
            val msg = channel.outboundMessages().poll() ?: break
            out.add(msg)
        }
        return out
    }

    @Suppress("DEPRECATION") // MC 26.3 makeMockServerPlayer(GameType) leaves connection=null; makeMockServerPlayerInLevel attaches mock ServerGamePacketListenerImpl.
    private fun mockConnectedServerPlayer(helper: GameTestHelper): ServerPlayer =
        helper.makeMockServerPlayerInLevel()
}
