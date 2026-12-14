-- suit-exosuit V6 (ADR-028): Spawn Starter Core Terminal grants ledger, audit trail, and Council/Ops core parameters.

ALTER TABLE armory_deliveries
    DROP CONSTRAINT IF EXISTS chk_armory_deliveries_package_type_valid;

ALTER TABLE armory_deliveries
    ADD CONSTRAINT chk_armory_deliveries_package_type_valid
    CHECK (package_type IN (
        'CORE_PURCHASE',
        'TUNED_OUTPUT',
        'DETACHED_SALVAGE',
        'ROLLBACK_ESCROW',
        'STARTER_CORE_GRANT'
    ));

CREATE TABLE IF NOT EXISTS suit_starter_core_grants (
    user_uuid UUID PRIMARY KEY REFERENCES users(uuid),
    remaining_grants INT NOT NULL DEFAULT 1 CHECK (remaining_grants >= 0),
    total_granted INT NOT NULL DEFAULT 1 CHECK (total_granted >= 0),
    total_claimed INT NOT NULL DEFAULT 0 CHECK (total_claimed >= 0),
    last_claimed_at TIMESTAMPTZ NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS suit_starter_core_grant_audit (
    audit_id UUID PRIMARY KEY,
    user_uuid UUID NOT NULL REFERENCES users(uuid),
    action VARCHAR(16) NOT NULL CHECK (action IN ('CLAIM', 'OPS_GRANT', 'INIT')),
    delta INT NOT NULL,
    actor_uuid UUID NULL REFERENCES users(uuid),
    core_uuid UUID NULL REFERENCES suit_cores(core_uuid),
    core_part_id VARCHAR(64) NULL,
    reason VARCHAR(255) NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_suit_starter_core_grant_audit_user_created
    ON suit_starter_core_grant_audit (user_uuid, created_at DESC);

INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES
    ('suit.starter_core.part_id', 'EXOSUIT', 'COUNCIL', 'STRING', 'core_standard_mk1', NULL, NULL, 'Active physical suit core part_id dispensed by Spawn Starter Core Terminal'),
    ('suit.starter_core.required_research_node', 'EXOSUIT', 'COUNCIL', 'STRING', 'NONE', NULL, NULL, 'Optional suit-research node key required before claiming starter core (NONE = unlocked)'),
    ('suit.starter_core.default_grants', 'EXOSUIT', 'COUNCIL', 'INT', '1', '0', '10', 'Default initial starter core claim count granted to every new player')
ON CONFLICT (param_key) DO NOTHING;
