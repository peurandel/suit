-- Explicit rollback plan for V8__create_zone_protection_tables.sql (ADR-007).
DROP TABLE IF EXISTS zone_audit_events;
DROP TABLE IF EXISTS zone_shield_schedules;
DROP TABLE IF EXISTS zone_bans;
DROP TABLE IF EXISTS zone_leases;
DROP TABLE IF EXISTS zone_acls;
DROP TABLE IF EXISTS zone_flags;
DROP TABLE IF EXISTS zones;
