-- Suit Storage V1 (flyway_history_storage — ADR-017, ADR-018, ADR-020 M3)
-- 2-tier Storage: PostgreSQL SSOT virtual Cargo/shelves + 3-step delivery + Mothership civic sanction audit.
-- Logical reference `zone_id` intentionally has NO DB FK to `zones` (`suit-zone` is an optional suggests dependency).

CREATE TABLE IF NOT EXISTS storage_containers (
    container_uuid UUID PRIMARY KEY,
    container_type VARCHAR(32) NOT NULL CHECK (container_type IN ('MOTHERSHIP_PERSONAL', 'GUILD_CARGO', 'SHELF')),
    owner_type VARCHAR(16) NOT NULL CHECK (owner_type IN ('PLAYER', 'GUILD')),
    owner_id UUID NOT NULL,
    zone_id UUID NULL,
    max_slots INT NOT NULL CHECK (max_slots >= 0 AND max_slots <= 1024),
    access_state VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' CHECK (access_state IN ('ACTIVE', 'WITHDRAW_ONLY', 'FROZEN')),
    freeze_until TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_storage_mothership_owner CHECK (
        container_type <> 'MOTHERSHIP_PERSONAL' OR owner_type = 'PLAYER'
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_storage_mothership_personal_owner
    ON storage_containers (owner_id)
    WHERE container_type = 'MOTHERSHIP_PERSONAL';

CREATE INDEX IF NOT EXISTS idx_storage_containers_owner
    ON storage_containers (owner_type, owner_id);

CREATE INDEX IF NOT EXISTS idx_storage_containers_zone
    ON storage_containers (zone_id)
    WHERE zone_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS storage_entries (
    entry_id UUID PRIMARY KEY,
    container_uuid UUID NOT NULL REFERENCES storage_containers(container_uuid) ON DELETE RESTRICT,
    slot_index INT NOT NULL CHECK (slot_index >= 0 AND slot_index < 1024),
    resource_kind VARCHAR(24) NOT NULL CHECK (resource_kind IN ('ITEM_STACK', 'TYPED_RESOURCE')),
    resource_key VARCHAR(128) NOT NULL,
    payload_bytes BYTEA NOT NULL CHECK (octet_length(payload_bytes) <= 65536),
    quantity INT NOT NULL CHECK (quantity > 0),
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision >= 1),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (container_uuid, slot_index)
);

CREATE INDEX IF NOT EXISTS idx_storage_entries_container
    ON storage_entries (container_uuid, slot_index);

CREATE TABLE IF NOT EXISTS storage_deposit_idempotency (
    idempotency_key UUID PRIMARY KEY,
    container_uuid UUID NOT NULL REFERENCES storage_containers(container_uuid) ON DELETE RESTRICT,
    entry_id UUID NOT NULL,
    quantity INT NOT NULL CHECK (quantity > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS storage_deliveries (
    delivery_id UUID PRIMARY KEY,
    entry_id UUID NULL REFERENCES storage_entries(entry_id) ON DELETE SET NULL,
    container_uuid UUID NOT NULL REFERENCES storage_containers(container_uuid) ON DELETE RESTRICT,
    actor_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE RESTRICT,
    resource_kind VARCHAR(24) NOT NULL CHECK (resource_kind IN ('ITEM_STACK', 'TYPED_RESOURCE')),
    resource_key VARCHAR(128) NOT NULL,
    payload_bytes BYTEA NOT NULL CHECK (octet_length(payload_bytes) <= 65536),
    initial_quantity INT NOT NULL CHECK (initial_quantity > 0),
    quantity INT NOT NULL CHECK (quantity > 0 AND quantity <= initial_quantity),
    status VARCHAR(16) NOT NULL CHECK (status IN ('AVAILABLE', 'DELIVERING', 'DELIVERED')),
    delivery_token UUID NULL,
    parent_delivery_id UUID NULL REFERENCES storage_deliveries(delivery_id) ON DELETE SET NULL,
    idempotency_key UUID NULL UNIQUE,
    reserved_at TIMESTAMPTZ NULL,
    delivered_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_storage_delivery_token_state CHECK (
        (status = 'DELIVERING' AND delivery_token IS NOT NULL AND reserved_at IS NOT NULL) OR
        (status = 'AVAILABLE' AND delivery_token IS NULL) OR
        (status = 'DELIVERED' AND delivery_token IS NULL AND delivered_at IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_storage_deliveries_actor_status
    ON storage_deliveries (actor_uuid, status, created_at);

CREATE INDEX IF NOT EXISTS idx_storage_deliveries_stale
    ON storage_deliveries (reserved_at)
    WHERE status = 'DELIVERING';

CREATE TABLE IF NOT EXISTS storage_sanction_audit (
    sanction_id UUID PRIMARY KEY,
    container_uuid UUID NOT NULL REFERENCES storage_containers(container_uuid) ON DELETE RESTRICT,
    target_uuid UUID NOT NULL,
    actor_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE RESTRICT,
    action_type VARCHAR(24) NOT NULL CHECK (action_type IN ('QUOTA_CHANGE', 'FREEZE', 'UNFREEZE', 'CONFISCATE')),
    reason VARCHAR(256) NOT NULL,
    destination_ref VARCHAR(128) NULL,
    details_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_storage_confiscate_dest CHECK (
        action_type <> 'CONFISCATE' OR (destination_ref IS NOT NULL AND length(trim(destination_ref)) > 0)
    )
);

CREATE INDEX IF NOT EXISTS idx_storage_sanction_container
    ON storage_sanction_audit (container_uuid, created_at DESC);
