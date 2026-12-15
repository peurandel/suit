package prd.minecraft.suit.core.authz

import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.SuitTransaction
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Core single-ledger Zanzibar ReBAC engine hosted in `:suit-core` (`ADR-021`, `INV-AUTHZ-001 ~ 002`).
 */
object SuitAuthzEngine {
    val registry: ZanzibarNamespaceRegistry = ZanzibarNamespaceRegistry()
    val snapshotCache: ZanzibarSnapshotCache = ZanzibarSnapshotCache()

    fun registerCoreNamespaces() {
        registry.register {
            namespace("mothership") {
                relation("exiled") { set(thisUserset()) }
                relation("council_member") {
                    set(
                        exclusion(
                            thisUserset(),
                            union(fixed("server", "global", "banned"), computed("exiled"))
                        )
                    )
                }
                relation("judiciary") {
                    set(
                        exclusion(
                            union(thisUserset(), computed("council_member")),
                            union(fixed("server", "global", "banned"), computed("exiled"))
                        )
                    )
                }
            }
            namespace("server") {
                relation("staff_owner") { set(thisUserset()) }
                relation("staff_admin") {
                    set(union(computed("staff_owner"), exclusion(thisUserset(), computed("banned"))))
                }
                relation("staff_moderator") {
                    set(union(computed("staff_admin"), exclusion(thisUserset(), computed("banned"))))
                }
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
                relation("execute") {
                    set(
                        union(
                            fixed("server", "global", "staff_owner"),
                            exclusion(
                                union(thisUserset(), fixed("server", "global", "staff_admin")),
                                fixed("server", "global", "banned")
                            )
                        )
                    )
                }
            }
        }
    }

    /**
     * Returns raw `server:global` staff tier ignoring `banned` exclusion (`NEW-005`),
     * preventing a moderator from sanctioning or revoking a sanctioned admin/owner.
     * Returns `3 = staff_owner`, `2 = staff_admin`, `1 = staff_moderator`, `0 = non-staff`.
     */
    fun rawStaffRank(userUuid: UUID, now: Instant = Instant.now()): Int =
        rawStaffRankInSnapshot(snapshotCache.snapshot(), userUuid, now)

    fun rawStaffRankInSnapshot(snap: ZanzibarSnapshot, userUuid: UUID, now: Instant = Instant.now()): Int {
        val subj = AuthzSubject.user(userUuid)
        fun hasDirect(relation: String): Boolean = snap.tuplesFor("server", "global", relation).any { t ->
            t.isActiveAt(now) &&
                t.subjectNamespace == subj.namespace &&
                t.subjectId == subj.id &&
                t.subjectRelation == subj.relation
        }
        return when {
            hasDirect("staff_owner") -> 3
            hasDirect("staff_admin") -> 2
            hasDirect("staff_moderator") -> 1
            else -> 0
        }
    }

    fun registerSchema(block: ZanzibarSchemaBuilder.() -> Unit) {
        registry.register(block)
    }

    fun registerExternalResolver(namespace: String, resolver: ExternalRelationResolver) {
        registry.registerExternalResolver(namespace, resolver)
    }

    fun validateSchemasFailClosed() {
        registry.validateNoCyclesAndMissingRefs()
    }

    suspend fun preloadFromDatabase(handle: DatabaseHandle) {
        validateSchemasFailClosed()
        snapshotCache.refreshFromDatabase(handle)
    }

    fun check(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        now: Instant = Instant.now()
    ): Boolean = snapshotCache.snapshot().check(subject, namespace, objectId, relation, registry, now)

    fun checkCommand(playerUuid: UUID, permissionNode: String, now: Instant = Instant.now()): Boolean {
        val snap = snapshotCache.snapshot()
        val subj = AuthzSubject.user(playerUuid)
        if (snap.check(subj, "command", permissionNode, "execute", registry, now)) return true
        // Hierarchical wildcard fallback: a.b.c -> a.b.* -> a.* -> *
        var cur = permissionNode
        while (true) {
            val dot = cur.lastIndexOf('.')
            if (dot <= 0) break
            cur = cur.substring(0, dot)
            if (snap.check(subj, "command", "$cur.*", "execute", registry, now)) return true
        }
        return snap.check(subj, "command", "*", "execute", registry, now)
    }

    fun explain(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        now: Instant = Instant.now()
    ): AuthzExplainNode = snapshotCache.snapshot().explain(subject, namespace, objectId, relation, registry, now)

    fun currentZookie(): Zookie = snapshotCache.snapshot().zookie

    suspend fun freshSnapshot(
        handle: DatabaseHandle? = DatabaseManager.handleOrNull(),
        minZookie: Zookie = Zookie.ZERO
    ): ZanzibarSnapshot = if (handle != null) {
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

    suspend fun checkFresh(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        minZookie: Zookie = Zookie.ZERO,
        now: Instant = Instant.now(),
        handle: DatabaseHandle? = DatabaseManager.handleOrNull()
    ): Boolean {
        val snap = freshSnapshot(handle, minZookie)
        return snap.check(subject, namespace, objectId, relation, registry, now)
    }

    /** Callers must call `snapshotCache.refreshFromDatabase` or [markDirty] after the enclosing transaction commits. */
    fun writeTuplesInTx(
        jdbc: SuitTransaction,
        mutations: List<TupleMutation>,
        actorUuid: UUID? = null,
        reason: String = ""
    ): Zookie = writeTuplesInConnection(jdbc.jdbcConnection(), mutations, actorUuid, reason)

    // DeleteByObject precedes per-subject ops; subject keys precede Delete/Upsert tie-break so mixed batches lock in one order (BK-002).
    internal val tupleMutationComparator: Comparator<TupleMutation> = compareBy(
        { it.namespace },
        { it.objectId },
        { it.relation },
        { if (it is TupleMutation.DeleteByObject) 0 else 1 },
        {
            when (it) {
                is TupleMutation.Upsert -> it.subjectNamespace
                is TupleMutation.Delete -> it.subjectNamespace
                is TupleMutation.DeleteByObject -> ""
            }
        },
        {
            when (it) {
                is TupleMutation.Upsert -> it.subjectId
                is TupleMutation.Delete -> it.subjectId
                is TupleMutation.DeleteByObject -> ""
            }
        },
        {
            when (it) {
                is TupleMutation.Upsert -> it.subjectRelation
                is TupleMutation.Delete -> it.subjectRelation
                is TupleMutation.DeleteByObject -> null
            }
        },
        {
            when (it) {
                is TupleMutation.DeleteByObject -> 0
                is TupleMutation.Delete -> 1
                is TupleMutation.Upsert -> 2
            }
        }
    )

    /** Callers must call `snapshotCache.refreshFromDatabase` or [markDirty] after the enclosing transaction commits. */
    fun writeTuplesInConnection(
        conn: Connection,
        mutations: List<TupleMutation>,
        actorUuid: UUID? = null,
        reason: String = ""
    ): Zookie {
        if (mutations.isEmpty()) return currentZookie()
        if (actorUuid != null) {
            SuitEconomyApi.ensureUserRow(conn, actorUuid)
        }
        // Serialize changelog sequence allocation with transaction commit order (C1-03, INV-AUTHZ-002).
        conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtext('suit_authz_changelog'))").use { st ->
            st.execute()
        }
        val sorted = mutations.sortedWith(tupleMutationComparator)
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

    suspend fun writeTuples(
        mutations: List<TupleMutation>,
        actorUuid: UUID? = null,
        reason: String = ""
    ): Zookie {
        val handle = DatabaseManager.handleOrNull()
            ?: error("DatabaseHandle is not initialized")
        val hasWrites = mutations.isNotEmpty()
        val zookie = try {
            handle.dbQuery {
                writeTuplesInTx(this@dbQuery, mutations, actorUuid, reason)
            }
        } catch (ex: kotlinx.coroutines.CancellationException) {
            if (hasWrites) snapshotCache.markDirty()
            throw ex
        }
        if (hasWrites) {
            try {
                snapshotCache.refreshFromDatabase(handle)
            } catch (ex: Throwable) {
                snapshotCache.markDirty()
                throw ex
            }
        }
        return zookie
    }

    fun markDirty() {
        snapshotCache.markDirty()
    }
}
