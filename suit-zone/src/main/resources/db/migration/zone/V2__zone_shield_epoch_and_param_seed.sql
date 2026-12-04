-- suit-zone V2: Monotonic shield_epoch CAS guard (Audit C-08) and zone.shield.coin_per_hp seed (Audit M-16).

ALTER TABLE zone_shield_schedules
    ADD COLUMN IF NOT EXISTS shield_epoch BIGINT NOT NULL DEFAULT 0;

INSERT INTO system_parameters (
    param_key, category, access_tier, value_type, param_value, min_value, max_value, description
)
VALUES (
    'zone.shield.coin_per_hp',
    'WORLD',
    'COUNCIL',
    'LONG',
    '10',
    '1',
    '1000000',
    'Coins required per 1 HP of Plasma Shield battery recharge'
)
ON CONFLICT (param_key) DO NOTHING;
