package prd.minecraft.suit.core.authz

import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

enum class CommandAuthzDecision {
    ALLOW,
    DENY,
    UNSET
}

/**
 * Core single-ledger Zanzibar ReBAC API (`ADR-021`, `INV-AUTHZ-001 ~ 002`).
 */
interface SuitAuthzApi {
    fun registerSchema(block: ZanzibarSchemaBuilder.() -> Unit)

    fun registerExternalResolver(namespace: String, resolver: ExternalRelationResolver)

    fun check(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        now: Instant = Instant.now()
    ): Boolean

    fun evaluateCommand(playerUuid: UUID, permissionNode: String, now: Instant = Instant.now()): CommandAuthzDecision

    fun checkCommand(playerUuid: UUID, permissionNode: String, now: Instant = Instant.now()): Boolean

    fun explain(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        now: Instant = Instant.now()
    ): AuthzExplainNode

    fun currentZookie(): Zookie

    suspend fun checkAtLeast(
        minZookie: Zookie,
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        now: Instant = Instant.now()
    ): Boolean

    suspend fun checkFresh(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        minZookie: Zookie = Zookie.ZERO,
        now: Instant = Instant.now()
    ): Boolean

    fun writeTuplesInTx(
        jdbc: JdbcTransaction,
        mutations: List<TupleMutation>,
        actorUuid: UUID? = null,
        reason: String = ""
    ): Zookie

    fun writeTuplesInConnection(
        conn: Connection,
        mutations: List<TupleMutation>,
        actorUuid: UUID? = null,
        reason: String = ""
    ): Zookie

    suspend fun writeTuples(
        mutations: List<TupleMutation>,
        actorUuid: UUID? = null,
        reason: String = ""
    ): Zookie

    fun markDirty()
}

/**
 * Production implementation of [SuitAuthzApi] hosted in `:suit-core` (`core V2`).
 */
object SuitAuthzEngine : SuitAuthzApi {
    val registry: ZanzibarNamespaceRegistry = ZanzibarNamespaceRegistry()
    val snapshotCache: ZanzibarSnapshotCache = ZanzibarSnapshotCache()

    fun registerCoreNamespaces() {
        registry.register {
            namespace("mothership") {
                relation("council_member") { set(thisUserset()) }
                relation("judiciary") { set(union(thisUserset(), computed("council_member"))) }
            }
            namespace("server") {
                relation("staff_owner") { set(thisUserset()) }
                relation("staff_admin") { set(union(thisUserset(), computed("staff_owner"))) }
                relation("staff_moderator") { set(union(thisUserset(), computed("staff_admin"))) }
                relation("key_figure") { set(thisUserset()) }
                relation("banned") { set(thisUserset()) }
                relation("muted") { set(thisUserset()) }
                relation("trade_frozen") { set(thisUserset()) }
                relation("event_host") {
                    set(
                        exclusion(
                            union(
                                thisUserset(),
                                computed("key_figure"),
                                computed("staff_admin"),
                                fixed("mothership", "main", "council_member")
                            ),
                            computed("banned")
                        )
                    )
                }
            }
            namespace("command") {
                relation("deny") { set(thisUserset()) }
                relation("execute") {
                    set(exclusion(thisUserset(), computed("deny")))
                }
            }
        }
    }

    override fun registerSchema(block: ZanzibarSchemaBuilder.() -> Unit) {
        registry.register(block)
    }

    override fun registerExternalResolver(namespace: String, resolver: ExternalRelationResolver) {
        registry.registerExternalResolver(namespace, resolver)
    }

    fun validateSchemasFailClosed() {
        registry.validateNoCyclesAndMissingRefs()
    }

    suspend fun preloadFromDatabase(handle: DatabaseHandle) {
        validateSchemasFailClosed()
        snapshotCache.refreshFromDatabase(handle)
    }

    override fun check(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        now: Instant
    ): Boolean = snapshotCache.snapshot().check(subject, namespace, objectId, relation, registry, now)

    private fun buildCommandCandidates(rawNode: String): List<String> {
        val node = rawNode.trim().lowercase()
        if (node.isEmpty()) return emptyList()
        if (node == "*") return listOf("*")
        val candidates = ArrayList<String>(5)
        candidates.add(node)
        if (!node.contains('.')) {
            candidates.add("$node.*")
        }
        var cur = node
        while (true) {
            val dot = cur.lastIndexOf('.')
            if (dot <= 0) break
            cur = cur.substring(0, dot)
            val wildcard = "$cur.*"
            if (wildcard != node) {
                candidates.add(wildcard)
            }
        }
        candidates.add("*")
        return candidates
    }

    override fun evaluateCommand(playerUuid: UUID, permissionNode: String, now: Instant): CommandAuthzDecision {
        val candidates = buildCommandCandidates(permissionNode)
        if (candidates.isEmpty()) return CommandAuthzDecision.UNSET
        val snap = snapshotCache.snapshot()
        val subj = AuthzSubject.user(playerUuid)
        for (candidate in candidates) {
            if (snap.check(subj, "command", candidate, "deny", registry, now)) {
                return CommandAuthzDecision.DENY
            }
        }
        for (candidate in candidates) {
            if (snap.check(subj, "command", candidate, "execute", registry, now)) {
                return CommandAuthzDecision.ALLOW
            }
        }
        return CommandAuthzDecision.UNSET
    }

    override fun checkCommand(playerUuid: UUID, permissionNode: String, now: Instant): Boolean =
        evaluateCommand(playerUuid, permissionNode, now) == CommandAuthzDecision.ALLOW

    override fun explain(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        now: Instant
    ): AuthzExplainNode = snapshotCache.snapshot().explain(subject, namespace, objectId, relation, registry, now)

    override fun currentZookie(): Zookie = snapshotCache.snapshot().zookie

    override suspend fun checkAtLeast(
        minZookie: Zookie,
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        now: Instant
    ): Boolean {
        var snap = snapshotCache.snapshot()
        if (snap.zookie < minZookie || snapshotCache.isDirty()) {
            val handle = DatabaseManager.handleOrNull()
            if (handle != null) {
                snap = snapshotCache.refreshFromDatabase(handle)
            }
        }
        return snap.check(subject, namespace, objectId, relation, registry, now)
    }

    override suspend fun checkFresh(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        minZookie: Zookie,
        now: Instant
    ): Boolean {
        val handle = DatabaseManager.handleOrNull()
        val snap = if (handle != null) {
            val latestSeq = handle.readOnlyJdbc { conn ->
                conn.prepareStatement("SELECT COALESCE(MAX(zookie_seq), 0) FROM authz_changelog").use { st ->
                    st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
                }
            }
            val requiredSeq = maxOf(latestSeq, minZookie.seq)
            val cur = snapshotCache.snapshot()
            if (cur.zookie.seq < requiredSeq || snapshotCache.isDirty()) {
                snapshotCache.refreshFromDatabase(handle)
            } else {
                cur
            }
        } else {
            snapshotCache.snapshot()
        }
        return snap.check(subject, namespace, objectId, relation, registry, now)
    }

    override fun writeTuplesInTx(
        jdbc: JdbcTransaction,
        mutations: List<TupleMutation>,
        actorUuid: UUID?,
        reason: String
    ): Zookie = writeTuplesInConnection(jdbc.jdbcConnection(), mutations, actorUuid, reason)

    override fun writeTuplesInConnection(
        conn: Connection,
        mutations: List<TupleMutation>,
        actorUuid: UUID?,
        reason: String
    ): Zookie {
        if (mutations.isEmpty()) return currentZookie()
        if (actorUuid != null) {
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
        }
        val sorted = mutations.sortedWith(
            compareBy<TupleMutation>({ it.namespace }, { it.objectId }, { it.relation })
        )
        val first = sorted.first()
        val opLabel = when (first) {
            is TupleMutation.Upsert -> "UPSERT"
            is TupleMutation.Delete, is TupleMutation.DeleteByObject -> "DELETE"
        }
        val zookieSeq = conn.prepareStatement(
            "INSERT INTO authz_changelog (namespace, object_id, relation, op) VALUES (?, ?, ?, ?) RETURNING zookie_seq"
        ).use { st ->
            st.setString(1, first.namespace)
            st.setString(2, first.objectId)
            st.setString(3, first.relation)
            st.setString(4, opLabel)
            st.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

        val sanitizedReason = reason.take(255)
        for (m in sorted) {
            when (m) {
                is TupleMutation.Upsert -> {
                    conn.prepareStatement(
                        """
                        INSERT INTO authz_relation_tuples (
                            tuple_id, namespace, object_id, relation,
                            subject_namespace, subject_id, subject_relation,
                            expires_at, created_by, reason, zookie_seq
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (namespace, object_id, relation, subject_namespace, subject_id, subject_relation)
                        DO UPDATE SET
                            expires_at = EXCLUDED.expires_at,
                            created_by = EXCLUDED.created_by,
                            reason = EXCLUDED.reason,
                            zookie_seq = EXCLUDED.zookie_seq,
                            updated_at = NOW()
                        """.trimIndent()
                    ).use { st ->
                        st.setObject(1, UUID.randomUUID())
                        st.setString(2, m.namespace)
                        st.setString(3, m.objectId)
                        st.setString(4, m.relation)
                        st.setString(5, m.subjectNamespace)
                        st.setString(6, m.subjectId)
                        st.setString(7, m.subjectRelation)
                        st.setTimestamp(8, m.expiresAt?.let { Timestamp.from(it) })
                        st.setObject(9, actorUuid)
                        st.setString(10, sanitizedReason)
                        st.setLong(11, zookieSeq)
                        st.executeUpdate()
                    }
                    insertAudit(conn, zookieSeq, "UPSERT", m.namespace, m.objectId, m.relation, m.subjectNamespace, m.subjectId, m.subjectRelation, m.expiresAt, actorUuid, sanitizedReason)
                }
                is TupleMutation.Delete -> {
                    conn.prepareStatement(
                        """
                        DELETE FROM authz_relation_tuples
                        WHERE namespace = ? AND object_id = ? AND relation = ?
                          AND subject_namespace = ? AND subject_id = ?
                          AND subject_relation IS NOT DISTINCT FROM ?
                        """.trimIndent()
                    ).use { st ->
                        st.setString(1, m.namespace)
                        st.setString(2, m.objectId)
                        st.setString(3, m.relation)
                        st.setString(4, m.subjectNamespace)
                        st.setString(5, m.subjectId)
                        st.setString(6, m.subjectRelation)
                        st.executeUpdate()
                    }
                    insertAudit(conn, zookieSeq, "DELETE", m.namespace, m.objectId, m.relation, m.subjectNamespace, m.subjectId, m.subjectRelation, null, actorUuid, sanitizedReason)
                }
                is TupleMutation.DeleteByObject -> {
                    if (m.relation.isEmpty()) {
                        conn.prepareStatement(
                            "DELETE FROM authz_relation_tuples WHERE namespace = ? AND object_id = ?"
                        ).use { st ->
                            st.setString(1, m.namespace)
                            st.setString(2, m.objectId)
                            st.executeUpdate()
                        }
                        insertAudit(conn, zookieSeq, "DELETE_OBJ", m.namespace, m.objectId, "*", "*", "*", null, null, actorUuid, sanitizedReason)
                    } else {
                        conn.prepareStatement(
                            "DELETE FROM authz_relation_tuples WHERE namespace = ? AND object_id = ? AND relation = ?"
                        ).use { st ->
                            st.setString(1, m.namespace)
                            st.setString(2, m.objectId)
                            st.setString(3, m.relation)
                            st.executeUpdate()
                        }
                        insertAudit(conn, zookieSeq, "DELETE_REL", m.namespace, m.objectId, m.relation, "*", "*", null, null, actorUuid, sanitizedReason)
                    }
                }
            }
        }
        snapshotCache.markDirty()
        return Zookie(zookieSeq)
    }

    private fun insertAudit(
        conn: Connection,
        zookieSeq: Long,
        op: String,
        namespace: String,
        objectId: String,
        relation: String,
        subjNs: String,
        subjId: String,
        subjRel: String?,
        expiresAt: Instant?,
        actorUuid: UUID?,
        reason: String
    ) {
        conn.prepareStatement(
            """
            INSERT INTO authz_audit_log (
                zookie_seq, op, namespace, object_id, relation,
                subject_namespace, subject_id, subject_relation,
                expires_at, actor_uuid, reason
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { st ->
            st.setLong(1, zookieSeq)
            st.setString(2, op)
            st.setString(3, namespace)
            st.setString(4, objectId)
            st.setString(5, relation)
            st.setString(6, subjNs)
            st.setString(7, subjId)
            st.setString(8, subjRel)
            st.setTimestamp(9, expiresAt?.let { Timestamp.from(it) })
            st.setObject(10, actorUuid)
            st.setString(11, reason)
            st.executeUpdate()
        }
    }

    override suspend fun writeTuples(
        mutations: List<TupleMutation>,
        actorUuid: UUID?,
        reason: String
    ): Zookie {
        val handle = DatabaseManager.handleOrNull()
            ?: error("DatabaseHandle is not initialized")
        val zookie = handle.dbQuery {
            writeTuplesInTx(this@dbQuery, mutations, actorUuid, reason)
        }
        snapshotCache.refreshFromDatabase(handle)
        return zookie
    }

    override fun markDirty() {
        snapshotCache.markDirty()
    }
}
