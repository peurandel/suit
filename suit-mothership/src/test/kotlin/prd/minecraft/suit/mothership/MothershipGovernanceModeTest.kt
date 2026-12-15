package prd.minecraft.suit.mothership

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.GovernanceMasterMode
import prd.minecraft.suit.config.GovernanceMode
import prd.minecraft.suit.config.MothershipGovernanceRegistry
import prd.minecraft.suit.config.MothershipGovernanceService
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.config.ParameterValueType
import prd.minecraft.suit.config.SystemParameterRecord
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.SuitEventBus
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.vessel.VesselCoreModule
import prd.minecraft.suit.vessel.VesselService
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

class MothershipGovernanceModeTest {
    private val schemasToDrop = mutableListOf<String>()

    @AfterEach
    fun tearDown() {
        DynamicParameterRegistry.resetToDefaults()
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
    fun `INV-GOV-001 governance registry defaults to PER_SERVICE with all OPERATOR and supports master OPERATOR override`() {
        val emptySnapshot = DynamicParameterRegistry.buildSnapshot(emptyList())
        assertEquals(GovernanceMasterMode.PER_SERVICE, MothershipGovernanceRegistry.masterMode(emptySnapshot))
        assertFalse(MothershipGovernanceRegistry.isAnyServiceOpenToCouncil(emptySnapshot))
        for (svc in MothershipGovernanceService.entries) {
            assertEquals(GovernanceMode.OPERATOR, MothershipGovernanceRegistry.effectiveMode(svc, emptySnapshot))
        }

        val now = Instant.now()
        fun param(key: String, value: String) = SystemParameterRecord(
            paramKey = key,
            category = "MOTHERSHIP_GOV",
            accessTier = ParameterAccessTier.DEV_DEBUG,
            valueType = ParameterValueType.STRING,
            paramValue = value,
            minValue = null,
            maxValue = null,
            description = "test",
            updatedBy = null,
            updatedAt = now
        )

        val councilSnapshot = DynamicParameterRegistry.buildSnapshot(
            listOf(
                param(MothershipGovernanceRegistry.MASTER_PARAM_KEY, "PER_SERVICE"),
                param(MothershipGovernanceService.BAZAAR.paramKey, "COUNCIL"),
                param(MothershipGovernanceService.TREASURY_EVENTS.paramKey, "SUPERVISED")
            )
        )
        assertEquals(GovernanceMode.COUNCIL, MothershipGovernanceRegistry.effectiveMode(MothershipGovernanceService.BAZAAR, councilSnapshot))
        assertEquals(GovernanceMode.SUPERVISED, MothershipGovernanceRegistry.effectiveMode(MothershipGovernanceService.TREASURY_EVENTS, councilSnapshot))
        assertEquals(GovernanceMode.OPERATOR, MothershipGovernanceRegistry.effectiveMode(MothershipGovernanceService.SHOWROOM, councilSnapshot))
        assertTrue(MothershipGovernanceRegistry.isAnyServiceOpenToCouncil(councilSnapshot))

        val overrideSnapshot = DynamicParameterRegistry.buildSnapshot(
            listOf(
                param(MothershipGovernanceRegistry.MASTER_PARAM_KEY, "OPERATOR"),
                param(MothershipGovernanceService.BAZAAR.paramKey, "COUNCIL"),
                param(MothershipGovernanceService.TREASURY_EVENTS.paramKey, "SUPERVISED")
            )
        )
        assertEquals(GovernanceMode.COUNCIL, MothershipGovernanceRegistry.rawMode(MothershipGovernanceService.BAZAAR, overrideSnapshot))
        assertEquals(GovernanceMode.OPERATOR, MothershipGovernanceRegistry.effectiveMode(MothershipGovernanceService.BAZAAR, overrideSnapshot))
        assertEquals(GovernanceMode.OPERATOR, MothershipGovernanceRegistry.effectiveMode(MothershipGovernanceService.TREASURY_EVENTS, overrideSnapshot))
        assertFalse(MothershipGovernanceRegistry.isAnyServiceOpenToCouncil(overrideSnapshot))

        // Invalid values rejected
        assertThrows(IllegalArgumentException::class.java) {
            MothershipGovernanceRegistry.validateGovernanceParamValue(MothershipGovernanceRegistry.MASTER_PARAM_KEY, "COUNCIL")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MothershipGovernanceRegistry.validateGovernanceParamValue(MothershipGovernanceService.BAZAAR.paramKey, "ANARCHY")
        }
    }

    @Test
    fun `INV-GOV-001 and INV-GOV-002 enforce OPERATOR, SUPERVISED, COUNCIL, and master OPERATOR override in MothershipService`() = runBlocking {
        val base = DatabaseConfig.fromTestEnv()
        assumeTrue(base != null, "SUIT_TEST_DB_* must be set for PostgreSQL MothershipGovernanceModeTest")
        val schema = "suit_gov_${UUID.randomUUID().toString().replace("-", "").take(10)}"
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
            DynamicParameterRegistry.loadFromDatabase(handle)
            val caps = CapabilityRegistry().apply {
                registerCapability<MothershipTreasuryPort>(MothershipTreasuryService(handle))
            }
            val service = MothershipService(handle, VesselService(handle), caps, SuitEventBus { SuitCoreRuntime.ioScope })
            val users = UserRepository(handle)
            val councilMember = UUID.randomUUID()
            val admin = UUID.randomUUID()
            users.upsertOnJoin(councilMember, "CouncilMember")
            users.upsertOnJoin(admin, "ServerAdmin")

            val closesAt = Instant.now().plusSeconds(3600)

            // 1. Default seeded state is OPERATOR across all services: non-operator rejected, operator bypass allowed
            val deniedOp = service.createTypedProposal(
                proposerUuid = councilMember,
                proposalType = CouncilProposalType.MOVE_MOTHERSHIP,
                title = "Blocked Move",
                description = "Blocked while OPERATOR",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"alpha"}""",
                isOperatorActor = false
            )
            assertFalse(deniedOp.success)
            assertTrue(deniedOp.message.contains("OPERATOR"))

            val allowedByAdmin = service.createTypedProposal(
                proposerUuid = admin,
                proposalType = CouncilProposalType.MOVE_MOTHERSHIP,
                title = "Operator Move",
                description = "Allowed for operator",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"alpha"}""",
                isOperatorActor = true
            )
            assertTrue(allowedByAdmin.success, allowedByAdmin.message)

            // 2. SUPERVISED mode on treasury_events: council proposes, finalize routes to AWAITING_OPS_REVIEW
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = MothershipGovernanceService.TREASURY_EVENTS.paramKey,
                newValue = "SUPERVISED",
                actorUuid = admin,
                reason = "enable supervised treasury proposals",
                allowedTiers = null
            )
            val supCreated = service.createTypedProposal(
                proposerUuid = councilMember,
                proposalType = CouncilProposalType.TREASURY_EVENT,
                title = "Supervised Treasury Event",
                description = "Needs ops review on pass",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"amount":500}""",
                isOperatorActor = false
            )
            assertTrue(supCreated.success, supCreated.message)
            assertEquals(CouncilExecutionMode.OPS_MANUAL_REVIEW, supCreated.data!!.executionMode)
            assertTrue(service.castVote(supCreated.data!!.proposalId, councilMember, CouncilVoteChoice.YES).success)
            val supFinal = service.finalizeProposal(
                supCreated.data!!.proposalId,
                nowOverride = closesAt.plusSeconds(1),
                executorUuid = councilMember
            )
            assertTrue(supFinal.success, supFinal.message)
            assertEquals(CouncilProposalStatus.AWAITING_OPS_REVIEW, supFinal.data!!.status)

            // 3. COUNCIL mode on navigation_security: AUTO_ENACT for move, OPS_MANUAL_REVIEW preserved for orbital laws
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = MothershipGovernanceService.NAVIGATION_SECURITY.paramKey,
                newValue = "COUNCIL",
                actorUuid = admin,
                reason = "enable council navigation",
                allowedTiers = null
            )
            val councilMove = service.createTypedProposal(
                proposerUuid = councilMember,
                proposalType = CouncilProposalType.MOVE_MOTHERSHIP,
                title = "Council Move",
                description = "Auto-enact mode",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"beta"}""",
                isOperatorActor = false
            )
            assertTrue(councilMove.success, councilMove.message)
            assertEquals(CouncilExecutionMode.AUTO_ENACT, councilMove.data!!.executionMode)

            handle.dbQuery {
                connection.prepareStatement(
                    """
                    INSERT INTO system_parameters (
                        param_key, category, access_tier, value_type, param_value, min_value, max_value, description
                    ) VALUES (
                        'planets.law.high_sec_min_milli', 'SECURITY_LAW', 'DEV_DEBUG', 'INT', '500', '100', '900',
                        'test seed for orbital law council governance'
                    )
                    ON CONFLICT (param_key) DO NOTHING
                    """.trimIndent()
                ).use { st -> st.executeUpdate() }
            }
            DynamicParameterRegistry.loadFromDatabase(handle)

            assertFalse(
                service.createTypedProposal(
                    proposerUuid = councilMember,
                    proposalType = CouncilProposalType.AMEND_SECURITY_LAW,
                    title = "Unregistered Law Change",
                    description = "S4-08 fail-closed",
                    quorumVotes = 1,
                    closesAt = closesAt,
                    payloadJson = """{"parameters":{"planets.law.nonexistent":"123"}}""",
                    isOperatorActor = false
                ).success
            )
            assertFalse(
                service.createTypedProposal(
                    proposerUuid = councilMember,
                    proposalType = CouncilProposalType.AMEND_SECURITY_LAW,
                    title = "Out of Range Law Change",
                    description = "S4-08 range check",
                    quorumVotes = 1,
                    closesAt = closesAt,
                    payloadJson = """{"parameters":{"planets.law.high_sec_min_milli":"99999"}}""",
                    isOperatorActor = false
                ).success
            )

            val councilOrbitalLaw = service.createTypedProposal(
                proposerUuid = councilMember,
                proposalType = CouncilProposalType.AMEND_SECURITY_LAW,
                title = "Orbital Law Change",
                description = "Always requires ops manual review",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"parameters":{"planets.law.high_sec_min_milli":"600"}}""",
                isOperatorActor = false
            )
            assertTrue(councilOrbitalLaw.success, councilOrbitalLaw.message)
            assertEquals(CouncilExecutionMode.OPS_MANUAL_REVIEW, councilOrbitalLaw.data!!.executionMode)

            // 4. Master override = OPERATOR blocks council even when per-service raw value stays COUNCIL
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = MothershipGovernanceRegistry.MASTER_PARAM_KEY,
                newValue = "OPERATOR",
                actorUuid = admin,
                reason = "emergency operator master switch",
                allowedTiers = null
            )
            val blockedByMaster = service.createTypedProposal(
                proposerUuid = councilMember,
                proposalType = CouncilProposalType.MOVE_MOTHERSHIP,
                title = "Blocked By Master Switch",
                description = "Should be rejected immediately",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"gamma"}""",
                isOperatorActor = false
            )
            assertFalse(blockedByMaster.success)
            assertTrue(blockedByMaster.message.contains("OPERATOR"))

            // 5. C-03: Proposal created under COUNCIL is re-checked live in finalizeProposal & enactPassedProposal
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = MothershipGovernanceRegistry.MASTER_PARAM_KEY,
                newValue = "PER_SERVICE",
                actorUuid = admin,
                reason = "restore per-service",
                allowedTiers = null
            )
            val createdA = service.createTypedProposal(
                proposerUuid = councilMember,
                proposalType = CouncilProposalType.MOVE_MOTHERSHIP,
                title = "Council Move Downgraded Before Finalize",
                description = "Must route to AWAITING_OPS_REVIEW if downgraded",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"beta"}""",
                isOperatorActor = false
            ).data!!
            assertTrue(service.castVote(createdA.proposalId, councilMember, CouncilVoteChoice.YES).success)

            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = MothershipGovernanceService.NAVIGATION_SECURITY.paramKey,
                newValue = "SUPERVISED",
                actorUuid = admin,
                reason = "downgrade before finalize",
                allowedTiers = null
            )
            val finDowngraded = service.finalizeProposal(createdA.proposalId, nowOverride = closesAt.plusSeconds(1))
            assertTrue(finDowngraded.success, finDowngraded.message)
            assertEquals(CouncilProposalStatus.AWAITING_OPS_REVIEW, finDowngraded.data!!.status)

            // Re-enable COUNCIL, pass proposal B to PASSED (without auto-enacting), then downgrade before enactPassedProposal
            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = MothershipGovernanceService.NAVIGATION_SECURITY.paramKey,
                newValue = "COUNCIL",
                actorUuid = admin,
                reason = "re-enable council",
                allowedTiers = null
            )
            val createdB = service.createTypedProposal(
                proposerUuid = councilMember,
                proposalType = CouncilProposalType.MOVE_MOTHERSHIP,
                title = "Council Move Downgraded Before Enact",
                description = "Must fail in enactPassedProposal after downgrade",
                quorumVotes = 1,
                closesAt = closesAt,
                payloadJson = """{"planetKey":"beta"}""",
                isOperatorActor = false
            ).data!!
            assertTrue(service.castVote(createdB.proposalId, councilMember, CouncilVoteChoice.YES).success)
            val finPassed = service.finalizeProposal(createdB.proposalId, nowOverride = closesAt.plusSeconds(1))
            assertTrue(finPassed.success, finPassed.message)
            assertEquals(CouncilProposalStatus.PASSED, finPassed.data!!.status)

            DynamicParameterRegistry.updateParameter(
                db = handle,
                paramKey = MothershipGovernanceService.NAVIGATION_SECURITY.paramKey,
                newValue = "OPERATOR",
                actorUuid = admin,
                reason = "downgrade before manual/retry enact",
                allowedTiers = null
            )
            val blockedEnact = service.enactPassedProposal(createdB.proposalId, councilMember)
            assertFalse(blockedEnact.success)
            assertTrue(blockedEnact.message.contains("OPERATOR"))
        }
    }
}
