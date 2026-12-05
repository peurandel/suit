-- suit-news-quest V1: Upfront-escrowed contract quests, deterministic claims, and onboarding NPC tutorials (INV-QST-001).

CREATE TABLE IF NOT EXISTS quest_contracts (
    contract_id UUID PRIMARY KEY,
    contract_key VARCHAR(64) NULL UNIQUE,
    issuer_type VARCHAR(16) NOT NULL,
    issuer_uuid UUID NULL REFERENCES users(uuid),
    title VARCHAR(128) NOT NULL,
    objective_type VARCHAR(24) NOT NULL,
    objective_target VARCHAR(128) NOT NULL,
    target_amount BIGINT NOT NULL,
    reward_coins BIGINT NOT NULL,
    escrowed_coins BIGINT NOT NULL DEFAULT 0,
    remaining_escrow_coins BIGINT NOT NULL DEFAULT 0,
    max_completions INTEGER NOT NULL DEFAULT 1,
    completed_count INTEGER NOT NULL DEFAULT 0,
    per_account_limit INTEGER NOT NULL DEFAULT 1,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    expires_at TIMESTAMPTZ NULL,
    idempotency_key UUID NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_quest_contracts_issuer_type CHECK (issuer_type IN ('FIXED_NPC', 'FACTORY_AI', 'GUILD', 'PLAYER')),
    CONSTRAINT chk_quest_contracts_objective_type CHECK (objective_type IN ('DELIVERY', 'MINING', 'COORDINATE_REACH', 'KILL')),
    CONSTRAINT chk_quest_contracts_target_positive CHECK (target_amount > 0),
    CONSTRAINT chk_quest_contracts_reward_positive CHECK (reward_coins > 0),
    CONSTRAINT chk_quest_contracts_escrow_bounds CHECK (
        escrowed_coins >= 0
        AND remaining_escrow_coins >= 0
        AND remaining_escrow_coins <= escrowed_coins
    ),
    CONSTRAINT chk_quest_contracts_player_escrow_required CHECK (
        issuer_type IN ('FIXED_NPC', 'FACTORY_AI')
        OR (issuer_uuid IS NOT NULL AND escrowed_coins = reward_coins * max_completions)
    ),
    CONSTRAINT chk_quest_contracts_completion_bounds CHECK (
        max_completions >= 1
        AND completed_count >= 0
        AND completed_count <= max_completions
        AND per_account_limit >= 1
    ),
    CONSTRAINT chk_quest_contracts_status CHECK (status IN ('OPEN', 'COMPLETED', 'CANCELLED', 'EXPIRED'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_quest_contracts_idempotency
    ON quest_contracts (idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_quest_contracts_status_expires
    ON quest_contracts (status, expires_at);

CREATE TABLE IF NOT EXISTS quest_claims (
    claim_id UUID PRIMARY KEY,
    contract_id UUID NOT NULL REFERENCES quest_contracts(contract_id) ON DELETE CASCADE,
    claimer_uuid UUID NOT NULL REFERENCES users(uuid),
    progress_amount BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    payout_coins BIGINT NOT NULL DEFAULT 0,
    claimed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    paid_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_quest_claims_progress_nonneg CHECK (progress_amount >= 0),
    CONSTRAINT chk_quest_claims_payout_nonneg CHECK (payout_coins >= 0),
    CONSTRAINT chk_quest_claims_status CHECK (status IN ('ACTIVE', 'PAID', 'ABANDONED')),
    CONSTRAINT chk_quest_claims_paid_consistency CHECK (
        (status = 'PAID' AND paid_at IS NOT NULL AND payout_coins > 0)
        OR (status <> 'PAID' AND paid_at IS NULL AND payout_coins = 0)
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_quest_claims_active_per_player
    ON quest_claims (contract_id, claimer_uuid)
    WHERE status = 'ACTIVE';

CREATE INDEX IF NOT EXISTS idx_quest_claims_contract_claimer
    ON quest_claims (contract_id, claimer_uuid, status);

-- Seed 3 fixed NPC onboarding quests (10-15 min new-player flow, strict per_account_limit = 1).
INSERT INTO quest_contracts (
    contract_id, contract_key, issuer_type, issuer_uuid, title,
    objective_type, objective_target, target_amount, reward_coins,
    escrowed_coins, remaining_escrow_coins, max_completions, completed_count,
    per_account_limit, status, expires_at
) VALUES
    (
        '00000000-0000-4000-8000-000000000101',
        'onboarding_reach_mothership_hub',
        'FIXED_NPC',
        NULL,
        '[튜토리얼 1] 모선 중앙 허브 도착',
        'COORDINATE_REACH',
        'minecraft:overworld:0:128:0:32',
        1,
        500,
        0,
        0,
        1000000,
        0,
        1,
        'OPEN',
        NULL
    ),
    (
        '00000000-0000-4000-8000-000000000102',
        'onboarding_mine_starter_ore',
        'FIXED_NPC',
        NULL,
        '[튜토리얼 2] 기초 철광석 16개 채굴',
        'MINING',
        'minecraft:iron_ore',
        16,
        1000,
        0,
        0,
        1000000,
        0,
        1,
        'OPEN',
        NULL
    ),
    (
        '00000000-0000-4000-8000-000000000103',
        'onboarding_deliver_first_alloy',
        'FIXED_NPC',
        NULL,
        '[튜토리얼 3] 모선 물류관에게 철괴 8개 납품',
        'DELIVERY',
        'minecraft:iron_ingot',
        8,
        1500,
        0,
        0,
        1000000,
        0,
        1,
        'OPEN',
        NULL
    )
ON CONFLICT (contract_key) DO NOTHING;
