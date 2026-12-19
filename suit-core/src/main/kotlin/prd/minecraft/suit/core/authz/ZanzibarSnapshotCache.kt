package prd.minecraft.suit.core.authz

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.database.DatabaseHandle
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class ObjRelKey(
    val namespace: String,
    val objectId: String,
    val relation: String
)

/**
 * Immutable lock-free Zanzibar relation snapshot for 20 TPS server-thread evaluation (`INV-AUTHZ-001`, `INV-AUTHZ-002`).
 */
class ZanzibarSnapshot(
    val zookie: Zookie,
    tuples: List<AuthzTuple>
) {
    private val byObjRel: Map<ObjRelKey, List<AuthzTuple>>
    private val directByObjRelSubj: Map<ObjRelKey, Map<AuthzSubject, List<AuthzTuple>>>
    private val wildcardByObjRel: Map<ObjRelKey, List<AuthzTuple>>
    private val usersetsByObjRel: Map<ObjRelKey, List<AuthzTuple>>

    init {
        val grouped = HashMap<ObjRelKey, ArrayList<AuthzTuple>>(tuples.size.coerceAtLeast(16))
        val direct = HashMap<ObjRelKey, HashMap<AuthzSubject, ArrayList<AuthzTuple>>>(16)
        val wildcards = HashMap<ObjRelKey, ArrayList<AuthzTuple>>(4)
        val usersets = HashMap<ObjRelKey, ArrayList<AuthzTuple>>(8)
        for (t in tuples) {
            val key = ObjRelKey(t.namespace, t.objectId, t.relation)
            grouped.getOrPut(key) { ArrayList(2) }.add(t)
            if (t.subjectRelation != null) {
                usersets.getOrPut(key) { ArrayList(2) }.add(t)
            } else if (t.subjectNamespace == "user" && t.subjectId == "*") {
                wildcards.getOrPut(key) { ArrayList(1) }.add(t)
            } else {
                val subj = AuthzSubject(t.subjectNamespace, t.subjectId, null)
                direct.getOrPut(key) { HashMap(4) }.getOrPut(subj) { ArrayList(1) }.add(t)
            }
        }
        byObjRel = grouped
        directByObjRelSubj = direct
        wildcardByObjRel = wildcards
        usersetsByObjRel = usersets
    }

    fun tuplesFor(namespace: String, objectId: String, relation: String): List<AuthzTuple> =
        byObjRel[ObjRelKey(namespace, objectId, relation)].orEmpty()

    /**
     * O(1) direct tuple check (ignores wildcard/userset indirection) preserving `expiresAt` filtering (`ADR-029`, `H-1`).
     */
    fun hasDirectActive(
        namespace: String,
        objectId: String,
        relation: String,
        subject: AuthzSubject,
        now: Instant = Instant.now()
    ): Boolean {
        if (subject.relation != null) return false
        val list = directByObjRelSubj[ObjRelKey(namespace, objectId, relation)]?.get(subject) ?: return false
        for (t in list) {
            if (t.isActiveAt(now)) return true
        }
        return false
    }

    fun check(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        registry: ZanzibarNamespaceRegistry,
        now: Instant = Instant.now(),
        depth: Int = 0
    ): Boolean {
        if (depth >= MAX_EVAL_DEPTH) return false
        val expr = registry.exprFor(namespace, relation) ?: UsersetExpr.This
        return evalExpr(expr, subject, namespace, objectId, relation, registry, now, depth)
    }

    private fun evalExpr(
        expr: UsersetExpr,
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        registry: ZanzibarNamespaceRegistry,
        now: Instant,
        depth: Int
    ): Boolean = when (expr) {
        UsersetExpr.This -> evalThis(subject, namespace, objectId, relation, registry, now, depth)
        is UsersetExpr.ComputedUserset ->
            check(subject, namespace, objectId, expr.relation, registry, now, depth + 1)
        is UsersetExpr.FixedUserset ->
            check(subject, expr.namespace, expr.objectId, expr.relation, registry, now, depth + 1)
        is UsersetExpr.TupleToUserset -> {
            val parents = tuplesFor(namespace, objectId, expr.tuplesetRelation)
            var matched = false
            for (p in parents) {
                if (!p.isActiveAt(now)) continue
                if (check(subject, p.subjectNamespace, p.subjectId, expr.computedUsersetRelation, registry, now, depth + 1)) {
                    matched = true
                    break
                }
            }
            matched
        }
        is UsersetExpr.Union -> expr.children.any {
            evalExpr(it, subject, namespace, objectId, relation, registry, now, depth)
        }
        is UsersetExpr.Intersection -> expr.children.isNotEmpty() && expr.children.all {
            evalExpr(it, subject, namespace, objectId, relation, registry, now, depth)
        }
        is UsersetExpr.Exclusion -> {
            val excluded = evalExpr(expr.subtract, subject, namespace, objectId, relation, registry, now, depth)
            if (excluded) false
            else evalExpr(expr.base, subject, namespace, objectId, relation, registry, now, depth)
        }
    }

    private fun evalThis(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        registry: ZanzibarNamespaceRegistry,
        now: Instant,
        depth: Int
    ): Boolean {
        val ext = registry.externalResolverFor(namespace)
        if (ext != null && ext.check(subject, objectId, relation, now)) {
            return true
        }
        val key = ObjRelKey(namespace, objectId, relation)
        if (subject.relation == null) {
            val directMatches = directByObjRelSubj[key]?.get(subject)
            if (directMatches != null) {
                for (t in directMatches) {
                    if (t.isActiveAt(now)) return true
                }
            }
            if (subject.namespace == "user") {
                val wildcardMatches = wildcardByObjRel[key]
                if (wildcardMatches != null) {
                    for (t in wildcardMatches) {
                        if (t.isActiveAt(now)) return true
                    }
                }
            }
        }
        val usersets = usersetsByObjRel[key]
        if (usersets != null) {
            for (t in usersets) {
                if (!t.isActiveAt(now)) continue
                if (t.subjectNamespace == subject.namespace &&
                    t.subjectId == subject.id &&
                    t.subjectRelation == subject.relation
                ) {
                    return true
                }
                val sr = t.subjectRelation ?: continue
                if (depth + 1 < MAX_EVAL_DEPTH &&
                    check(subject, t.subjectNamespace, t.subjectId, sr, registry, now, depth + 1)
                ) {
                    return true
                }
            }
        }
        return false
    }

    fun explain(
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        registry: ZanzibarNamespaceRegistry,
        now: Instant = Instant.now(),
        depth: Int = 0
    ): AuthzExplainNode {
        if (depth >= MAX_EVAL_DEPTH) {
            return AuthzExplainNode("$namespace:$objectId#$relation", false, "max_depth_exceeded")
        }
        val expr = registry.exprFor(namespace, relation) ?: UsersetExpr.This
        return explainExpr(expr, subject, namespace, objectId, relation, registry, now, depth)
    }

    private fun explainExpr(
        expr: UsersetExpr,
        subject: AuthzSubject,
        namespace: String,
        objectId: String,
        relation: String,
        registry: ZanzibarNamespaceRegistry,
        now: Instant,
        depth: Int
    ): AuthzExplainNode = when (expr) {
        UsersetExpr.This -> {
            val matched = evalThis(subject, namespace, objectId, relation, registry, now, depth)
            AuthzExplainNode("this($namespace:$objectId#$relation)", matched)
        }
        is UsersetExpr.ComputedUserset -> {
            val child = explain(subject, namespace, objectId, expr.relation, registry, now, depth + 1)
            AuthzExplainNode("computed(${expr.relation})", child.matched, children = listOf(child))
        }
        is UsersetExpr.FixedUserset -> {
            val child = explain(subject, expr.namespace, expr.objectId, expr.relation, registry, now, depth + 1)
            AuthzExplainNode("fixed(${expr.namespace}:${expr.objectId}#${expr.relation})", child.matched, children = listOf(child))
        }
        is UsersetExpr.TupleToUserset -> {
            val parents = tuplesFor(namespace, objectId, expr.tuplesetRelation).filter { it.isActiveAt(now) }
            val kids = parents.map { p ->
                explain(subject, p.subjectNamespace, p.subjectId, expr.computedUsersetRelation, registry, now, depth + 1)
            }
            AuthzExplainNode(
                "${expr.tuplesetRelation}->${expr.computedUsersetRelation}",
                kids.any { it.matched },
                children = kids
            )
        }
        is UsersetExpr.Union -> {
            val kids = expr.children.map { explainExpr(it, subject, namespace, objectId, relation, registry, now, depth) }
            AuthzExplainNode("union", kids.any { it.matched }, children = kids)
        }
        is UsersetExpr.Intersection -> {
            val kids = expr.children.map { explainExpr(it, subject, namespace, objectId, relation, registry, now, depth) }
            AuthzExplainNode("intersection", kids.isNotEmpty() && kids.all { it.matched }, children = kids)
        }
        is UsersetExpr.Exclusion -> {
            val sub = explainExpr(expr.subtract, subject, namespace, objectId, relation, registry, now, depth)
            val base = explainExpr(expr.base, subject, namespace, objectId, relation, registry, now, depth)
            AuthzExplainNode("exclusion", !sub.matched && base.matched, children = listOf(base, sub))
        }
    }

    companion object {
        const val MAX_EVAL_DEPTH: Int = 16
        val EMPTY = ZanzibarSnapshot(Zookie.ZERO, emptyList())
    }
}

/**
 * Lock-free `AtomicReference` cache with single-flight `Mutex` refresh and monotonic `Zookie` tracking (`INV-AUTHZ-002`).
 */
class ZanzibarSnapshotCache {
    private val logger = LoggerFactory.getLogger(ZanzibarSnapshotCache::class.java)
    private val ref = AtomicReference(ZanzibarSnapshot.EMPTY)
    private val refreshMutex = Mutex()
    private val requestedVersion = AtomicLong(0L)
    private val loadedVersion = AtomicLong(0L)

    @Volatile
    private var lastSchemaKey: String? = null

    fun snapshot(): ZanzibarSnapshot = ref.get()

    fun isDirty(): Boolean = loadedVersion.get() < requestedVersion.get()

    fun markDirty() {
        requestedVersion.incrementAndGet()
    }

    fun replaceForTest(tuples: List<AuthzTuple>, zookie: Zookie = Zookie(1L)) {
        val v = requestedVersion.incrementAndGet()
        ref.set(ZanzibarSnapshot(zookie, tuples))
        loadedVersion.set(v)
    }

    fun clear() {
        ref.set(ZanzibarSnapshot.EMPTY)
        lastSchemaKey = null
        requestedVersion.set(0L)
        loadedVersion.set(0L)
    }

    suspend fun refreshFromDatabase(handle: DatabaseHandle): ZanzibarSnapshot {
        val targetVersion = requestedVersion.incrementAndGet()
        val schemaKey = handle.schema ?: DEFAULT_SCHEMA_KEY
        return refreshMutex.withLock {
            if (loadedVersion.get() >= targetVersion) {
                return@withLock ref.get()
            }
            var attempts = 0
            while (loadedVersion.get() < maxOf(targetVersion, requestedVersion.get()) && attempts < MAX_REFRESH_DRAIN_ATTEMPTS) {
                attempts++
                // Capture version before DB read so concurrent markDirty() leaves loadedVersion < requestedVersion.
                val versionAtStart = requestedVersion.get()
                val loaded = handle.readOnlyRepeatableReadJdbc { conn ->
                    loadSnapshotFromConnection(conn)
                }
                if (!publishLoaded(loaded, versionAtStart, schemaKey)) {
                    break
                }
            }
            ref.get()
        }
    }

    internal fun publishLoaded(
        loaded: ZanzibarSnapshot,
        versionAtStart: Long,
        schemaKey: String = DEFAULT_SCHEMA_KEY
    ): Boolean {
        val current = ref.get()
        val schemaChanged = lastSchemaKey != null && lastSchemaKey != schemaKey
        if (!schemaChanged && loaded.zookie.seq < current.zookie.seq) {
            logger.warn(
                "Ignoring Zanzibar snapshot zookie rollback (loaded={}, current={}, schema={})",
                loaded.zookie.seq,
                current.zookie.seq,
                schemaKey
            )
            return false
        }
        ref.set(loaded)
        lastSchemaKey = schemaKey
        loadedVersion.updateAndGet { maxOf(it, versionAtStart) }
        SuitMetricsRegistry.recordSnapshotRefresh("zanzibar")
        logger.debug("Zanzibar snapshot refreshed (zookie={})", loaded.zookie.seq)
        return true
    }

    private fun loadSnapshotFromConnection(conn: java.sql.Connection): ZanzibarSnapshot {
        val maxSeq = conn.prepareStatement("SELECT COALESCE(MAX(zookie_seq), 0) FROM authz_changelog").use { st ->
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val tuples = ArrayList<AuthzTuple>(256)
        conn.prepareStatement(
            """
            SELECT namespace, object_id, relation, subject_namespace, subject_id, subject_relation, expires_at, zookie_seq
            FROM authz_relation_tuples
            WHERE expires_at IS NULL OR expires_at > NOW()
            """.trimIndent()
        ).use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    tuples.add(
                        AuthzTuple(
                            namespace = rs.getString("namespace"),
                            objectId = rs.getString("object_id"),
                            relation = rs.getString("relation"),
                            subjectNamespace = rs.getString("subject_namespace"),
                            subjectId = rs.getString("subject_id"),
                            subjectRelation = rs.getString("subject_relation"),
                            expiresAt = rs.getTimestamp("expires_at")?.toInstant(),
                            zookieSeq = rs.getLong("zookie_seq")
                        )
                    )
                }
            }
        }
        return ZanzibarSnapshot(Zookie(maxSeq), tuples)
    }

    suspend fun reconcileIfDirty(handle: DatabaseHandle): ZanzibarSnapshot? {
        if (!isDirty()) return null
        return refreshFromDatabase(handle)
    }

    companion object {
        private const val MAX_REFRESH_DRAIN_ATTEMPTS: Int = 4
        internal const val DEFAULT_SCHEMA_KEY: String = "<default>"
    }
}
