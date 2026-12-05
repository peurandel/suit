-- Rollback for suit-mothership V1.
DROP INDEX IF EXISTS uq_shipyard_orders_idempotency;
DROP TABLE IF EXISTS mothership_shipyard_orders;
DROP TABLE IF EXISTS mothership_council_votes;
DROP TABLE IF EXISTS mothership_council_proposals;
