-- suit-mothership V1: Mothership Council (1-person-1-vote) and Shipyard vessel commissioning orders.

CREATE TABLE IF NOT EXISTS mothership_council_proposals (
    proposal_id UUID PRIMARY KEY,
    title VARCHAR(128) NOT NULL,
    description TEXT NOT NULL,
    proposer_uuid UUID NOT NULL REFERENCES users(uuid),
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    quorum_votes INTEGER NOT NULL DEFAULT 1,
    yes_votes INTEGER NOT NULL DEFAULT 0,
    no_votes INTEGER NOT NULL DEFAULT 0,
    closes_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    finalized_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_council_proposals_status_valid CHECK (status IN ('OPEN', 'PASSED', 'REJECTED', 'EXPIRED')),
    CONSTRAINT chk_council_proposals_quorum_positive CHECK (quorum_votes >= 1),
    CONSTRAINT chk_council_proposals_votes_nonneg CHECK (yes_votes >= 0 AND no_votes >= 0)
);

CREATE TABLE IF NOT EXISTS mothership_council_votes (
    proposal_id UUID NOT NULL REFERENCES mothership_council_proposals(proposal_id) ON DELETE CASCADE,
    voter_uuid UUID NOT NULL REFERENCES users(uuid),
    vote_choice VARCHAR(8) NOT NULL,
    voted_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (proposal_id, voter_uuid),
    CONSTRAINT chk_council_votes_choice_valid CHECK (vote_choice IN ('YES', 'NO'))
);

CREATE TABLE IF NOT EXISTS mothership_shipyard_orders (
    order_id UUID PRIMARY KEY,
    buyer_uuid UUID NOT NULL REFERENCES users(uuid),
    owner_type VARCHAR(16) NOT NULL,
    owner_id UUID NOT NULL,
    vessel_class VARCHAR(32) NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    hull_tier INTEGER NOT NULL DEFAULT 1,
    cost_coins BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'COMPLETED',
    vessel_uuid UUID NOT NULL REFERENCES vessels(vessel_uuid),
    idempotency_key UUID NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_shipyard_orders_owner_type CHECK (owner_type IN ('GUILD', 'PLAYER')),
    CONSTRAINT chk_shipyard_orders_class CHECK (vessel_class IN ('GUILD_SHIP', 'PERSONAL_CRAFT')),
    CONSTRAINT chk_shipyard_orders_hull_tier CHECK (hull_tier BETWEEN 1 AND 10),
    CONSTRAINT chk_shipyard_orders_cost_positive CHECK (cost_coins > 0),
    CONSTRAINT chk_shipyard_orders_status CHECK (status IN ('ORDERED', 'COMPLETED', 'CANCELLED'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_shipyard_orders_idempotency
    ON mothership_shipyard_orders (idempotency_key)
    WHERE idempotency_key IS NOT NULL;
