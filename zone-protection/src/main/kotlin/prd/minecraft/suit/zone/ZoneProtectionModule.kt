package prd.minecraft.suit.zone

import prd.minecraft.suit.core.CoreDesignModule
import prd.minecraft.suit.social.SocialModule

/**
 * Marker entrypoint for the `:zone-protection` platform module (`ADR-014`/`ADR-015`, Stage 2).
 */
object ZoneProtectionModule {
    const val MODULE_ID: String = "suit-zone-protection"

    val requiredModules: List<String> = listOf(
        CoreDesignModule.MODULE_ID,
        SocialModule.MODULE_ID
    )
}
