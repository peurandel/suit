package prd.minecraft.suit.exosuit

import com.mojang.brigadier.CommandDispatcher
import net.minecraft.SharedConstants
import net.minecraft.commands.CommandSourceStack
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.exosuit.command.SuitCommand
import java.util.UUID

class SuitCipherOperationsTest {

    private fun createCarrierRootTag(
        suitUuid: UUID = UUID.randomUUID(),
        cipher: SuitCipherSlot = SuitCipherSlot.UNENCRYPTED,
        destroyed: Boolean = false
    ): CompoundTag {
        val data = SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = suitUuid,
                blueprintId = SuitBlueprint.STANDARD_MK1.blueprintId,
                blueprintRevision = 1,
                displayName = SuitBlueprint.STANDARD_MK1.displayName
            ),
            bakedSpec = SuitBakedSpec.STANDARD_MK1,
            runtimeState = SuitFlightState.initial(SuitBakedSpec.STANDARD_MK1, nowMs = 1_000L),
            cipher = cipher,
            destroyed = destroyed
        )
        return CompoundTag().also { SuitCarrierCodec.writeToRootTag(it, data) }
    }

    @Test
    fun `INV-CIPHER-KEY decryption blocks duplicate completion after 100 percent and checks inventory before mutating NBT`() {
        val suitUuid = UUID.randomUUID()
        val keyA = UUID.randomUUID()
        val rootTag = createCarrierRootTag(
            suitUuid = suitUuid,
            cipher = SuitCipherSlot.locked(CipherCodeSpec(encryptionUuid = keyA, encryptionStrength = 100L))
        )
        val cracker = DecryptionCodeSpec(codeId = "test_cracker", decryptionPower = 60L)

        // Step 1: partial progress succeeds even if inventory is full (no key issued yet)
        val step1 = SuitCipherOperations.decryptInRootTag(rootTag, cracker) { false }
        assertEquals(CipherDecryptionResult.Progressed(suitUuid, keyA, 60L, 100L), step1)
        assertEquals(60L, SuitCarrierCodec.readActiveFromRootTag(rootTag)!!.cipher.decryptionProgress)

        // Step 2a: completing decryption with full inventory must reject BEFORE mutating NBT
        val rejectedFull = SuitCipherOperations.decryptInRootTag(rootTag, cracker) { false }
        assertTrue(rejectedFull is CipherDecryptionResult.Rejected)
        assertEquals(60L, SuitCarrierCodec.readActiveFromRootTag(rootTag)!!.cipher.decryptionProgress)

        // Step 2b: completing decryption with free slot updates NBT and returns Completed
        val completed = SuitCipherOperations.decryptInRootTag(rootTag, cracker) { true }
        assertEquals(CipherDecryptionResult.Completed(suitUuid, keyA, 100L), completed)
        val afterComplete = SuitCarrierCodec.readActiveFromRootTag(rootTag)!!.cipher
        assertEquals(100L, afterComplete.decryptionProgress)
        assertTrue(afterComplete.isDecrypted)

        // Step 3: repeating decryption on already-decrypted suit is blocked (prevents infinite key farming)
        val duplicateAttempt = SuitCipherOperations.decryptInRootTag(rootTag, cracker) { true }
        assertTrue(duplicateAttempt is CipherDecryptionResult.Rejected)
        assertThrows(IllegalStateException::class.java) {
            afterComplete.applyDecryption(cracker)
        }
    }

    @Test
    fun `INV-CIPHER-KEY rekey requires active key, checks inventory before mutating NBT, and resets decryption progress`() {
        val suitUuid = UUID.randomUUID()
        val keyA = UUID.randomUUID()
        val keyB = UUID.randomUUID()
        val wrongKey = UUID.randomUUID()
        val rootTag = createCarrierRootTag(
            suitUuid = suitUuid,
            cipher = SuitCipherSlot(encryptionUuid = keyA, encryptionStrength = 100L, decryptionProgress = 100L)
        )
        val nextSpec = CipherCodeSpec(encryptionUuid = keyB, encryptionStrength = 250L)

        // Without active key A -> rejected, NBT unchanged
        val noKey = SuitCipherOperations.rekeyInRootTag(rootTag, nextSpec, setOf(wrongKey)) { true }
        assertTrue(noKey is CipherRekeyResult.Rejected)
        assertEquals(keyA, SuitCarrierCodec.readActiveFromRootTag(rootTag)!!.cipher.encryptionUuid)

        // With active key A but full inventory -> rejected BEFORE mutating NBT
        val fullInv = SuitCipherOperations.rekeyInRootTag(rootTag, nextSpec, setOf(keyA)) { false }
        assertTrue(fullInv is CipherRekeyResult.Rejected)
        assertEquals(keyA, SuitCarrierCodec.readActiveFromRootTag(rootTag)!!.cipher.encryptionUuid)

        // With active key A and free inventory slot -> rotates to key B and resets progress to 0
        val rotated = SuitCipherOperations.rekeyInRootTag(rootTag, nextSpec, setOf(keyA)) { true }
        assertEquals(CipherRekeyResult.Rekeyed(suitUuid, keyA, keyB, 250L), rotated)
        val afterRotate = SuitCarrierCodec.readActiveFromRootTag(rootTag)!!.cipher
        assertEquals(keyB, afterRotate.encryptionUuid)
        assertEquals(250L, afterRotate.encryptionStrength)
        assertEquals(0L, afterRotate.decryptionProgress)

        // After rekey, decryption is allowed again on the new cipher
        val decryptedAgain = SuitCipherOperations.decryptInRootTag(
            rootTag,
            DecryptionCodeSpec("new_cracker", 250L)
        ) { true }
        assertEquals(CipherDecryptionResult.Completed(suitUuid, keyB, 250L), decryptedAgain)

        // Unlock (newCipher = null) requires active key B and does not need inventory space
        val unlocked = SuitCipherOperations.rekeyInRootTag(rootTag, newCipher = null, heldKeyUuids = setOf(keyB)) { false }
        assertEquals(CipherRekeyResult.Rekeyed(suitUuid, keyB, null, 0L), unlocked)
        assertNull(SuitCarrierCodec.readActiveFromRootTag(rootTag)!!.cipher.encryptionUuid)
    }

    @Test
    fun `INV-CIPHER-KEY destroyed or unencrypted suits reject invalid cipher operations`() {
        val unencryptedTag = createCarrierRootTag(cipher = SuitCipherSlot.UNENCRYPTED)
        val unencryptedDecrypt = SuitCipherOperations.decryptInRootTag(
            unencryptedTag,
            DecryptionCodeSpec("c", 10L)
        ) { true }
        assertTrue(unencryptedDecrypt is CipherDecryptionResult.Rejected)

        val destroyedTag = createCarrierRootTag(
            cipher = SuitCipherSlot.locked(CipherCodeSpec(UUID.randomUUID(), 50L)),
            destroyed = true
        )
        assertTrue(
            SuitCipherOperations.decryptInRootTag(destroyedTag, DecryptionCodeSpec("c", 10L)) { true }
                is CipherDecryptionResult.Rejected
        )
        assertTrue(
            SuitCipherOperations.rekeyInRootTag(destroyedTag, null, emptySet()) { true }
                is CipherRekeyResult.Rejected
        )
    }

    @Test
    fun `SuitCommand registers config, blueprint, cipher, and admin subcommand trees cleanly`() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        SuitCommand.register(dispatcher)

        val suitNode = dispatcher.root.getChild("suit")
        assertNotNull(suitNode)
        assertNotNull(suitNode.getChild("config"))
        assertNotNull(suitNode.getChild("config").getChild("list"))
        assertNotNull(suitNode.getChild("config").getChild("get"))
        assertNotNull(suitNode.getChild("config").getChild("set"))
        assertNotNull(suitNode.getChild("config").getChild("audit"))
        assertNotNull(suitNode.getChild("config").getChild("reload"))

        assertNotNull(suitNode.getChild("blueprint"))
        assertNotNull(suitNode.getChild("blueprint").getChild("list"))
        assertNotNull(suitNode.getChild("blueprint").getChild("info"))
        assertNotNull(suitNode.getChild("blueprint").getChild("import"))
        assertNotNull(suitNode.getChild("blueprint").getChild("export"))
        assertNotNull(suitNode.getChild("blueprint").getChild("retire"))
        assertNotNull(suitNode.getChild("blueprint").getChild("reload"))

        assertNotNull(suitNode.getChild("cipher"))
        assertNotNull(suitNode.getChild("cipher").getChild("info"))
        assertNotNull(suitNode.getChild("cipher").getChild("decrypt"))
        assertNotNull(suitNode.getChild("cipher").getChild("rekey"))
        assertNotNull(suitNode.getChild("cipher").getChild("unlock"))

        val adminNode = suitNode.getChild("admin")
        assertNotNull(adminNode)
        assertNotNull(adminNode.getChild("mint"))
        assertNotNull(adminNode.getChild("cipher").getChild("key"))
        assertNotNull(adminNode.getChild("stale"))
    }
}

