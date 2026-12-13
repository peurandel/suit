package prd.minecraft.suit.mothership

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.ZoneProtectionModule

class MothershipSafezoneTest {
    @Test
    fun `suit-mothership extends suit-vessel-core and evaluates MothershipSafezone boundaries accurately`() {
        assertEquals("suit-mothership", MothershipModule.MODULE_ID)
        assertEquals(
            listOf(CoreModuleBootstrap.MODULE_ID, ZoneProtectionModule.MODULE_ID, VesselCoreModule.MODULE_ID),
            MothershipModule.requiredModules
        )

        val cfg = MothershipSafezoneConfig(
            dimensionId = "minecraft:overworld",
            centerX = 10.0,
            centerZ = -20.0,
            radius = 50.0,
            enabled = true
        )
        assertTrue(MothershipSafezone.isInside("minecraft:overworld", 10.0, -20.0, cfg))
        assertTrue(MothershipSafezone.isInside("minecraft:overworld", 60.0, -20.0, cfg))
        assertFalse(MothershipSafezone.isInside("minecraft:overworld", 60.1, -20.0, cfg))
        assertFalse(MothershipSafezone.isInside("minecraft:the_nether", 10.0, -20.0, cfg))
        assertFalse(MothershipSafezone.isInside("minecraft:overworld", 10.0, -20.0, cfg.copy(enabled = false)))
        assertFalse(DynamicParameterRegistry.snapshot().safezoneProtectBlocks)

        // L-3 overflow guard
        assertThrows(IllegalArgumentException::class.java) {
            MothershipSafezoneConfig(radius = 1e200)
        }
    }

    @Test
    fun `INV-MSH-002 MothershipCommand gates orbital security proposal types behind orbital_security_enabled`() {
        assertTrue(MothershipCommand.requiresOrbitalSecurityEnabled(CouncilProposalType.SET_PLANET_SECURITY))
        assertTrue(MothershipCommand.requiresOrbitalSecurityEnabled(CouncilProposalType.AMNESTY_DEAL))
        assertTrue(MothershipCommand.requiresOrbitalSecurityEnabled(CouncilProposalType.AMEND_SECURITY_LAW))
        assertFalse(MothershipCommand.requiresOrbitalSecurityEnabled(CouncilProposalType.MOVE_MOTHERSHIP))
        assertFalse(MothershipCommand.requiresOrbitalSecurityEnabled(CouncilProposalType.GENERAL))
        assertFalse(MothershipCommand.requiresOrbitalSecurityEnabled(CouncilProposalType.APPOINT_ROLE))
        assertFalse(MothershipCommand.requiresOrbitalSecurityEnabled(CouncilProposalType.TREASURY_EVENT))
    }
}
