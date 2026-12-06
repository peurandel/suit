package prd.minecraft.suit.core.authz

import java.util.concurrent.ConcurrentHashMap

/**
 * Deterministic Zanzibar userset rewrite AST (`this`, `computedUserset`, `tupleToUserset ->`, `union`, `intersection`, `exclusion`).
 */
sealed interface UsersetExpr {
    data object This : UsersetExpr

    data class ComputedUserset(val relation: String) : UsersetExpr

    data class TupleToUserset(
        val tuplesetRelation: String,
        val computedUsersetRelation: String
    ) : UsersetExpr

    /**
     * Evaluates a fixed global object relation (e.g. `server:global#staff_admin`).
     */
    data class FixedUserset(
        val namespace: String,
        val objectId: String,
        val relation: String
    ) : UsersetExpr

    data class Union(val children: List<UsersetExpr>) : UsersetExpr

    data class Intersection(val children: List<UsersetExpr>) : UsersetExpr

    data class Exclusion(val base: UsersetExpr, val subtract: UsersetExpr) : UsersetExpr
}

class RelationBuilder {
    private var expr: UsersetExpr = UsersetExpr.This

    fun thisUserset(): UsersetExpr = UsersetExpr.This

    fun computed(relation: String): UsersetExpr = UsersetExpr.ComputedUserset(relation)

    fun tupleToUserset(tuplesetRelation: String, computedRelation: String): UsersetExpr =
        UsersetExpr.TupleToUserset(tuplesetRelation, computedRelation)

    fun fixed(namespace: String, objectId: String, relation: String): UsersetExpr =
        UsersetExpr.FixedUserset(namespace, objectId, relation)

    fun union(vararg children: UsersetExpr): UsersetExpr =
        UsersetExpr.Union(children.toList())

    fun intersection(vararg children: UsersetExpr): UsersetExpr =
        UsersetExpr.Intersection(children.toList())

    fun exclusion(base: UsersetExpr, subtract: UsersetExpr): UsersetExpr =
        UsersetExpr.Exclusion(base, subtract)

    fun set(expression: UsersetExpr) {
        this.expr = expression
    }

    internal fun build(): UsersetExpr = expr
}

class NamespaceBuilder(private val namespace: String) {
    private val relations = LinkedHashMap<String, UsersetExpr>()

    fun relation(name: String, block: RelationBuilder.() -> Unit = {}) {
        require(name.isNotBlank()) { "Relation name in namespace '$namespace' must not be blank" }
        val builder = RelationBuilder().apply(block)
        relations[name] = builder.build()
    }

    internal fun build(): Map<String, UsersetExpr> = relations.toMap()
}

class ZanzibarSchemaBuilder {
    private val namespaces = LinkedHashMap<String, MutableMap<String, UsersetExpr>>()

    fun namespace(name: String, block: NamespaceBuilder.() -> Unit) {
        require(name.isNotBlank()) { "Namespace must not be blank" }
        val built = NamespaceBuilder(name).apply(block).build()
        val target = namespaces.computeIfAbsent(name) { LinkedHashMap() }
        target.putAll(built)
    }

    internal fun build(): Map<String, Map<String, UsersetExpr>> = namespaces
}

/**
 * Lock-free read-only delegate invoked by Zanzibar during `This` evaluation for domain-owned
 * namespaces (`guild`, `zone`), eliminating dual-write drift while preserving unified graph queries.
 */
fun interface ExternalRelationResolver {
    fun check(subject: AuthzSubject, objectId: String, relation: String, now: java.time.Instant): Boolean
}

/**
 * Thread-safe namespace schema registry with fail-closed cycle and missing-reference validation (`REQ-AUTHZ-001`).
 */
class ZanzibarNamespaceRegistry {
    private val schemas = ConcurrentHashMap<String, ConcurrentHashMap<String, UsersetExpr>>()
    private val externalResolvers = ConcurrentHashMap<String, ExternalRelationResolver>()

    fun register(block: ZanzibarSchemaBuilder.() -> Unit) {
        val built = ZanzibarSchemaBuilder().apply(block).build()
        for ((ns, rels) in built) {
            val target = schemas.computeIfAbsent(ns) { ConcurrentHashMap() }
            target.putAll(rels)
        }
    }

    fun registerExternalResolver(namespace: String, resolver: ExternalRelationResolver) {
        require(namespace.isNotBlank()) { "namespace must not be blank" }
        externalResolvers[namespace] = resolver
    }

    fun externalResolverFor(namespace: String): ExternalRelationResolver? =
        externalResolvers[namespace]

    fun exprFor(namespace: String, relation: String): UsersetExpr? =
        schemas[namespace]?.get(relation)

    fun hasNamespace(namespace: String): Boolean = schemas.containsKey(namespace)

    fun clearForTest() {
        schemas.clear()
        externalResolvers.clear()
    }

    /**
     * Validates that all `ComputedUserset` and `FixedUserset` targets exist and that no intra-namespace
     * rewrite cycle exists. Throws [IllegalStateException] on violation so startup fails closed.
     */
    fun validateNoCyclesAndMissingRefs() {
        for ((ns, relMap) in schemas) {
            for ((rel, expr) in relMap) {
                validateReferences(ns, rel, expr)
            }
            val visiting = HashSet<String>()
            val visited = HashSet<String>()
            for (rel in relMap.keys) {
                detectIntraNamespaceCycle(ns, rel, relMap, visiting, visited)
            }
        }
    }

    private fun validateReferences(ns: String, rel: String, expr: UsersetExpr) {
        when (expr) {
            UsersetExpr.This -> Unit
            is UsersetExpr.ComputedUserset -> {
                if (schemas[ns]?.containsKey(expr.relation) != true) {
                    throw IllegalStateException(
                        "Zanzibar schema error: '$ns#$rel' references undefined relation '$ns#${expr.relation}'"
                    )
                }
            }
            is UsersetExpr.TupleToUserset -> {
                if (schemas[ns]?.containsKey(expr.tuplesetRelation) != true) {
                    throw IllegalStateException(
                        "Zanzibar schema error: '$ns#$rel' references undefined tupleset '$ns#${expr.tuplesetRelation}'"
                    )
                }
            }
            is UsersetExpr.FixedUserset -> {
                if (schemas[expr.namespace]?.containsKey(expr.relation) != true) {
                    throw IllegalStateException(
                        "Zanzibar schema error: '$ns#$rel' references undefined fixed userset '${expr.namespace}:${expr.objectId}#${expr.relation}'"
                    )
                }
            }
            is UsersetExpr.Union -> expr.children.forEach { validateReferences(ns, rel, it) }
            is UsersetExpr.Intersection -> expr.children.forEach { validateReferences(ns, rel, it) }
            is UsersetExpr.Exclusion -> {
                validateReferences(ns, rel, expr.base)
                validateReferences(ns, rel, expr.subtract)
            }
        }
    }

    private fun detectIntraNamespaceCycle(
        ns: String,
        rel: String,
        relMap: Map<String, UsersetExpr>,
        visiting: MutableSet<String>,
        visited: MutableSet<String>
    ) {
        if (visited.contains(rel)) return
        if (!visiting.add(rel)) {
            throw IllegalStateException("Zanzibar schema cycle detected in namespace '$ns' at relation '$rel'")
        }
        val expr = relMap[rel]
        if (expr != null) {
            collectLocalComputedRefs(expr).forEach { target ->
                detectIntraNamespaceCycle(ns, target, relMap, visiting, visited)
            }
        }
        visiting.remove(rel)
        visited.add(rel)
    }

    private fun collectLocalComputedRefs(expr: UsersetExpr): List<String> = when (expr) {
        UsersetExpr.This -> emptyList()
        is UsersetExpr.ComputedUserset -> listOf(expr.relation)
        is UsersetExpr.TupleToUserset -> emptyList()
        is UsersetExpr.FixedUserset -> emptyList()
        is UsersetExpr.Union -> expr.children.flatMap(::collectLocalComputedRefs)
        is UsersetExpr.Intersection -> expr.children.flatMap(::collectLocalComputedRefs)
        is UsersetExpr.Exclusion -> collectLocalComputedRefs(expr.base) + collectLocalComputedRefs(expr.subtract)
    }
}
