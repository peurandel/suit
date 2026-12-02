package prd.minecraft.suit.social

import prd.minecraft.suit.core.CoreDesignModule

/**
 * Marker entrypoint for the `:social` platform module (`ADR-014`, Stage 1).
 */
object SocialModule {
    const val MODULE_ID: String = "suit-social"

    val requiredModules: List<String> = listOf(CoreDesignModule.MODULE_ID)
}
