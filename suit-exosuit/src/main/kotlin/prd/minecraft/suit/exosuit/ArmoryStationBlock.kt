package prd.minecraft.suit.exosuit

import eu.pb4.polymer.core.api.block.PolymerBlock
import eu.pb4.polymer.core.api.item.PolymerItem
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.HolderLookup
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.BlockHitResult
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui

/**
 * Server-side Polymer Armory Station block (`suit:armory_station`, `REQ-3A1-005`).
 *
 * Projects as a vanilla Smithing Table so no client mod is needed. Right-clicking opens a
 * per-player transactional [SuitArmoryGui] workbench session, isolating public-station concurrency.
 */
class ArmoryStationBlock(properties: Properties) : Block(properties), PolymerBlock {

    override fun getPolymerBlockState(state: BlockState, context: PacketContext?): BlockState =
        Blocks.SMITHING_TABLE.defaultBlockState()

    override fun useWithoutItem(
        state: BlockState,
        level: Level,
        pos: BlockPos,
        player: Player,
        hitResult: BlockHitResult
    ): InteractionResult {
        if (level.isClientSide) return InteractionResult.SUCCESS
        val serverPlayer = player as? ServerPlayer ?: return InteractionResult.PASS

        val params = DynamicParameterRegistry.snapshot()
        if (params.armoryRequireZone) {
            val dimId = level.dimension().identifier().toString()
            val policy = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.evaluateSuitPolicy(
                playerUuid = serverPlayer.uuid,
                dimensionId = dimId,
                x = pos.x + 0.5,
                y = pos.y + 0.5,
                z = pos.z + 0.5,
                isAdminBypass = prd.minecraft.suit.zone.world.ZoneEnforcementController.isZoneAdmin(serverPlayer)
            )
            if (!policy.armoryStationAllowed) {
                serverPlayer.sendSystemMessage(
                    Component.literal("[Suit Armory] 이 무기고 설비는 허가된 안전구역/함선 구역(ARMORY_STATION) 내에서만 가동할 수 있습니다.")
                        .withStyle(ChatFormatting.RED)
                )
                return InteractionResult.CONSUME
            }
        }

        SuitArmoryGui.open(serverPlayer, stationPos = pos.immutable(), stationLevelKey = level.dimension())
        return InteractionResult.CONSUME
    }
}

class ArmoryStationBlockItem(
    block: Block,
    properties: Properties
) : BlockItem(block, properties), PolymerItem {

    override fun getPolymerItem(itemStack: ItemStack, context: PacketContext): Item =
        Items.SMITHING_TABLE

    override fun modifyBasePolymerItemStack(
        out: ItemStack,
        stack: ItemStack,
        context: PacketContext,
        lookup: HolderLookup.Provider
    ) {
        out.set(
            DataComponents.CUSTOM_NAME,
            Component.literal("Suit 무기고 설비 (Armory Station)").withStyle(ChatFormatting.GOLD)
        )
    }

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        tooltip.add(Component.literal("설치 후 우클릭하여 개인별 무기고 워크벤치를 엽니다.").withStyle(ChatFormatting.AQUA))
        tooltip.add(Component.literal("물리 코어·기능 부품·4부위 실물 갑옷을 직접 투입해 조립/튜닝합니다.").withStyle(ChatFormatting.GRAY))
    }
}
