-- Rollback for suit-core V1 (users, system_parameters, parameter_audit_log).
-- Must only be executed after all dependent module schemas have been rolled back.
DROP TABLE IF EXISTS parameter_audit_log;
DROP TABLE IF EXISTS system_parameters;
DROP TABLE IF EXISTS users;
