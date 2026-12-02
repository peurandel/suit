package prd.minecraft.suit.exosuit

import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.ItemStack
import java.util.UUID

sealed interface CipherDecryptionResult {
    data class Progressed(
        val suitUuid: UUID,
        val encryptionUuid: UUID,
        val progress: Long,
        val strength: Long
    ) : CipherDecryptionResult

    data class Completed(
        val suitUuid: UUID,
        val encryptionUuid: UUID,
        val strength: Long
    ) : CipherDecryptionResult

    data class Rejected(val reason: String) : CipherDecryptionResult
}

sealed interface CipherRekeyResult {
    data class Rekeyed(
        val suitUuid: UUID,
        val previousEncryptionUuid: UUID?,
        val newEncryptionUuid: UUID?,
        val newStrength: Long
    ) : CipherRekeyResult

    data class Rejected(val reason: String) : CipherRekeyResult
}

/**
 * Atomic, precondition-checked carrier operations for suit decryption and key rotation (`INV-CIPHER-KEY`).
 *
 * Guarantees:
 * - Destroyed or unencrypted suits cannot be decrypted.
 * - Already-decrypted suits cannot be decrypted again until rekeyed (prevents duplicate key farming).
 * - Inventory capacity precondition ([canReceiveKey]) is verified *before* mutating carrier NBT
 *   whenever a physical `CipherKeyItem` must be issued (decryption completion or locked rekey).
 */
object SuitCipherOperations {

    fun decryptInRootTag(
        rootTag: CompoundTag,
        code: DecryptionCodeSpec,
        canReceiveKey: () -> Boolean
    ): CipherDecryptionResult {
        val carrier = SuitCarrierCodec.readActiveFromRootTag(rootTag)
            ?: return CipherDecryptionResult.Rejected("활성 상태의 유효한 슈트가 아닙니다.")

        val encUuid = carrier.cipher.encryptionUuid
            ?: return CipherDecryptionResult.Rejected("비암호화 슈트는 해독할 필요가 없습니다.")

        if (carrier.cipher.isDecrypted) {
            return CipherDecryptionResult.Rejected("이미 해독이 완료된 슈트입니다. 재암호화(Rekey) 전까지 추가 해독할 수 없습니다.")
        }

        val (nextCipher, completed) = carrier.cipher.applyDecryption(code)
        if (completed && !canReceiveKey()) {
            return CipherDecryptionResult.Rejected("해독 완료 키를 수령할 인벤토리 빈 칸(1칸)이 필요합니다.")
        }

        if (!SuitCarrierCodec.updateCipherInRootTag(rootTag, nextCipher)) {
            return CipherDecryptionResult.Rejected("슈트 암호 상태를 갱신할 수 없습니다.")
        }

        return if (completed) {
            CipherDecryptionResult.Completed(
                suitUuid = carrier.identity.suitUuid,
                encryptionUuid = encUuid,
                strength = nextCipher.encryptionStrength
            )
        } else {
            CipherDecryptionResult.Progressed(
                suitUuid = carrier.identity.suitUuid,
                encryptionUuid = encUuid,
                progress = nextCipher.decryptionProgress,
                strength = nextCipher.encryptionStrength
            )
        }
    }

    fun rekeyInRootTag(
        rootTag: CompoundTag,
        newCipher: CipherCodeSpec?,
        heldKeyUuids: Set<UUID>,
        canReceiveKey: () -> Boolean
    ): CipherRekeyResult {
        val carrier = SuitCarrierCodec.readActiveFromRootTag(rootTag)
            ?: return CipherRekeyResult.Rejected("활성 상태의 유효한 슈트가 아닙니다.")

        val previousUuid = carrier.cipher.encryptionUuid
        if (previousUuid != null && previousUuid !in heldKeyUuids) {
            return CipherRekeyResult.Rejected(
                "현재 활성 암호화 키(${previousUuid.toString().take(8)})를 소지해야 암호를 재설정할 수 있습니다."
            )
        }
        if (newCipher != null && newCipher.encryptionUuid == previousUuid) {
            return CipherRekeyResult.Rejected("동일한 암호화 UUID로는 재설정(Rekey)할 수 없습니다.")
        }

        if (newCipher != null && !canReceiveKey()) {
            return CipherRekeyResult.Rejected("새 암호화 키를 수령할 인벤토리 빈 칸(1칸)이 필요합니다.")
        }

        val nextSlot = carrier.cipher.rekey(newCipher, heldKeyUuids)
        if (!SuitCarrierCodec.updateCipherInRootTag(rootTag, nextSlot)) {
            return CipherRekeyResult.Rejected("슈트 암호 상태를 갱신할 수 없습니다.")
        }

        return CipherRekeyResult.Rekeyed(
            suitUuid = carrier.identity.suitUuid,
            previousEncryptionUuid = previousUuid,
            newEncryptionUuid = nextSlot.encryptionUuid,
            newStrength = nextSlot.encryptionStrength
        )
    }

    fun decryptStack(
        stack: ItemStack,
        code: DecryptionCodeSpec,
        canReceiveKey: () -> Boolean
    ): CipherDecryptionResult {
        if (stack.isEmpty || stack.count != 1 || !SuitItems.isCarrierItemType(stack)) {
            return CipherDecryptionResult.Rejected("단일(수량 1) 활성 슈트 캐리어만 해독할 수 있습니다.")
        }
        val carrier = SuitCarrierCodec.readActiveFromStack(stack)
            ?: return CipherDecryptionResult.Rejected("활성 상태의 유효한 슈트가 아닙니다.")

        val encUuid = carrier.cipher.encryptionUuid
            ?: return CipherDecryptionResult.Rejected("비암호화 슈트는 해독할 필요가 없습니다.")

        if (carrier.cipher.isDecrypted) {
            return CipherDecryptionResult.Rejected("이미 해독이 완료된 슈트입니다. 재암호화(Rekey) 전까지 추가 해독할 수 없습니다.")
        }

        val (nextCipher, completed) = carrier.cipher.applyDecryption(code)
        if (completed && !canReceiveKey()) {
            return CipherDecryptionResult.Rejected("해독 완료 키를 수령할 인벤토리 빈 칸(1칸)이 필요합니다.")
        }

        if (!SuitCarrierCodec.updateCipher(stack, nextCipher)) {
            return CipherDecryptionResult.Rejected("슈트 암호 상태를 갱신할 수 없습니다.")
        }

        return if (completed) {
            CipherDecryptionResult.Completed(
                suitUuid = carrier.identity.suitUuid,
                encryptionUuid = encUuid,
                strength = nextCipher.encryptionStrength
            )
        } else {
            CipherDecryptionResult.Progressed(
                suitUuid = carrier.identity.suitUuid,
                encryptionUuid = encUuid,
                progress = nextCipher.decryptionProgress,
                strength = nextCipher.encryptionStrength
            )
        }
    }

    fun rekeyStack(
        stack: ItemStack,
        newCipher: CipherCodeSpec?,
        heldKeyUuids: Set<UUID>,
        canReceiveKey: () -> Boolean
    ): CipherRekeyResult {
        if (stack.isEmpty || stack.count != 1 || !SuitItems.isCarrierItemType(stack)) {
            return CipherRekeyResult.Rejected("단일(수량 1) 활성 슈트 캐리어만 암호를 재설정할 수 있습니다.")
        }
        val carrier = SuitCarrierCodec.readActiveFromStack(stack)
            ?: return CipherRekeyResult.Rejected("활성 상태의 유효한 슈트가 아닙니다.")

        val previousUuid = carrier.cipher.encryptionUuid
        if (previousUuid != null && previousUuid !in heldKeyUuids) {
            return CipherRekeyResult.Rejected(
                "현재 활성 암호화 키(${previousUuid.toString().take(8)})를 소지해야 암호를 재설정할 수 있습니다."
            )
        }
        if (newCipher != null && newCipher.encryptionUuid == previousUuid) {
            return CipherRekeyResult.Rejected("동일한 암호화 UUID로는 재설정(Rekey)할 수 없습니다.")
        }

        if (newCipher != null && !canReceiveKey()) {
            return CipherRekeyResult.Rejected("새 암호화 키를 수령할 인벤토리 빈 칸(1칸)이 필요합니다.")
        }

        val nextSlot = carrier.cipher.rekey(newCipher, heldKeyUuids)
        if (!SuitCarrierCodec.updateCipher(stack, nextSlot)) {
            return CipherRekeyResult.Rejected("슈트 암호 상태를 갱신할 수 없습니다.")
        }

        return CipherRekeyResult.Rekeyed(
            suitUuid = carrier.identity.suitUuid,
            previousEncryptionUuid = previousUuid,
            newEncryptionUuid = nextSlot.encryptionUuid,
            newStrength = nextSlot.encryptionStrength
        )
    }
}

