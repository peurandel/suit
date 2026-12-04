-- Rollback plan for suit-zone V2 (shield_epoch + zone.shield.coin_per_hp seed).

ALTER TABLE zone_shield_schedules
    DROP COLUMN IF EXISTS shield_epoch;

DELETE FROM parameter_audit_log WHERE param_key = 'zone.shield.coin_per_hp';
DELETE FROM system_parameters WHERE param_key = 'zone.shield.coin_per_hp';
