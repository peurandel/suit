package prd.minecraft.suit.core.authz

import java.time.Instant
import java.util.UUID

/**
 * Strongly typed Zanzibar object reference (`namespace:object_id`).
 */
data class AuthzObject(
    val namespace: String,
    val objectId: String
) {
    init {
        require(namespace.isNotBlank()) { "namespace must not be blank" }
        require(objectId.isNotBlank()) { "objectId must not be blank" }
    }

    override fun toString(): String = "$namespace:$objectId"

    companion object {
        fun parse(raw: String): AuthzObject {
            val idx = raw.indexOf(':')
            require(idx > 0 && idx < raw.length - 1) { "Invalid AuthzObject '$raw' (expected <namespace>:<object_id>)" }
            return AuthzObject(raw.substring(0, idx).trim(), raw.substring(idx + 1).trim())
        }
    }
}

/**
 * Strongly typed Zanzibar subject (`user:<uuid>`, `user:*`, or `<ns>:<id>#<relation>`).
 */
data class AuthzSubject(
    val namespace: String,
    val id: String,
    val relation: String? = null
) {
    init {
        require(namespace.isNotBlank()) { "subjectNamespace must not be blank" }
        require(id.isNotBlank()) { "subjectId must not be blank" }
        require(relation == null || relation.isNotBlank()) { "subjectRelation must not be blank when present" }
    }

    override fun toString(): String =
        if (relation == null) "$namespace:$id" else "$namespace:$id#$relation"

    companion object {
        val WILDCARD_USER = AuthzSubject("user", "*")

        fun user(uuid: UUID): AuthzSubject = AuthzSubject("user", uuid.toString())

        fun userset(namespace: String, objectId: String, relation: String): AuthzSubject =
            AuthzSubject(namespace, objectId, relation)

        fun parse(raw: String): AuthzSubject {
            val trimmed = raw.trim()
            val hashIdx = trimmed.indexOf('#')
            val objPart = if (hashIdx >= 0) trimmed.substring(0, hashIdx) else trimmed
            val relPart = if (hashIdx >= 0) trimmed.substring(hashIdx + 1).trim() else null
            val colonIdx = objPart.indexOf(':')
            require(colonIdx > 0 && colonIdx < objPart.length - 1) {
                "Invalid AuthzSubject '$raw' (expected <ns>:<id> or <ns>:<id>#<rel>)"
            }
            return AuthzSubject(
                namespace = objPart.substring(0, colonIdx).trim(),
                id = objPart.substring(colonIdx + 1).trim(),
                relation = relPart
            )
        }
    }
}

/**
 * Monotonic consistency token backed by `authz_changelog.zookie_seq` (`INV-AUTHZ-002`).
 */
@JvmInline
value class Zookie(val seq: Long) : Comparable<Zookie> {
    override fun compareTo(other: Zookie): Int = seq.compareTo(other.seq)

    companion object {
        val ZERO = Zookie(0L)
    }
}

/**
 * Persisted relation tuple row (`authz_relation_tuples`).
 */
data class AuthzTuple(
    val namespace: String,
    val objectId: String,
    val relation: String,
    val subjectNamespace: String,
    val subjectId: String,
    val subjectRelation: String? = null,
    val expiresAt: Instant? = null,
    val zookieSeq: Long = 0L
) {
    fun isActiveAt(now: Instant): Boolean = expiresAt == null || now.isBefore(expiresAt)

    fun subject(): AuthzSubject = AuthzSubject(subjectNamespace, subjectId, subjectRelation)
}

/**
 * Transactional tuple mutation applied atomically via `SuitAuthzEngine.writeTuplesInTx`.
 */
sealed interface TupleMutation {
    val namespace: String
    val objectId: String
    val relation: String

    data class Upsert(
        override val namespace: String,
        override val objectId: String,
        override val relation: String,
        val subjectNamespace: String,
        val subjectId: String,
        val subjectRelation: String? = null,
        val expiresAt: Instant? = null
    ) : TupleMutation {
        constructor(
            obj: AuthzObject,
            relation: String,
            subject: AuthzSubject,
            expiresAt: Instant? = null
        ) : this(obj.namespace, obj.objectId, relation, subject.namespace, subject.id, subject.relation, expiresAt)
    }

    data class Delete(
        override val namespace: String,
        override val objectId: String,
        override val relation: String,
        val subjectNamespace: String,
        val subjectId: String,
        val subjectRelation: String? = null
    ) : TupleMutation {
        constructor(
            obj: AuthzObject,
            relation: String,
            subject: AuthzSubject
        ) : this(obj.namespace, obj.objectId, relation, subject.namespace, subject.id, subject.relation)
    }

    /**
     * Deletes all tuples for `(namespace, objectId)` (or specific `relation` if non-null).
     */
    data class DeleteByObject(
        override val namespace: String,
        override val objectId: String,
        override val relation: String = ""
    ) : TupleMutation
}

/**
 * Diagnostic evaluation tree returned by `SuitAuthzEngine.explain`.
 */
data class AuthzExplainNode(
    val rule: String,
    val matched: Boolean,
    val detail: String = "",
    val children: List<AuthzExplainNode> = emptyList()
)
