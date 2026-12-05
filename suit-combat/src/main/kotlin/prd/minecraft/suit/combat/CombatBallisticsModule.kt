package prd.minecraft.suit.combat

import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.ZoneProtectionModule

/**
 * Marker metadata for the `:suit-combat` Service JAR module (`ADR-014`, `ADR-017`, `ADR-020` — M3 EULA-compliant SF ballistics scaffolding).
 */
object CombatBallisticsModule {
    const val MODULE_ID: String = "suit-combat"

    val requiredModules: List<String> = listOf(
        CoreModuleBootstrap.MODULE_ID,
        SocialModule.MODULE_ID,
        ZoneProtectionModule.MODULE_ID
    )
}

/**
 * Fabric `suit:module` entrypoint for `:suit-combat` (`ADR-017`).
 */
class CombatModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = CombatBallisticsModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = CombatBallisticsModule.requiredModules
}
