-- suit-planets V2: clear unused material_quota_json seed from security_statute_indemnity_tiers (S4-03)

UPDATE security_statute_indemnity_tiers
SET material_quota_json = '{}'::jsonb
WHERE material_quota_json <> '{}'::jsonb;
