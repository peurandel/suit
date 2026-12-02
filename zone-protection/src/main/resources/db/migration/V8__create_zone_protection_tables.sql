-- Phase 3P Stage 2 (ADR-014 / ADR-015 / ADR-016):
-- Hierarchical 3D zone protection, guild ship/outpost Shield Timer operational state machine,
-- expiring leases with WITHDRAW_ONLY grace eviction, checkpoint bans, and immutable audit events.

CREATE TABLE IF NOT EXISTS zones (
    zone_id UUID PRIMARY KEY,
    zone_key VARCHAR(64) NOT NULL,
    display_name VARCHAR(64) NOT NULL,
    zone_type VARCHAR(24) NOT NULL,
    subzone_role VARCHAR(24) NULL,
    parent_zone_id UUID NULL REFERENCES zones(zone_id) ON DELETE CASCADE,
    owner_guild_id UUID NULL REFERENCES guilds(guild_id) ON DELETE CASCADE,
    owner_user_uuid UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    dimension_id VARCHAR(128) NOT NULL,
    shape_type VARCHAR(24) NOT NULL,
    min_x INT NULL,
    min_y INT NULL,
    min_z INT NULL,
    max_x INT NULL,
    max_y INT NULL,
    max_z INT NULL,
    center_x DOUBLE PRECISION NULL,
    center_z DOUBLE PRECISION NULL,
    radius DOUBLE PRECISION NULL,
    polygon_points_json TEXT NULL,
    priority INT NOT NULL DEFAULT 10,
    operational_state VARCHAR(24) NOT NULL DEFAULT 'SAFE_HARBOR',
    state_reason VARCHAR(32) NULL,
    state_expires_at TIMESTAMPTZ NULL,
    trespass_policy VARCHAR(24) NOT NULL DEFAULT 'EVICT_TO_POINT',
    trespass_grace_seconds INT NOT NULL DEFAULT 10,
    evict_dimension_id VARCHAR(128) NULL,
    evict_x DOUBLE PRECISION NULL,
    evict_y DOUBLE PRECISION NULL,
    evict_z DOUBLE PRECISION NULL,
    created_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_zones_key_non_blank CHECK (LENGTH(TRIM(zone_key)) >= 2),
    CONSTRAINT chk_zones_name_non_blank CHECK (LENGTH(TRIM(display_name)) >= 2),
    CONSTRAINT chk_zones_type CHECK (zone_type IN (
        'DIMENSION', 'MOTHERSHIP', 'ADMIN_PUBLIC', 'GUILD_SHIP', 'GUILD_OUTPOST', 'GUILD_SUBZONE'
    )),
    CONSTRAINT chk_zones_subzone_role CHECK (
        (zone_type <> 'GUILD_SUBZONE' AND subzone_role IS NULL) OR
        (zone_type = 'GUILD_SUBZONE' AND subzone_role IN ('GENERAL', 'MODULE_BAY', 'VAULT', 'DOCK', 'CABIN'))
    ),
    CONSTRAINT chk_zones_shape CHECK (shape_type IN (
        'DIMENSION', 'AABB_3D', 'CYLINDER_Y', 'POLYGON_2D_WITH_Y'
    )),
    CONSTRAINT chk_zones_state CHECK (operational_state IN (
        'SAFE_HARBOR', 'RESTRICTED', 'SHIELD_ENGAGED', 'DUEL_COMBAT', 'BREACHED'
    )),
    CONSTRAINT chk_zones_state_reason CHECK (
        state_reason IS NULL OR state_reason IN ('MANUAL', 'DUEL', 'WAR_SHIELD_TIMER', 'ADMIN_OVERRIDE')
    ),
    CONSTRAINT chk_zones_trespass_policy CHECK (trespass_policy IN (
        'ALLOW_PASS', 'EVICT_TO_POINT', 'MARK_TRESPASSER'
    )),
    CONSTRAINT chk_zones_trespass_grace CHECK (trespass_grace_seconds >= 0 AND trespass_grace_seconds <= 300),
    CONSTRAINT chk_zones_no_self_parent CHECK (parent_zone_id IS NULL OR parent_zone_id <> zone_id),
    CONSTRAINT chk_zones_guild_owner CHECK (
        zone_type NOT IN ('GUILD_SHIP', 'GUILD_OUTPOST', 'GUILD_SUBZONE') OR owner_guild_id IS NOT NULL
    ),
    CONSTRAINT chk_zones_subzone_parent CHECK (
        zone_type <> 'GUILD_SUBZONE' OR parent_zone_id IS NOT NULL
    ),
    CONSTRAINT chk_zones_aabb_bounds CHECK (
        shape_type <> 'AABB_3D' OR (
            min_x IS NOT NULL AND min_y IS NOT NULL AND min_z IS NOT NULL AND
            max_x IS NOT NULL AND max_y IS NOT NULL AND max_z IS NOT NULL AND
            min_x <= max_x AND min_y <= max_y AND min_z <= max_z
        )
    ),
    CONSTRAINT chk_zones_cylinder_bounds CHECK (
        shape_type <> 'CYLINDER_Y' OR (
            center_x IS NOT NULL AND center_z IS NOT NULL AND radius IS NOT NULL AND
            min_y IS NOT NULL AND max_y IS NOT NULL AND
            radius > 0 AND min_y <= max_y
        )
    ),
    CONSTRAINT chk_zones_polygon_bounds CHECK (
        shape_type <> 'POLYGON_2D_WITH_Y' OR (
            polygon_points_json IS NOT NULL AND
            min_x IS NOT NULL AND min_y IS NOT NULL AND min_z IS NOT NULL AND
            max_x IS NOT NULL AND max_y IS NOT NULL AND max_z IS NOT NULL AND
            min_x <= max_x AND min_y <= max_y AND min_z <= max_z
        )
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_zones_key_lower ON zones (LOWER(zone_key));
CREATE INDEX IF NOT EXISTS idx_zones_dimension ON zones (dimension_id);
CREATE INDEX IF NOT EXISTS idx_zones_parent ON zones (parent_zone_id);
CREATE INDEX IF NOT EXISTS idx_zones_owner_guild ON zones (owner_guild_id);

CREATE TABLE IF NOT EXISTS zone_flags (
    zone_id UUID NOT NULL REFERENCES zones(zone_id) ON DELETE CASCADE,
    flag_name VARCHAR(48) NOT NULL,
    flag_value VARCHAR(16) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (zone_id, flag_name),
    CONSTRAINT chk_zone_flags_value CHECK (flag_value IN ('ALLOW', 'DENY'))
);

CREATE TABLE IF NOT EXISTS zone_acls (
    acl_id UUID PRIMARY KEY,
    zone_id UUID NOT NULL REFERENCES zones(zone_id) ON DELETE CASCADE,
    subject_type VARCHAR(24) NOT NULL,
    subject_id UUID NULL,
    subject_sub_id UUID NULL,
    permissions_mask BIGINT NOT NULL,
    effect VARCHAR(16) NOT NULL DEFAULT 'ALLOW',
    created_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_zone_acls_subject_type CHECK (subject_type IN (
        'PLAYER', 'GUILD', 'GUILD_ROLE', 'PARTY_OF', 'ALLIED_GUILDS', 'EVERYONE'
    )),
    CONSTRAINT chk_zone_acls_subject_ids CHECK (
        (subject_type = 'EVERYONE' AND subject_id IS NULL AND subject_sub_id IS NULL) OR
        (subject_type = 'GUILD_ROLE' AND subject_id IS NOT NULL AND subject_sub_id IS NOT NULL) OR
        (subject_type IN ('PLAYER', 'GUILD', 'PARTY_OF', 'ALLIED_GUILDS') AND subject_id IS NOT NULL AND subject_sub_id IS NULL)
    ),
    CONSTRAINT chk_zone_acls_effect CHECK (effect IN ('ALLOW', 'DENY')),
    CONSTRAINT chk_zone_acls_permissions CHECK (permissions_mask >= 0),
    CONSTRAINT uq_zone_acls_subject_effect UNIQUE NULLS NOT DISTINCT (zone_id, subject_type, subject_id, subject_sub_id, effect)
);

CREATE INDEX IF NOT EXISTS idx_zone_acls_zone ON zone_acls (zone_id);

CREATE TABLE IF NOT EXISTS zone_leases (
    lease_id UUID PRIMARY KEY,
    zone_id UUID NOT NULL REFERENCES zones(zone_id) ON DELETE CASCADE,
    tenant_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    lease_type VARCHAR(24) NOT NULL,
    permissions_mask BIGINT NOT NULL,
    granted_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL,
    grace_ends_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ NULL,
    eviction_dispatched_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_zone_leases_type CHECK (lease_type IN ('BOARDING_PASS', 'CABIN_LEASE', 'DOCK_LEASE')),
    CONSTRAINT chk_zone_leases_permissions CHECK (permissions_mask >= 0),
    CONSTRAINT chk_zone_leases_window CHECK (expires_at > created_at AND grace_ends_at >= expires_at)
);

CREATE INDEX IF NOT EXISTS idx_zone_leases_zone_active
    ON zone_leases (zone_id, grace_ends_at)
    WHERE revoked_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_zone_leases_tenant_active
    ON zone_leases (tenant_uuid, grace_ends_at)
    WHERE revoked_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_zone_leases_eviction_pending
    ON zone_leases (grace_ends_at)
    WHERE revoked_at IS NULL AND eviction_dispatched_at IS NULL;

CREATE TABLE IF NOT EXISTS zone_bans (
    zone_id UUID NOT NULL REFERENCES zones(zone_id) ON DELETE CASCADE,
    banned_user_uuid UUID NOT NULL REFERENCES users(uuid) ON DELETE CASCADE,
    banned_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    reason VARCHAR(160) NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NULL,
    PRIMARY KEY (zone_id, banned_user_uuid),
    CONSTRAINT chk_zone_bans_expires CHECK (expires_at IS NULL OR expires_at > created_at)
);

CREATE INDEX IF NOT EXISTS idx_zone_bans_user ON zone_bans (banned_user_uuid);

CREATE TABLE IF NOT EXISTS zone_shield_schedules (
    zone_id UUID PRIMARY KEY REFERENCES zones(zone_id) ON DELETE CASCADE,
    active_day_mask INT NOT NULL DEFAULT 127,
    active_start_minute_utc INT NOT NULL DEFAULT 720,
    active_duration_minutes INT NOT NULL DEFAULT 120,
    pending_day_mask INT NULL,
    pending_start_minute_utc INT NULL,
    pending_duration_minutes INT NULL,
    pending_effective_at TIMESTAMPTZ NULL,
    war_grace_hours INT NOT NULL DEFAULT 24,
    shield_max_hp BIGINT NOT NULL DEFAULT 10000,
    shield_hp BIGINT NOT NULL DEFAULT 10000,
    shield_reboot_locked_until TIMESTAMPTZ NULL,
    shield_invulnerable BOOLEAN NOT NULL DEFAULT FALSE,
    updated_by UUID NULL REFERENCES users(uuid) ON DELETE SET NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_shield_active_day_mask CHECK (active_day_mask BETWEEN 1 AND 127),
    CONSTRAINT chk_shield_active_start CHECK (active_start_minute_utc BETWEEN 0 AND 1439),
    CONSTRAINT chk_shield_active_duration CHECK (active_duration_minutes BETWEEN 30 AND 360),
    CONSTRAINT chk_shield_war_grace CHECK (war_grace_hours BETWEEN 1 AND 168),
    CONSTRAINT chk_shield_hp_bounds CHECK (shield_max_hp >= 0 AND shield_hp >= 0 AND shield_hp <= shield_max_hp),
    CONSTRAINT chk_shield_pending_tuple CHECK (
        (pending_day_mask IS NULL AND pending_start_minute_utc IS NULL AND pending_duration_minutes IS NULL AND pending_effective_at IS NULL) OR
        (
            pending_day_mask BETWEEN 1 AND 127 AND
            pending_start_minute_utc BETWEEN 0 AND 1439 AND
            pending_duration_minutes BETWEEN 30 AND 360 AND
            pending_effective_at IS NOT NULL
        )
    )
);

CREATE TABLE IF NOT EXISTS zone_audit_events (
    event_id UUID PRIMARY KEY,
    zone_id UUID NULL REFERENCES zones(zone_id) ON DELETE SET NULL,
    event_type VARCHAR(40) NOT NULL,
    actor_uuid UUID NULL,
    target_uuid UUID NULL,
    payload_json TEXT NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_zone_audit_zone_time ON zone_audit_events (zone_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_zone_audit_type_time ON zone_audit_events (event_type, created_at DESC);
