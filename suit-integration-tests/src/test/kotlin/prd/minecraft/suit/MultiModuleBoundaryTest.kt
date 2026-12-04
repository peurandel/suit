package prd.minecraft.suit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.combat.CombatBallisticsModule
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleRegistry
import prd.minecraft.suit.exosuit.ExosuitModule
import prd.minecraft.suit.mothership.MothershipModule
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.ZoneProtectionModule

/**
 * Verifies the ADR-017 3-tier independent Fabric JAR module DAG and dependency boundaries (`INV-MOD-001 ~ 003`).
 */
class MultiModuleBoundaryTest {

    @Test
    fun `ADR-017 all eight production JAR modules discover and sort in deterministic topological DAG order`() {
        val discovered = SuitModuleRegistry.discoverFromEnvironment()
        val ids = discovered.map { it.moduleId }

        assertEquals(
            setOf(
                CoreModuleBootstrap.MODULE_ID,
                SocialModule.MODULE_ID,
                ZoneProtectionModule.MODULE_ID,
                CombatBallisticsModule.MODULE_ID,
                EconomyModule.MODULE_ID,
                VesselCoreModule.MODULE_ID,
                MothershipModule.MODULE_ID,
                ExosuitModule.MODULE_ID
            ),
            ids.toSet(),
            "All 8 production JAR modules must register via SuitModuleBootstrap ServiceLoader"
        )

        // Core must always come first.
        assertEquals(CoreModuleBootstrap.MODULE_ID, ids.first())

        // Every required dependency must precede its dependent module.
        val pos = ids.withIndex().associate { it.value to it.index }
        for (mod in discovered) {
            for (req in mod.requiredModules) {
                assertTrue(
                    pos.getValue(req) < pos.getValue(mod.moduleId),
                    "Required module '$req' must initialize before '${mod.moduleId}' (order=$ids)"
                )
            }
        }

        // Verify strict 3-tier classification (Core, Service, Feature).
        val byId = discovered.associateBy { it.moduleId }
        assertEquals(ModuleTier.CORE, byId.getValue(CoreModuleBootstrap.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(SocialModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(ZoneProtectionModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(CombatBallisticsModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(EconomyModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(VesselCoreModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(MothershipModule.MODULE_ID).tier)
        assertEquals(ModuleTier.FEATURE, byId.getValue(ExosuitModule.MODULE_ID).tier)

        // Verify zero mutual/unintended coupling between Economy and Exosuit/Social/Zone.
        assertFalse(ExosuitModule.MODULE_ID in EconomyModule.requiredModules)
        assertFalse(SocialModule.MODULE_ID in EconomyModule.requiredModules)
        assertFalse(ZoneProtectionModule.MODULE_ID in EconomyModule.requiredModules)
        assertFalse(EconomyModule.MODULE_ID in ExosuitModule.requiredModules)
        assertFalse(MothershipModule.MODULE_ID in ZoneProtectionModule.requiredModules)
    }
}
