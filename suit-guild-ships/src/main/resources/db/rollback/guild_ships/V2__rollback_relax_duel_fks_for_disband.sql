-- Rollback for suit-guild-ships V2 (AUD-19, INV-MOD-002):
-- Restore original V1 NO ACTION foreign key constraints on guild_ship_duel_contracts.

ALTER TABLE guild_ship_duel_contracts
    DROP CONSTRAINT IF EXISTS guild_ship_duel_contracts_challenger_guild_id_fkey,
    DROP CONSTRAINT IF EXISTS guild_ship_duel_contracts_defender_guild_id_fkey,
    DROP CONSTRAINT IF EXISTS guild_ship_duel_contracts_target_zone_id_fkey;

ALTER TABLE guild_ship_duel_contracts
    ADD CONSTRAINT guild_ship_duel_contracts_challenger_guild_id_fkey
        FOREIGN KEY (challenger_guild_id) REFERENCES guilds(guild_id),
    ADD CONSTRAINT guild_ship_duel_contracts_defender_guild_id_fkey
        FOREIGN KEY (defender_guild_id) REFERENCES guilds(guild_id),
    ADD CONSTRAINT guild_ship_duel_contracts_target_zone_id_fkey
        FOREIGN KEY (target_zone_id) REFERENCES zones(zone_id);
