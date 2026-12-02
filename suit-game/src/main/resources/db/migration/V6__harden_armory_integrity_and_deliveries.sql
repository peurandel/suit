-- V6: Armory integrity hardening, bidirectional core<->suit 1:1 consistency,
-- strict DESTROYED core lifecycle CHECK, data-driven variable slot bounds CHECK,
-- armory_deliveries 3-step delivery preservation, and ADR-011/012 parameter alignment (Phase 3A-1.5).

-- 1. Strict suit_cores lifecycle consistency including DESTROYED state & destroyed_at timestamp
ALTER TABLE suit_cores
    ADD COLUMN IF NOT EXISTS destroyed_at TIMESTAMPTZ NULL;

UPDATE suit_cores sc
SET destroyed_at = COALESCE(
    (SELECT s.destroyed_at FROM suits s WHERE s.suit_uuid = sc.assembled_suit_uuid),
    NOW()
)
WHERE sc.status = 'DESTROYED' AND sc.destroyed_at IS NULL;

ALTER TABLE suit_cores
    DROP CONSTRAINT IF EXISTS chk_suit_cores_lifecycle_consistency;

ALTER TABLE suit_cores
    ADD CONSTRAINT chk_suit_cores_lifecycle_consistency CHECK (
        (status = 'AVAILABLE'
            AND assembled_suit_uuid IS NULL
            AND assembled_at IS NULL
            AND destroyed_at IS NULL)
        OR (status = 'ASSEMBLED'
            AND assembled_suit_uuid IS NOT NULL
            AND assembled_at IS NOT NULL
            AND destroyed_at IS NULL)
        OR (status = 'DESTROYED'
            AND destroyed_at IS NOT NULL
            AND (
                (assembled_suit_uuid IS NULL AND assembled_at IS NULL)
                OR (assembled_suit_uuid IS NOT NULL AND assembled_at IS NOT NULL)
            ))
    );

-- 2. Bidirectional 1:1 consistency between suit_cores.assembled_suit_uuid and suits.core_uuid
-- Uses mutual composite FKs (MATCH SIMPLE DEFERRABLE INITIALLY DEFERRED):
-- - Legacy suits (suits.core_uuid IS NULL) and unassembled cores (assembled_suit_uuid IS NULL) pass MATCH SIMPLE.
-- - Whenever linked, COMMIT verifies suit_cores(core_uuid, assembled_suit_uuid) == suits(core_uuid, suit_uuid).
CREATE UNIQUE INDEX IF NOT EXISTS uq_suit_cores_assembled_suit_uuid
    ON suit_cores (assembled_suit_uuid)
    WHERE assembled_suit_uuid IS NOT NULL;

ALTER TABLE suits
    ADD CONSTRAINT uq_suits_suit_core_pair UNIQUE (suit_uuid, core_uuid);

ALTER TABLE suit_cores
    ADD CONSTRAINT uq_suit_cores_core_suit_pair UNIQUE (core_uuid, assembled_suit_uuid);

ALTER TABLE suit_cores
    ADD CONSTRAINT fk_suit_cores_assembled_suit_pair
    FOREIGN KEY (assembled_suit_uuid, core_uuid)
    REFERENCES suits (suit_uuid, core_uuid)
    MATCH SIMPLE
    DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE suits
    ADD CONSTRAINT fk_suits_core_assembled_pair
    FOREIGN KEY (core_uuid, suit_uuid)
    REFERENCES suit_cores (core_uuid, assembled_suit_uuid)
    MATCH SIMPLE
    DEFERRABLE INITIALLY DEFERRED;

-- 3. Suits assembly idempotency key & persisted display name for delayed /suit claim fidelity
ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS assembly_idempotency_key UUID NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_suits_assembly_idempotency_key
    ON suits (assembly_idempotency_key)
    WHERE assembly_idempotency_key IS NOT NULL;

ALTER TABLE suits
    ADD COLUMN IF NOT EXISTS display_name VARCHAR(128) NULL;

-- 4. Data-driven variable slot bounds CHECK aligned with GUI (6 tactical / 4 software) and Combat HUD
ALTER TABLE suit_part_definitions
    DROP CONSTRAINT IF EXISTS chk_suit_part_defs_variable_slot_bounds;

ALTER TABLE suit_part_definitions
    ADD CONSTRAINT chk_suit_part_defs_variable_slot_bounds CHECK (
        (NOT (spec_json ? 'tactical_slot_count')
            OR jsonb_typeof(spec_json->'tactical_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'tactical_slot_count') = 'number'
                AND (spec_json->>'tactical_slot_count')::int BETWEEN 0 AND 6))
        AND (NOT (spec_json ? 'software_slot_count')
            OR jsonb_typeof(spec_json->'software_slot_count') = 'null'
            OR (jsonb_typeof(spec_json->'software_slot_count') = 'number'
                AND (spec_json->>'software_slot_count')::int BETWEEN 0 AND 4))
    );

-- Backfill explicit weapon_offensive = true on V5 combat muzzles to separate future ADR-012 utility tools
UPDATE suit_part_definitions
SET spec_json = jsonb_set(spec_json, '{weapon_offensive}', 'true'::jsonb, true)
WHERE part_id IN (
    'muzzle_etc_rail',
    'muzzle_rotary_venturi',
    'muzzle_acoustic_cavitation',
    'muzzle_nano_corrosive'
)
AND NOT (spec_json ? 'weapon_offensive');

-- 5. Normalize system_parameters categories to UPPERCASE and seed V6 alignment parameters
UPDATE system_parameters
SET category = UPPER(category)
WHERE category <> UPPER(category);

INSERT INTO system_parameters (param_key, category, access_tier, value_type, param_value, min_value, max_value, description)
VALUES
    ('suit.legacy_direct_buy_enabled', 'ARMORY', 'COUNCIL', 'BOOLEAN', 'false', NULL, NULL, 'Whether Phase 2 legacy /suit buy direct Mk.1 purchase is enabled for regular players'),
    ('mothership.safezone.protect_blocks', 'WORLD', 'COUNCIL', 'BOOLEAN', 'false', NULL, NULL, 'Whether Mothership safezone blocks non-OP block breaking inside its radius')
ON CONFLICT (param_key) DO NOTHING;

-- 6. 3-step persisted delivery table for physical core purchases, re-tuning outputs,
-- detached salvage parts/armor, and offline/overflow rollback escrow returns (INV-CNC-003 ~ 005, INV-INST-004).
CREATE TABLE IF NOT EXISTS armory_deliveries (
    delivery_id UUID PRIMARY KEY,
    idempotency_key UUID NULL,
    owner_uuid UUID NOT NULL REFERENCES users(uuid),
    suit_uuid UUID NULL REFERENCES suits(suit_uuid),
    package_type VARCHAR(24) NOT NULL,
    payload_json JSONB NOT NULL,
    delivery_status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
    delivery_token UUID NULL,
    delivery_reserved_at TIMESTAMPTZ NULL,
    delivered_at TIMESTAMPTZ NULL,
    parent_delivery_id UUID NULL REFERENCES armory_deliveries(delivery_id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_armory_deliveries_package_type_valid CHECK (
        package_type IN ('CORE_PURCHASE', 'TUNED_OUTPUT', 'DETACHED_SALVAGE', 'ROLLBACK_ESCROW')
    ),
    CONSTRAINT chk_armory_deliveries_status_valid CHECK (
        delivery_status IN ('AVAILABLE', 'DELIVERING', 'DELIVERED')
    ),
    CONSTRAINT chk_armory_deliveries_state_consistency CHECK (
        (delivery_status = 'AVAILABLE'
            AND delivery_token IS NULL
            AND delivery_reserved_at IS NULL
            AND delivered_at IS NULL)
        OR (delivery_status = 'DELIVERING'
            AND delivery_token IS NOT NULL
            AND delivery_reserved_at IS NOT NULL
            AND delivered_at IS NULL)
        OR (delivery_status = 'DELIVERED'
            AND delivered_at IS NOT NULL)
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_armory_deliveries_idempotency_key
    ON armory_deliveries (idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_armory_deliveries_owner_status
    ON armory_deliveries (owner_uuid, delivery_status, created_at ASC);

CREATE INDEX IF NOT EXISTS idx_armory_deliveries_stale
    ON armory_deliveries (delivery_status, delivery_reserved_at)
    WHERE delivery_status = 'DELIVERING';
