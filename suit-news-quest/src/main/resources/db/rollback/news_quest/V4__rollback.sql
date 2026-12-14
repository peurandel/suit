-- Rollback for suit-news-quest V4 (ADR-028).

DROP INDEX IF EXISTS idx_quest_delivery_refunds_stale;
DROP INDEX IF EXISTS idx_quest_delivery_refunds_owner_status;
DROP TABLE IF EXISTS quest_delivery_refunds;
