-- Phase 0 initial schema: core user ledger with DB-level non-negative balance guard (INV-CONS-004).
CREATE TABLE IF NOT EXISTS users (
    uuid UUID PRIMARY KEY,
    username VARCHAR(32) NOT NULL,
    balance BIGINT NOT NULL DEFAULT 0,
    first_joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_users_balance_non_negative CHECK (balance >= 0)
);

CREATE INDEX IF NOT EXISTS idx_users_username ON users (username);

