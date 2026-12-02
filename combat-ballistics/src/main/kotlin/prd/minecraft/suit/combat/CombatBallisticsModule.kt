package prd.minecraft.suit.combat

import prd.minecraft.suit.core.CoreDesignModule
import prd.minecraft.suit.social.SocialModule
import prd.minecraft.suit.zone.ZoneProtectionModule

/**
 * Marker entrypoint for the `:combat-ballistics` platform module (`ADR-014`, Stage 3).
 */
object CombatBallisticsModule {
    const val MODULE_ID: String = "suit-combat-ballistics"

    val requiredModules: List<String> = listOf(
        CoreDesignModule.MODULE_ID,
        SocialModule.MODULE_ID,
        ZoneProtectionModule.MODULE_ID
    )
}
