-- suit-ops V1 (ADR-021): 2-track judicial sanctions, tickets, 6-domain circuit breakers,
-- 3-tier governance event scheduler, and audited system faucet ledger.
-- Invariants:
--   INV-OPS-001: Strict SYSTEM vs CIVIC sanction track separation + atomic Zanzibar exclusion tuples.
--   INV-EVT-001: 3-tier event funding guardrails & deterministic lifecycle state machine.

CREATE TABLE IF NOT EXISTS ops_sanctions (
    sanction_id UUID PRIMARY KEY,
    track VARCHAR(16) NOT NULL,
    sanction_type VARCHAR(32) NOT NULL,
    target_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    issuer_uuid UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    reason VARCHAR(255) NOT NULL,
    evidence_ref VARCHAR(128) NULL,
    zookie_seq BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NULL,
    revoked_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    revoked_reason VARCHAR(255) NULL,
    revoked_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_ops_sanctions_track CHECK (track IN ('SYSTEM', 'CIVIC')),
    CONSTRAINT chk_ops_sanctions_type_track CHECK (
        (track = 'SYSTEM' AND sanction_type IN ('SYSTEM_BAN', 'CHAT_MUTE', 'TRADE_FREEZE')) OR
        (track = 'CIVIC' AND sanction_type IN ('MOTHERSHIP_EXILE', 'CARGO_FREEZE', 'CARGO_QUOTA_REDUCE', 'CARGO_CONFISCATE', 'CIVIC_FINE'))
    ),
    CONSTRAINT chk_ops_sanctions_status CHECK (status IN ('ACTIVE', 'REVOKED', 'EXPIRED')),
    CONSTRAINT chk_ops_sanctions_reason_non_blank CHECK (LENGTH(TRIM(reason)) > 0),
    CONSTRAINT chk_ops_sanctions_expires CHECK (expires_at IS NULL OR expires_at > created_at)
);

CREATE INDEX IF NOT EXISTS idx_ops_sanctions_target_active
    ON ops_sanctions (target_uuid, sanction_type)
    WHERE status = 'ACTIVE';

CREATE INDEX IF NOT EXISTS idx_ops_sanctions_expires
    ON ops_sanctions (expires_at)
    WHERE status = 'ACTIVE' AND expires_at IS NOT NULL;

CREATE TABLE IF NOT EXISTS ops_tickets (
    ticket_id UUID PRIMARY KEY,
    ticket_type VARCHAR(16) NOT NULL,
    reporter_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    target_uuid UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    related_sanction_id UUID NULL REFERENCES ops_sanctions(sanction_id) ON DELETE SET NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    summary VARCHAR(255) NOT NULL,
    evidence_ref VARCHAR(128) NULL,
    assigned_staff_uuid UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    resolution_note VARCHAR(255) NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_ops_tickets_type CHECK (ticket_type IN ('REPORT', 'APPEAL', 'STALE_CLAIM')),
    CONSTRAINT chk_ops_tickets_status CHECK (status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'DISMISSED')),
    CONSTRAINT chk_ops_tickets_summary_non_blank CHECK (LENGTH(TRIM(summary)) > 0)
);

CREATE INDEX IF NOT EXISTS idx_ops_tickets_status_created
    ON ops_tickets (status, created_at DESC);

CREATE TABLE IF NOT EXISTS ops_circuit_breakers (
    gate_key VARCHAR(64) PRIMARY KEY,
    is_tripped BOOLEAN NOT NULL DEFAULT FALSE,
    reason VARCHAR(255) NOT NULL DEFAULT '',
    updated_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO ops_circuit_breakers (gate_key, is_tripped, reason)
VALUES
    ('BAZAAR_TRADING', FALSE, ''),
    ('VESSEL_WARP', FALSE, ''),
    ('ARMORY_COMMIT', FALSE, ''),
    ('QUEST_PUBLISH', FALSE, ''),
    ('STORAGE_WITHDRAW', FALSE, ''),
    ('EVENT_SCHEDULER', FALSE, '')
ON CONFLICT (gate_key) DO NOTHING;

CREATE TABLE IF NOT EXISTS ops_scheduled_events (
    event_id UUID PRIMARY KEY,
    host_tier VARCHAR(16) NOT NULL,
    host_uuid UUID NOT NULL REFERENCES users(uuid),
    funding_source VARCHAR(24) NOT NULL,
    escrowed_coins BIGINT NOT NULL DEFAULT 0,
    refunded_coins BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    title VARCHAR(120) NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    target_zone_id UUID NULL,
    campaign_mode VARCHAR(24) NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_ops_events_host_tier CHECK (host_tier IN ('SYSTEM_ADMIN', 'COUNCIL', 'KEY_FIGURE')),
    CONSTRAINT chk_ops_events_funding CHECK (funding_source IN ('PERSONAL_ESCROW', 'TREASURY_ESCROW', 'SYSTEM_FAUCET')),
    CONSTRAINT chk_ops_events_status CHECK (status IN ('DRAFT', 'SCHEDULED', 'ANNOUNCED', 'ACTIVE', 'SETTLING', 'CONCLUDED', 'CANCELLED')),
    CONSTRAINT chk_ops_events_coins CHECK (escrowed_coins >= 0 AND refunded_coins >= 0 AND refunded_coins <= escrowed_coins),
    CONSTRAINT chk_ops_events_window CHECK (ends_at > starts_at),
    CONSTRAINT chk_ops_events_title_non_blank CHECK (LENGTH(TRIM(title)) > 0)
);

CREATE INDEX IF NOT EXISTS idx_ops_events_status_starts
    ON ops_scheduled_events (status, starts_at);

CREATE TABLE IF NOT EXISTS ops_system_faucet_ledger (
    id BIGSERIAL PRIMARY KEY,
    event_id UUID NULL REFERENCES ops_scheduled_events(event_id) ON DELETE SET NULL,
    actor_uuid UUID NOT NULL REFERENCES users(uuid),
    amount BIGINT NOT NULL,
    reason VARCHAR(255) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_ops_faucet_positive CHECK (amount > 0)
);

CREATE INDEX IF NOT EXISTS idx_ops_faucet_created
    ON ops_system_faucet_ledger (created_at DESC);
