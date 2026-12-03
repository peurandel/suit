-- Rollback plan for V8_3__zone_shield_epoch.sql (Audit C-08).

ALTER TABLE zone_shield_schedules
    DROP COLUMN IF EXISTS shield_epoch;
