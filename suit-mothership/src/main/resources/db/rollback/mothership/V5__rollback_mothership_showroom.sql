-- Rollback for suit-mothership V5 (ADR-027 Phase 1 Showroom)

DELETE FROM parameter_audit_log
WHERE param_key IN (
    'showroom.suit_min_price',
    'showroom.suit_listing_fee',
    'showroom.rotation_interval_sec',
    'showroom.max_slots',
    'showroom.enabled'
);

DELETE FROM system_parameters
WHERE param_key IN (
    'showroom.suit_min_price',
    'showroom.suit_listing_fee',
    'showroom.rotation_interval_sec',
    'showroom.max_slots',
    'showroom.enabled'
);

DROP INDEX IF EXISTS idx_showroom_curated_active_order;
DROP TABLE IF EXISTS mothership_showroom_curated;
DROP TABLE IF EXISTS mothership_showroom_slots;
