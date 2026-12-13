package prd.minecraft.suit.mothership

import prd.minecraft.suit.core.authz.AuthzObject
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.authz.TupleMutation
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Non-inflationary Mothership public treasury & council governance role appointment helper (`mothership V3`, `REQ-EVT-001`, `REQ-AUTHZ-005`).
 */
class MothershipTreasuryService(
    private val db: DatabaseHandle
) : MothershipTreasuryPort {

    override suspend fun balance(): Long = db.readOnlyJdbc { conn ->
        conn.prepareStatement("SELECT balance FROM mothership_treasury WHERE treasury_id = 'MAIN'").use { st ->
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong("balance") else 0L }
        }
    }

    override suspend fun deposit(
        sourceTag: String,
        amount: Long,
        actorUuid: UUID?,
        referenceId: UUID?,
        reason: String
    ): Long {
        require(amount > 0L) { "Deposit amount must be positive" }
        return db.dbQuery {
            depositInConnection(jdbcConnection(), sourceTag, amount, actorUuid, referenceId, reason)
        }
    }

    override fun depositInConnection(
        conn: Connection,
        sourceTag: String,
        amount: Long,
        actorUuid: UUID?,
        referenceId: UUID?,
        reason: String
    ): Long {
        require(amount > 0L) { "Deposit amount must be positive" }
        if (actorUuid != null) SuitEconomyApi.ensureUserRow(conn, actorUuid)
        val current = lockMainTreasury(conn)
        val next = Math.addExact(current, amount)
        updateTreasuryAndLedger(conn, amount, next, sourceTag, referenceId, actorUuid, reason)
        return next
    }

    override suspend fun escrowForEvent(
        amount: Long,
        actorUuid: UUID,
        eventId: UUID,
        reason: String
    ): Boolean {
        if (amount <= 0L) return true
        return db.dbQuery {
            escrowForEventInConnection(jdbcConnection(), amount, actorUuid, eventId, reason)
        }
    }

    override fun escrowForEventInConnection(
        conn: Connection,
        amount: Long,
        actorUuid: UUID,
        eventId: UUID,
        reason: String
    ): Boolean {
        if (amount <= 0L) return true
        SuitEconomyApi.ensureUserRow(conn, actorUuid)
        val current = lockMainTreasury(conn)
        if (current < amount) {
            return false
        }
        val next = current - amount
        updateTreasuryAndLedger(conn, -amount, next, "EVENT_ESCROW", eventId, actorUuid, reason)
        return true
    }

    override suspend fun refundFromEvent(
        amount: Long,
        eventId: UUID,
        reason: String
    ): Long {
        if (amount <= 0L) return balance()
        return db.dbQuery {
            refundFromEventInConnection(jdbcConnection(), amount, eventId, reason)
        }
    }

    override fun refundFromEventInConnection(
        conn: Connection,
        amount: Long,
        eventId: UUID,
        reason: String
    ): Long {
        val current = lockMainTreasury(conn)
        if (amount <= 0L) return current
        val next = Math.addExact(current, amount)
        updateTreasuryAndLedger(conn, amount, next, "EVENT_REFUND", eventId, null, reason)
        return next
    }

    override fun lockMainTreasuryInConnection(conn: Connection): Long = lockMainTreasury(conn)

    /**
     * Grants a governance role tuple (`mothership:main#<role>` or `server:global#key_figure`)
     * upon a passed Council appointment proposal (`REQ-AUTHZ-005`).
     */
    suspend fun appointRoleFromPassedProposal(
        proposalId: UUID,
        targetUserUuid: UUID,
        roleRelation: String,
        ttl: Duration?,
        actorUuid: UUID
    ): Boolean {
        val (ns, objId) = when (roleRelation.lowercase()) {
            "key_figure" -> "server" to "global"
            "council_member", "judiciary" -> "mothership" to "main"
            else -> return false
        }
        val expiresAt = ttl?.let { Instant.now().plus(it) }
        val granted = db.dbQuery {
            val jdbc = jdbcConnection()
            val passed = jdbc.prepareStatement(
                "SELECT status FROM mothership_council_proposals WHERE proposal_id = ? FOR UPDATE"
            ).use { st ->
                st.setObject(1, proposalId)
                st.executeQuery().use { rs -> rs.next() && rs.getString("status") == "PASSED" }
            }
            if (!passed) return@dbQuery false
            SuitEconomyApi.ensureUserRow(jdbc, actorUuid)
            SuitEconomyApi.ensureUserRow(jdbc, targetUserUuid)
            SuitAuthzEngine.writeTuplesInConnection(
                jdbc,
                listOf(TupleMutation.Upsert(AuthzObject(ns, objId), roleRelation.lowercase(), AuthzSubject.user(targetUserUuid), expiresAt)),
                actorUuid,
                "council appointment proposal $proposalId"
            )
            true
        }
        if (granted) {
            SuitAuthzEngine.snapshotCache.refreshFromDatabase(db)
        }
        return granted
    }

    private fun lockMainTreasury(jdbc: java.sql.Connection): Long {
        jdbc.prepareStatement(
            "INSERT INTO mothership_treasury (treasury_id, balance) VALUES ('MAIN', 0) ON CONFLICT (treasury_id) DO NOTHING"
        ).use { it.executeUpdate() }
        return jdbc.prepareStatement(
            "SELECT balance FROM mothership_treasury WHERE treasury_id = 'MAIN' FOR UPDATE"
        ).use { st ->
            st.executeQuery().use { rs ->
                rs.next()
                rs.getLong("balance")
            }
        }
    }

    private fun updateTreasuryAndLedger(
        jdbc: java.sql.Connection,
        delta: Long,
        balanceAfter: Long,
        sourceTag: String,
        referenceId: UUID?,
        actorUuid: UUID?,
        reason: String
    ) {
        jdbc.prepareStatement(
            "UPDATE mothership_treasury SET balance = ?, updated_at = NOW() WHERE treasury_id = 'MAIN'"
        ).use { st ->
            st.setLong(1, balanceAfter)
            st.executeUpdate()
        }
        jdbc.prepareStatement(
            """
            INSERT INTO mothership_treasury_ledger (
                treasury_id, delta, balance_after, source_tag, reference_id, actor_uuid, reason
            ) VALUES ('MAIN', ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { st ->
            st.setLong(1, delta)
            st.setLong(2, balanceAfter)
            st.setString(3, sourceTag.take(32))
            st.setObject(4, referenceId)
            st.setObject(5, actorUuid)
            st.setString(6, reason.take(255))
            st.executeUpdate()
        }
    }
}

internal object LazyMothershipTreasuryPort : MothershipTreasuryPort {
    private fun svc(): MothershipTreasuryService =
        MothershipTreasuryService(DatabaseManager.handleOrNull() ?: error("DatabaseHandle is not initialized"))

    override suspend fun balance(): Long = svc().balance()

    override suspend fun deposit(sourceTag: String, amount: Long, actorUuid: UUID?, referenceId: UUID?, reason: String): Long =
        svc().deposit(sourceTag, amount, actorUuid, referenceId, reason)

    override fun depositInConnection(conn: Connection, sourceTag: String, amount: Long, actorUuid: UUID?, referenceId: UUID?, reason: String): Long =
        svc().depositInConnection(conn, sourceTag, amount, actorUuid, referenceId, reason)

    override suspend fun escrowForEvent(amount: Long, actorUuid: UUID, eventId: UUID, reason: String): Boolean =
        svc().escrowForEvent(amount, actorUuid, eventId, reason)

    override fun escrowForEventInConnection(conn: Connection, amount: Long, actorUuid: UUID, eventId: UUID, reason: String): Boolean =
        svc().escrowForEventInConnection(conn, amount, actorUuid, eventId, reason)

    override suspend fun refundFromEvent(amount: Long, eventId: UUID, reason: String): Long =
        svc().refundFromEvent(amount, eventId, reason)

    override fun refundFromEventInConnection(conn: Connection, amount: Long, eventId: UUID, reason: String): Long =
        svc().refundFromEventInConnection(conn, amount, eventId, reason)

    override fun lockMainTreasuryInConnection(conn: Connection): Long =
        svc().lockMainTreasuryInConnection(conn)
}
