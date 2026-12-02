-- Explicit Rollback Plan for V4__create_blueprints_and_system_parameters.sql
-- Execute manually only when rolling back Phase 2.5 schema changes before dropping Flyway V4 history.

ALTER TABLE suits
    DROP CONSTRAINT IF EXISTS chk_suits_blueprint_revision_positive;

ALTER TABLE suits
    DROP COLUMN IF EXISTS blueprint_revision;

DROP TABLE IF EXISTS parameter_audit_log;
DROP TABLE IF EXISTS system_parameters;
DROP TABLE IF EXISTS suit_blueprints;
