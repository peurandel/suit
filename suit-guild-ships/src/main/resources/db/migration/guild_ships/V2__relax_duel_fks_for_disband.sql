-- suit-guild-ships V2 (AUD-19, INV-SOC-001, INV-MOD-002):
-- Change historical/proposed guild_ship_duel_contracts FKs on guilds and zones to ON DELETE CASCADE
-- so guild disbandment and zone deletion are not permanently blocked by historical completed/cancelled duels.
-- Active duels and active guild ships are explicitly blocked inside the disband transaction by GuildDisbandGuard.

ALTER TABLE guild_ship_duel_contracts
    DROP CONSTRAINT IF EXISTS guild_ship_duel_contracts_challenger_guild_id_fkey,
    DROP CONSTRAINT IF EXISTS guild_ship_duel_contracts_defender_guild_id_fkey,
    DROP CONSTRAINT IF EXISTS guild_ship_duel_contracts_target_zone_id_fkey;

ALTER TABLE guild_ship_duel_contracts
    ADD CONSTRAINT guild_ship_duel_contracts_challenger_guild_id_fkey
        FOREIGN KEY (challenger_guild_id) REFERENCES guilds(guild_id) ON DELETE CASCADE,
    ADD CONSTRAINT guild_ship_duel_contracts_defender_guild_id_fkey
        FOREIGN KEY (defender_guild_id) REFERENCES guilds(guild_id) ON DELETE CASCADE,
    ADD CONSTRAINT guild_ship_duel_contracts_target_zone_id_fkey
        FOREIGN KEY (target_zone_id) REFERENCES zones(zone_id) ON DELETE CASCADE;
