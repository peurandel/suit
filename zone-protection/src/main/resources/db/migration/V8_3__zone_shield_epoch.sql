-- Audit C-08: Monotonic shield_epoch on zone_shield_schedules so stale async shield HP checkpoints
-- can NEVER overwrite a newer paid Shield Battery recharge, collapse, or admin config update.

ALTER TABLE zone_shield_schedules
    ADD COLUMN IF NOT EXISTS shield_epoch BIGINT NOT NULL DEFAULT 0;
