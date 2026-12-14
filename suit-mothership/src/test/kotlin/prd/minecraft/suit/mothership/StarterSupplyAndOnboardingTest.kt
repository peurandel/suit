package prd.minecraft.suit.mothership

import kotlinx.coroutines.runBlocking
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.config.ParameterValueType
import prd.minecraft.suit.config.SystemParameterRecord
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.command.PlayerSettingsStore
import prd.minecraft.suit.core.command.PlayerUiSettings
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.StarterSupplyOffer
import prd.minecraft.suit.core.persistence.StarterSupplyProviderPort
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.vessel.VesselCoreModule
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

class StarterSupplyAndOnboardingTest {
    private val schemasToDrop = mutableListOf<String>()

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrapMinecraft() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }

    @AfterEach
    fun tearDown() {
        DynamicParameterRegistry.resetToDefaults()
        PlayerSettingsStore.clear()
        val cfg = DatabaseConfig.fromTestEnv() ?: return
        if (schemasToDrop.isEmpty()) return
        DriverManager.getConnection(cfg.jdbcUrl, cfg.username, cfg.password).use { conn ->
            conn.createStatement().use { st ->
                for (schema in schemasToDrop) {
                    st.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                }
            }
        }
        schemasToDrop.clear()
    }

    @Test
    fun `StarterSupplyProviderPort offers aggregate across modules and sort by category, price, and name`() {
        assertTrue(MothershipStarterSupplyGui.isEnabled(), "Starter supply must default to enabled")

        val snapWithFlag = DynamicParameterRegistry.buildSnapshot(
            listOf(
                SystemParameterRecord(
                    paramKey = "mothership.starter_supply.enabled",
                    category = "WORLD",
                    accessTier = ParameterAccessTier.DEV_DEBUG,
                    valueType = ParameterValueType.BOOLEAN,
                    paramValue = "false",
                    minValue = null,
                    maxValue = null,
                    description = "toggle test",
                    updatedBy = null,
                    updatedAt = Instant.now()
                )
            )
        )
        assertFalse(snapWithFlag.booleanOr("mothership.starter_supply.enabled", true))

        val caps = CapabilityRegistry()
        caps.registerCapability<StarterSupplyProviderPort>(object : StarterSupplyProviderPort {
            override fun listOffers(): List<StarterSupplyOffer> = listOf(
                StarterSupplyOffer("ammo_slug", "전투", "기본 레일 탄약 x16", "테스트 탄약", 200L, { Items.IRON_NUGGET }) { ItemStack(Items.IRON_NUGGET, 16) },
                StarterSupplyOffer("weapon_rifle", "전투", "표준 소총", "테스트 소총", 500L, { Items.CROSSBOW }) { ItemStack(Items.CROSSBOW) }
            )
        })
        caps.registerCapability<StarterSupplyProviderPort>(object : StarterSupplyProviderPort {
            override fun listOffers(): List<StarterSupplyOffer> = listOf(
                StarterSupplyOffer("suit_base", "기초 슈트", "기본 궤도 슈트", "테스트 슈트", 800L, { Items.IRON_CHESTPLATE }) { ItemStack(Items.IRON_CHESTPLATE) }
            )
        })

        val sorted = caps.getCapabilities<StarterSupplyProviderPort>()
            .flatMap { it.listOffers() }
            .sortedWith(compareBy<StarterSupplyOffer> { it.category }.thenBy { it.priceCoins }.thenBy { it.displayName })

        assertEquals(listOf("suit_base", "ammo_slug", "weapon_rifle"), sorted.map { it.id })
    }

    @Test
    fun `UserRepository reports isFirstJoin accurately and PlayerSettingsStore round-trips PostgreSQL V3 settings`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL StarterSupplyAndOnboardingTest")
        val schema = "suit_onb_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        schemasToDrop += schema
        val cfg = base!!.copy(schema = schema)

        DatabaseHandle.connect(
            cfg,
            runMigrations = true,
            migrationSpecs = listOf(
                CoreModuleBootstrap.MIGRATION_SPEC,
                VesselCoreModule.MIGRATION_SPEC,
                MothershipModule.MIGRATION_SPEC
            )
        ).use { handle ->
            val users = UserRepository(handle)
            val playerUuid = UUID.randomUUID()

            val firstJoin = users.upsertOnJoin(playerUuid, "PioneerOne")
            assertTrue(firstJoin.isFirstJoin, "Initial join must report isFirstJoin=true")

            val secondJoin = users.upsertOnJoin(playerUuid, "PioneerOneRenamed")
            assertFalse(secondJoin.isFirstJoin, "Subsequent joins must report isFirstJoin=false")
            assertEquals("PioneerOneRenamed", secondJoin.username)
            assertEquals(firstJoin.balance, secondJoin.balance, "Re-join must not mutate coin balance")

            // V3 player_ui_settings round-trip
            val defaultLoaded = PlayerSettingsStore.loadFromDatabase(handle, playerUuid)
            assertTrue(defaultLoaded.recoilKick, "Missing DB row must default recoilKick=true")

            PlayerSettingsStore.saveToDatabase(handle, playerUuid, PlayerUiSettings(recoilKick = false))
            PlayerSettingsStore.remove(playerUuid)
            val reloadedFalse = PlayerSettingsStore.loadFromDatabase(handle, playerUuid)
            assertFalse(reloadedFalse.recoilKick)

            PlayerSettingsStore.saveToDatabase(handle, playerUuid, PlayerUiSettings(recoilKick = true))
            PlayerSettingsStore.remove(playerUuid)
            val reloadedTrue = PlayerSettingsStore.loadFromDatabase(handle, playerUuid)
            assertTrue(reloadedTrue.recoilKick)
        }
    }
}
