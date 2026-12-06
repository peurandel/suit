-- Rollback for suit-ops V1 (ADR-021).

DROP TABLE IF EXISTS ops_system_faucet_ledger;
DROP TABLE IF EXISTS ops_scheduled_events;
DROP TABLE IF EXISTS ops_circuit_breakers;
DROP TABLE IF EXISTS ops_tickets;
DROP TABLE IF EXISTS ops_sanctions;
