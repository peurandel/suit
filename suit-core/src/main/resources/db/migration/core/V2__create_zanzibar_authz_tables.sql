-- suit-core V2 (ADR-021): Single-ledger Zanzibar ReBAC engine tables & governance parameter seeds.
-- Invariants:
--   INV-AUTHZ-001: Single relation tuple ledger with immediate query-time expires_at invalidation.
--   INV-AUTHZ-002: Monotonic authz_changelog.zookie_seq for causal New-Enemy consistency.

CREATE TABLE IF NOT EXISTS authz_changelog (
    zookie_seq BIGSERIAL PRIMARY KEY,
    namespace VARCHAR(64) NOT NULL,
    object_id VARCHAR(128) NOT NULL,
    relation VARCHAR(64) NOT NULL,
    op VARCHAR(16) NOT NULL,
    changed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_authz_changelog_op CHECK (op IN ('UPSERT', 'DELETE', 'BACKFILL'))
);

CREATE TABLE IF NOT EXISTS authz_relation_tuples (
    tuple_id UUID PRIMARY KEY,
    namespace VARCHAR(64) NOT NULL,
    object_id VARCHAR(128) NOT NULL,
    relation VARCHAR(64) NOT NULL,
    subject_namespace VARCHAR(64) NOT NULL,
    subject_id VARCHAR(128) NOT NULL,
    subject_relation VARCHAR(64) NULL,
    expires_at TIMESTAMPTZ NULL,
    created_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    reason VARCHAR(255) NOT NULL DEFAULT '',
    zookie_seq BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_authz_tuple_non_blank CHECK (
        LENGTH(TRIM(namespace)) > 0 AND
        LENGTH(TRIM(object_id)) > 0 AND
        LENGTH(TRIM(relation)) > 0 AND
        LENGTH(TRIM(subject_namespace)) > 0 AND
        LENGTH(TRIM(subject_id)) > 0
    ),
    CONSTRAINT uq_authz_relation_tuple UNIQUE NULLS NOT DISTINCT (
        namespace, object_id, relation, subject_namespace, subject_id, subject_relation
    )
);

CREATE INDEX IF NOT EXISTS idx_authz_tuples_obj_rel
    ON authz_relation_tuples (namespace, object_id, relation);

CREATE INDEX IF NOT EXISTS idx_authz_tuples_subj
    ON authz_relation_tuples (subject_namespace, subject_id, subject_relation);

CREATE INDEX IF NOT EXISTS idx_authz_tuples_expires
    ON authz_relation_tuples (expires_at)
    WHERE expires_at IS NOT NULL;

CREATE TABLE IF NOT EXISTS authz_audit_log (
    id BIGSERIAL PRIMARY KEY,
    zookie_seq BIGINT NOT NULL,
    op VARCHAR(16) NOT NULL,
    namespace VARCHAR(64) NOT NULL,
    object_id VARCHAR(128) NOT NULL,
    relation VARCHAR(64) NOT NULL,
    subject_namespace VARCHAR(64) NOT NULL,
    subject_id VARCHAR(128) NOT NULL,
    subject_relation VARCHAR(64) NULL,
    expires_at TIMESTAMPTZ NULL,
    actor_uuid UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    reason VARCHAR(255) NOT NULL DEFAULT '',
    changed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_authz_audit_obj_rel
    ON authz_audit_log (namespace, object_id, relation, changed_at DESC);

-- Seed core Discord anti-metagaming governance parameters (idempotent).
INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES
    ('discord.public_chat_bridge.enabled', 'DISCORD', 'DEV_DEBUG', 'BOOLEAN', 'false', NULL, NULL, 'Whether public in-game chat is mirrored to Discord (disabled by default to prevent metagaming)'),
    ('discord.presence_feed.enabled', 'DISCORD', 'DEV_DEBUG', 'BOOLEAN', 'false', NULL, NULL, 'Whether live player login/logout presence radar is mirrored to Discord (disabled by default)')
ON CONFLICT (param_key) DO NOTHING;
