package prd.minecraft.suit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.EconomyModule
import prd.minecraft.suit.combat.CombatBallisticsModule
import prd.minecraft.suit.discord.DiscordModule
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleRegistry
import prd.minecraft.suit.exosuit.ExosuitModule
import prd.minecraft.suit.guildships.GuildShipsModule
import prd.minecraft.suit.mothership.MothershipModule
import prd.minecraft.suit.newsquest.NewsQuestModule
import prd.minecraft.suit.ops.OpsModule
import prd.minecraft.suit.planets.PlanetsModule
import prd.minecraft.suit.research.ResearchModule
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.storage.StorageModule
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.zone.ZoneProtectionModule

/**
 * Verifies the ADR-017 / ADR-024 3-tier independent Fabric JAR module DAG and dependency boundaries (`INV-MOD-001 ~ 003`).
 */
class MultiModuleBoundaryTest {

    @Test
    fun `ADR-017 all production JAR modules discover and sort in deterministic topological DAG order`() {
        val discovered = SuitModuleRegistry.discoverFromEnvironment()
        val ids = discovered.map { it.moduleId }

        assertEquals(
            setOf(
                CoreModuleBootstrap.MODULE_ID,
                SocialModule.MODULE_ID,
                ZoneProtectionModule.MODULE_ID,
                CombatBallisticsModule.MODULE_ID,
                EconomyModule.MODULE_ID,
                StorageModule.MODULE_ID,
                VesselCoreModule.MODULE_ID,
                MothershipModule.MODULE_ID,
                ResearchModule.MODULE_ID,
                NewsQuestModule.MODULE_ID,
                OpsModule.MODULE_ID,
                DiscordModule.MODULE_ID,
                ExosuitModule.MODULE_ID,
                GuildShipsModule.MODULE_ID,
                PlanetsModule.MODULE_ID
            ),
            ids.toSet(),
            "All production JAR modules must register via SuitModuleBootstrap ServiceLoader"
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
        assertEquals(ModuleTier.SERVICE, byId.getValue(StorageModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(VesselCoreModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(MothershipModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(ResearchModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(NewsQuestModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(OpsModule.MODULE_ID).tier)
        assertEquals(ModuleTier.SERVICE, byId.getValue(DiscordModule.MODULE_ID).tier)
        assertEquals(ModuleTier.FEATURE, byId.getValue(ExosuitModule.MODULE_ID).tier)
        assertEquals(ModuleTier.FEATURE, byId.getValue(GuildShipsModule.MODULE_ID).tier)
        assertEquals(ModuleTier.FEATURE, byId.getValue(PlanetsModule.MODULE_ID).tier)

        // Verify zero mutual/unintended coupling between Economy/Storage and Exosuit/Social/Zone.
        assertFalse(ExosuitModule.MODULE_ID in EconomyModule.requiredModules)
        assertFalse(SocialModule.MODULE_ID in EconomyModule.requiredModules)
        assertFalse(ZoneProtectionModule.MODULE_ID in EconomyModule.requiredModules)
        assertFalse(SocialModule.MODULE_ID in StorageModule.requiredModules)
        assertFalse(ZoneProtectionModule.MODULE_ID in StorageModule.requiredModules)
        assertFalse(EconomyModule.MODULE_ID in ExosuitModule.requiredModules)
        assertFalse(MothershipModule.MODULE_ID in ZoneProtectionModule.requiredModules)
    }

    @Test
    fun `suit-exosuit bundles armory_station block loot table resource`() {
        val stream = ExosuitModule::class.java.classLoader
            .getResourceAsStream("data/suit/loot_table/blocks/armory_station.json")
        assertTrue(stream != null, "suit-exosuit must bundle data/suit/loot_table/blocks/armory_station.json")
        stream!!.use {
            val content = it.bufferedReader().readText()
            assertTrue(content.contains("suit:armory_station"))
        }
    }

    @Test
    fun `INV-MOD-001 suit-zone does not activate virtual Mothership safezone when suit-mothership is not initialized`() {
        val freshCache = prd.minecraft.suit.zone.ZoneSnapshotCache()
        assertEquals(
            null,
            freshCache.currentVirtualMothership(),
            "Fresh ZoneSnapshotCache must not activate a virtual Mothership safezone until suit-mothership registers it"
        )
        assertFalse(
            prd.minecraft.suit.zone.world.ZoneEnforcementController::class.java.declaredMethods
                .any { it.name == "bindMothershipFallbackBridge" },
            "suit-zone ZoneEnforcementController must not unconditionally bind the Mothership safezone fallback"
        )
    }
}
