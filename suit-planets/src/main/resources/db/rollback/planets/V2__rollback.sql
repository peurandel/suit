-- Rollback suit-planets V2 (S4-03): restore initial V1 material_quota_json seed values

UPDATE security_statute_indemnity_tiers
SET material_quota_json = '{"repair_kits": 32}'::jsonb
WHERE tier_key = 'standard_10_1_to_15_0';

UPDATE security_statute_indemnity_tiers
SET material_quota_json = '{"repair_kits": 256}'::jsonb
WHERE tier_key = 'fallback_15_1_to_20_0';
