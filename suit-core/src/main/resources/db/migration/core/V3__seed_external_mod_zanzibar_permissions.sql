-- suit-core V3 (ADR-024): Seed explicit Zanzibar command bundles for staff_admin and staff_moderator.
-- Removes implicit global staff_admin wildcard over command:* (closing staff_owner/grim.exempt/chunkyborder.bypass leaks).

INSERT INTO authz_changelog (namespace, object_id, relation, op)
SELECT 'command', 'v3_external_mod_seed', 'execute', 'BACKFILL'
WHERE NOT EXISTS (
    SELECT 1
    FROM authz_changelog
    WHERE namespace = 'command'
      AND object_id = 'v3_external_mod_seed'
      AND relation = 'execute'
      AND op = 'BACKFILL'
);

WITH seed_zookie AS (
    SELECT COALESCE(MAX(zookie_seq), 1) AS seq
    FROM authz_changelog
    WHERE namespace = 'command'
      AND object_id = 'v3_external_mod_seed'
      AND relation = 'execute'
      AND op = 'BACKFILL'
)
INSERT INTO authz_relation_tuples (
    tuple_id,
    namespace,
    object_id,
    relation,
    subject_namespace,
    subject_id,
    subject_relation,
    expires_at,
    created_by,
    reason,
    zookie_seq
)
SELECT
    v.tuple_id,
    'command',
    v.object_id,
    'execute',
    'server',
    'global',
    v.subject_relation,
    NULL,
    NULL,
    v.reason,
    seed_zookie.seq
FROM seed_zookie
CROSS JOIN (
    VALUES
        ('00000000-0000-4000-8000-000000000301'::uuid, 'suit.ops.*', 'staff_admin', 'V3 seed: staff_admin ops commands'),
        ('00000000-0000-4000-8000-000000000302'::uuid, 'spark.*', 'staff_admin', 'V3 seed: staff_admin spark profiler'),
        ('00000000-0000-4000-8000-000000000303'::uuid, 'chunky.*', 'staff_admin', 'V3 seed: staff_admin chunky pregen'),
        ('00000000-0000-4000-8000-000000000305'::uuid, 'servercore.*', 'staff_admin', 'V3 seed: staff_admin servercore'),
        ('00000000-0000-4000-8000-000000000306'::uuid, 'ledger.commands.*', 'staff_admin', 'V3 seed: staff_admin ledger'),
        ('00000000-0000-4000-8000-000000000307'::uuid, 'bluemap.*', 'staff_admin', 'V3 seed: staff_admin bluemap'),
        ('00000000-0000-4000-8000-000000000308'::uuid, 'ledger.commands.inspect', 'staff_moderator', 'V3 seed: staff_moderator ledger inspect'),
        ('00000000-0000-4000-8000-000000000309'::uuid, 'ledger.commands.search', 'staff_moderator', 'V3 seed: staff_moderator ledger search'),
        ('00000000-0000-4000-8000-000000000310'::uuid, 'ledger.commands.preview', 'staff_moderator', 'V3 seed: staff_moderator ledger preview'),
        ('00000000-0000-4000-8000-000000000311'::uuid, 'grim.alerts', 'staff_moderator', 'V3 seed: staff_moderator grim alerts'),
        ('00000000-0000-4000-8000-000000000312'::uuid, 'ledger.commands.page', 'staff_moderator', 'V3 seed: staff_moderator ledger page')
) AS v(tuple_id, object_id, subject_relation, reason)
ON CONFLICT DO NOTHING;
