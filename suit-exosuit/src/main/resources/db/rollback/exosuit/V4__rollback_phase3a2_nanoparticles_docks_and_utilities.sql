-- Rollback for suit-exosuit V4 (Phase 3A-2 docked armor stands and utility parts).

DELETE FROM suit_part_definitions
WHERE part_id IN (
    'muzzle_mining_laser',
    'tac_ore_scanner',
    'tac_precision_hover',
    'tac_repair_beam'
);

DROP INDEX IF EXISTS idx_suit_docked_stands_owner_status;
DROP INDEX IF EXISTS idx_suit_docked_stands_dim_status;
DROP INDEX IF EXISTS uq_suit_docked_stands_active_suit;
DROP TABLE IF EXISTS suit_docked_stands;
