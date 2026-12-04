package prd.minecraft.suit.exosuit.command

import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.exosuit.CipherCodeSpec
import prd.minecraft.suit.exosuit.CipherDecryptionResult
import prd.minecraft.suit.exosuit.CipherKeyAuthorization
import prd.minecraft.suit.exosuit.CipherKeyItem
import prd.minecraft.suit.exosuit.CipherRekeyResult
import prd.minecraft.suit.exosuit.DecryptionCodeSpec
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitCipherOperations
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * `/suit cipher` and `/suit admin cipher key` command builders (`INV-CIPHER-KEY`, `INV-THR-002`).
 *
 * All carrier/inventory operations run strictly on the Minecraft server thread.
 * - `info`: open to all players (full encryption UUID redacted unless key-holder or operator).
 * - `decrypt`, `rekey`, `unlock`, `admin cipher key`: operator-only (command-first verification phase).
 */
object SuitCipherSubcommand {
    private const val MAX_CIPHER_POWER_OR_STRENGTH: Long = 1_000_000_000L

    fun build(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("cipher")
            .then(
                Commands.literal("info")
                    .executes { ctx -> showCipherInfo(ctx.source, ctx.source.playerOrException) }
            )
            .then(
                Commands.literal("decrypt")
                    .requires(::hasAdminPermission)
                    .then(
                        Commands.argument("power", LongArgumentType.longArg(1L, MAX_CIPHER_POWER_OR_STRENGTH))
                            .executes { ctx ->
                                runDecrypt(
                                    player = ctx.source.playerOrException,
                                    power = LongArgumentType.getLong(ctx, "power"),
                                    codeId = "admin_decrypt"
                                )
                            }
                            .then(
                                Commands.argument("codeId", StringArgumentType.word())
                                    .executes { ctx ->
                                        runDecrypt(
                                            player = ctx.source.playerOrException,
                                            power = LongArgumentType.getLong(ctx, "power"),
                                            codeId = StringArgumentType.getString(ctx, "codeId")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("rekey")
                    .requires(::hasAdminPermission)
                    .then(
                        Commands.argument("strength", LongArgumentType.longArg(1L, MAX_CIPHER_POWER_OR_STRENGTH))
                            .executes { ctx ->
                                runRekey(
                                    player = ctx.source.playerOrException,
                                    strength = LongArgumentType.getLong(ctx, "strength"),
                                    rawEncryptionUuid = null
                                )
                            }
                            .then(
                                Commands.argument("encryptionUuid", StringArgumentType.word())
                                    .executes { ctx ->
                                        runRekey(
                                            player = ctx.source.playerOrException,
                                            strength = LongArgumentType.getLong(ctx, "strength"),
                                            rawEncryptionUuid = StringArgumentType.getString(ctx, "encryptionUuid")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("unlock")
                    .requires(::hasAdminPermission)
                    .executes { ctx -> runUnlock(ctx.source.playerOrException) }
            )

    fun buildAdminCipher(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("cipher")
            .then(
                Commands.literal("key")
                    .then(
                        Commands.argument("encryptionUuid", StringArgumentType.word())
                            .executes { ctx ->
                                mintKey(
                                    player = ctx.source.playerOrException,
                                    rawUuid = StringArgumentType.getString(ctx, "encryptionUuid"),
                                    label = "슈트 암호화 키"
                                )
                            }
                            .then(
                                Commands.argument("label", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        mintKey(
                                            player = ctx.source.playerOrException,
                                            rawUuid = StringArgumentType.getString(ctx, "encryptionUuid"),
                                            label = StringArgumentType.getString(ctx, "label").trim()
                                        )
                                    }
                            )
                    )
            )

    private fun hasAdminPermission(source: CommandSourceStack): Boolean =
        source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER) ||
            source.permissions().hasPermission(Permissions.COMMANDS_ADMIN)

    /**
     * Resolves the target suit stack: main hand first, then equipped chest slot.
     */
    private fun resolveTargetSuitStack(player: ServerPlayer): Pair<ItemStack, String>? {
        val mainHand = player.mainHandItem
        if (ExosuitCarrierItem.isActiveSuitStack(mainHand)) {
            return mainHand to "주 손"
        }
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        if (ExosuitCarrierItem.isActiveSuitStack(chest)) {
            return chest to "흉갑 슬롯"
        }
        return null
    }

    private fun showCipherInfo(source: CommandSourceStack, player: ServerPlayer): Int {
        val resolved = resolveTargetSuitStack(player)
        if (resolved == null) {
            player.sendSystemMessage(
                Component.literal("[Suit Cipher] 주 손에 들거나 장착 중인 활성 슈트가 없습니다.").withStyle(ChatFormatting.YELLOW)
            )
            return 0
        }
        val (stack, slotLabel) = resolved
        val carrier = SuitCarrierCodec.readActiveFromStack(stack) ?: return 0
        val cipher = carrier.cipher
        val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(player)

        player.sendSystemMessage(
            Component.literal(
                "[Suit Cipher] 대상($slotLabel): ${carrier.identity.displayName} (${carrier.identity.suitUuid.toString().take(8)})"
            ).withStyle(ChatFormatting.AQUA)
        )
        if (!cipher.isEncrypted) {
            player.sendSystemMessage(
                Component.literal("  상태: 비암호화 (누구나 기동 가능)").withStyle(ChatFormatting.GREEN)
            )
        } else {
            val encUuid = cipher.encryptionUuid!!
            val hasKey = CipherKeyAuthorization.canOperateSuit(cipher, heldKeys)
            val statusText = if (cipher.isDecrypted) "해독 완료 (추가 해독 불가)" else "잠김"
            val authText = if (hasKey) "키 소지 중 (기동 가능)" else "키 미소지 (기동 차단)"
            val uuidDisplay = if (hasKey || hasAdminPermission(source)) {
                encUuid.toString()
            } else {
                "${encUuid.toString().take(8)}... (미소지 보호)"
            }
            player.sendSystemMessage(
                Component.literal("  암호 UUID: $uuidDisplay").withStyle(ChatFormatting.LIGHT_PURPLE)
            )
            player.sendSystemMessage(
                Component.literal(
                    "  진행도: ${cipher.decryptionProgress}/${cipher.encryptionStrength} [$statusText] | $authText"
                ).withStyle(if (hasKey) ChatFormatting.GREEN else ChatFormatting.RED)
            )
        }
        return 1
    }

    private fun runDecrypt(player: ServerPlayer, power: Long, codeId: String): Int {
        if (!ServerSessionGuard.isLivePlayer(player)) {
            player.sendSystemMessage(Component.literal("[Suit Cipher] 사망 상태에서는 해독을 실행할 수 없습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val resolved = resolveTargetSuitStack(player)
        if (resolved == null) {
            player.sendSystemMessage(
                Component.literal("[Suit Cipher] 주 손에 들거나 장착 중인 활성 슈트가 없습니다.").withStyle(ChatFormatting.RED)
            )
            return 0
        }
        val (stack, slotLabel) = resolved
        val carrier = SuitCarrierCodec.readActiveFromStack(stack)
        if (carrier == null) {
            player.sendSystemMessage(Component.literal("[Suit Cipher] 유효한 슈트가 아닙니다.").withStyle(ChatFormatting.RED))
            return 0
        }

        val code = DecryptionCodeSpec(codeId = codeId, decryptionPower = power)
        val keyPreview = carrier.cipher.encryptionUuid?.let { CipherKeyItem.createKeyStack(it) }

        return when (
            val result = SuitCipherOperations.decryptStack(stack, code) {
                keyPreview != null && InventoryDelivery.canFitAll(player.inventory, keyPreview, 1)
            }
        ) {
            is CipherDecryptionResult.Progressed -> {
                player.inventory.setChanged()
                player.sendSystemMessage(
                    Component.literal(
                        "[Suit Cipher] ($slotLabel) 해독 진행 (${result.progress}/${result.strength}) [암호 ${result.encryptionUuid.toString().take(8)}]"
                    ).withStyle(ChatFormatting.YELLOW)
                )
                1
            }

            is CipherDecryptionResult.Completed -> {
                val keyStack = CipherKeyItem.createKeyStack(result.encryptionUuid)
                val inserted = InventoryDelivery.insertUpTo(player.inventory, keyStack, 1).inserted
                player.inventory.setChanged()
                if (inserted == 1) {
                    player.sendSystemMessage(
                        Component.literal(
                            "[Suit Cipher] ($slotLabel) 해독 완료 (${result.strength}/${result.strength})! 물리 암호화 키 [${result.encryptionUuid.toString().take(8)}] 1개를 지급했습니다."
                        ).withStyle(ChatFormatting.GREEN)
                    )
                } else {
                    player.sendSystemMessage(
                        Component.literal(
                            "[Suit Cipher] ($slotLabel) 해독은 완료되었으나 키 지급에 실패했습니다. 관리자에게 키(${result.encryptionUuid}) 재발급을 요청하세요."
                        ).withStyle(ChatFormatting.RED)
                    )
                }
                1
            }

            is CipherDecryptionResult.Rejected -> {
                player.sendSystemMessage(
                    Component.literal("[Suit Cipher] ($slotLabel) 해독 거부: ${result.reason}").withStyle(ChatFormatting.RED)
                )
                0
            }
        }
    }

    private fun runRekey(player: ServerPlayer, strength: Long, rawEncryptionUuid: String?): Int {
        if (!ServerSessionGuard.isLivePlayer(player)) {
            player.sendSystemMessage(Component.literal("[Suit Cipher] 사망 상태에서는 암호를 재설정할 수 없습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val resolved = resolveTargetSuitStack(player)
        if (resolved == null) {
            player.sendSystemMessage(
                Component.literal("[Suit Cipher] 주 손에 들거나 장착 중인 활성 슈트가 없습니다.").withStyle(ChatFormatting.RED)
            )
            return 0
        }
        val (stack, slotLabel) = resolved
        val nextUuid = if (rawEncryptionUuid == null) {
            UUID.randomUUID()
        } else {
            runCatching { UUID.fromString(rawEncryptionUuid) }.getOrNull() ?: run {
                player.sendSystemMessage(
                    Component.literal("[Suit Cipher] 유효하지 않은 암호 UUID입니다: $rawEncryptionUuid").withStyle(ChatFormatting.RED)
                )
                return 0
            }
        }

        val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(player)
        val newCipher = CipherCodeSpec(encryptionUuid = nextUuid, encryptionStrength = strength)
        val keyPreview = CipherKeyItem.createKeyStack(nextUuid)

        return when (
            val result = SuitCipherOperations.rekeyStack(stack, newCipher, heldKeys) {
                InventoryDelivery.canFitAll(player.inventory, keyPreview, 1)
            }
        ) {
            is CipherRekeyResult.Rekeyed -> {
                val keyStack = CipherKeyItem.createKeyStack(nextUuid)
                val inserted = InventoryDelivery.insertUpTo(player.inventory, keyStack, 1).inserted
                player.inventory.setChanged()
                if (inserted == 1) {
                    player.sendSystemMessage(
                        Component.literal(
                            "[Suit Cipher] ($slotLabel) 암호 재설정(Rekey) 완료! 새 암호 UUID: $nextUuid (강도 ${result.newStrength}) — 새 키 1개를 지급했습니다."
                        ).withStyle(ChatFormatting.GREEN)
                    )
                } else {
                    player.sendSystemMessage(
                        Component.literal(
                            "[Suit Cipher] ($slotLabel) 암호는 재설정되었으나 새 키 지급에 실패했습니다. (새 UUID: $nextUuid)"
                        ).withStyle(ChatFormatting.RED)
                    )
                }
                1
            }

            is CipherRekeyResult.Rejected -> {
                player.sendSystemMessage(
                    Component.literal("[Suit Cipher] ($slotLabel) 암호 재설정 거부: ${result.reason}").withStyle(ChatFormatting.RED)
                )
                0
            }
        }
    }

    private fun runUnlock(player: ServerPlayer): Int {
        if (!ServerSessionGuard.isLivePlayer(player)) {
            player.sendSystemMessage(Component.literal("[Suit Cipher] 사망 상태에서는 암호 잠금을 해제할 수 없습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val resolved = resolveTargetSuitStack(player)
        if (resolved == null) {
            player.sendSystemMessage(
                Component.literal("[Suit Cipher] 주 손에 들거나 장착 중인 활성 슈트가 없습니다.").withStyle(ChatFormatting.RED)
            )
            return 0
        }
        val (stack, slotLabel) = resolved
        val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(player)
        return when (val result = SuitCipherOperations.rekeyStack(stack, newCipher = null, heldKeyUuids = heldKeys) { true }) {
            is CipherRekeyResult.Rekeyed -> {
                player.inventory.setChanged()
                player.sendSystemMessage(
                    Component.literal("[Suit Cipher] ($slotLabel) 슈트 암호 잠금을 해제(비암호화 전환)했습니다.").withStyle(ChatFormatting.GREEN)
                )
                1
            }

            is CipherRekeyResult.Rejected -> {
                player.sendSystemMessage(
                    Component.literal("[Suit Cipher] ($slotLabel) 암호 해제 거부: ${result.reason}").withStyle(ChatFormatting.RED)
                )
                0
            }
        }
    }

    private fun mintKey(player: ServerPlayer, rawUuid: String, label: String): Int {
        if (!ServerSessionGuard.isLivePlayer(player)) {
            player.sendSystemMessage(Component.literal("[Suit Admin] 사망 상태에서는 암호화 키를 발급받을 수 없습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val keyUuid = runCatching { UUID.fromString(rawUuid) }.getOrNull()
        if (keyUuid == null) {
            player.sendSystemMessage(
                Component.literal("[Suit Admin] 유효하지 않은 암호 UUID입니다: $rawUuid").withStyle(ChatFormatting.RED)
            )
            return 0
        }
        val keyStack = CipherKeyItem.createKeyStack(keyUuid, label.ifBlank { "슈트 암호화 키" })
        if (!InventoryDelivery.canFitAll(player.inventory, keyStack, 1)) {
            player.sendSystemMessage(
                Component.literal("[Suit Admin] 암호화 키를 수령할 인벤토리 빈 칸(1칸)이 필요합니다.").withStyle(ChatFormatting.RED)
            )
            return 0
        }
        InventoryDelivery.insertUpTo(player.inventory, keyStack, 1)
        player.inventory.setChanged()
        player.sendSystemMessage(
            Component.literal("[Suit Admin] 물리 암호화 키 발급 완료: $keyUuid").withStyle(ChatFormatting.GREEN)
        )
        return 1
    }
}

