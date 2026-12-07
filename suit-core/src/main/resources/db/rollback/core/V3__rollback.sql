-- Rollback for suit-core V3 (ADR-024 explicit external mod Zanzibar permission seeds).

DELETE FROM authz_relation_tuples
WHERE tuple_id IN (
    '00000000-0000-4000-8000-000000000301'::uuid,
    '00000000-0000-4000-8000-000000000302'::uuid,
    '00000000-0000-4000-8000-000000000303'::uuid,
    '00000000-0000-4000-8000-000000000305'::uuid,
    '00000000-0000-4000-8000-000000000306'::uuid,
    '00000000-0000-4000-8000-000000000307'::uuid,
    '00000000-0000-4000-8000-000000000308'::uuid,
    '00000000-0000-4000-8000-000000000309'::uuid,
    '00000000-0000-4000-8000-000000000310'::uuid,
    '00000000-0000-4000-8000-000000000311'::uuid,
    '00000000-0000-4000-8000-000000000312'::uuid
);

DELETE FROM authz_changelog
WHERE namespace = 'command'
  AND object_id = 'v3_external_mod_seed'
  AND relation = 'execute'
  AND op = 'BACKFILL';
