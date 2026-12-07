package prd.minecraft.suit.newsquest

import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.EventQuestCampaignPort

/**
 * Marker metadata for standalone Service JAR `:suit-news-quest` (`ADR-019`, `ADR-020`, `M4-3`, `INV-QST-001`).
 */
object NewsQuestModule {
    const val MODULE_ID: String = "suit-news-quest"

    val requiredModules: List<String> = listOf(CoreModuleBootstrap.MODULE_ID)

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_news_quest",
        location = "classpath:db/migration/news_quest"
    )
}

class NewsQuestModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = NewsQuestModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = NewsQuestModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = NewsQuestModule.MIGRATION_SPEC

    override fun onInitialize(context: SuitModuleContext) {
        context.capabilities.registerCapability<EventQuestCampaignPort>(LazyEventQuestCampaignPort)
    }

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: SuitModuleContext
    ) {
        QuestCommand.register(dispatcher)
    }
}
