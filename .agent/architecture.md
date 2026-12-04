# Suit Architecture Boundaries

## Source of truth
- PostgreSQL is the source of truth for balances, Bazaar orders, trades, escrow, settlements, and Exosuit ownership/delivery/permadeath records (`suits`, `suit_events`).
- Minecraft inventory and UI state may only be read or changed on the server thread.
- Database and other blocking I/O must run on `Suit.ioScope` (`Dispatchers.IO`).

## Authentication and authorization boundary
- Suit does not authenticate Microsoft or Mojang credentials. It trusts only the UUID supplied by an online-mode Minecraft server after login succeeds.
- Commands derive the actor UUID from `ServerCommandSource.playerOrThrow`; a UUID supplied by a client is never accepted as proof of identity.
- Order ownership and settlement ownership are always checked again in PostgreSQL.
- Deployments using offline mode cannot treat UUID alone as a secure identity boundary.

## Bazaar execution boundary
- An accepted limit order is backed by escrow: BUY orders reserve coins and SELL orders reserve items before becoming active.
- Matching uses only persisted order and escrow data. Maker presence is never required.
- PostgreSQL row locks and conditional updates are the final concurrency boundary. In-process mutexes are an optimization, not a correctness guarantee.
- Every fill creates an immutable trade record. Delivery state is kept separately as a settlement.

## Maker and taker settlement
- The instant buyer/seller (taker) receives the result immediately when possible.
- A limit-order owner (maker) receives fill proceeds through the trade log/settlement inbox, including while offline.
- Coin delivery is completed atomically in PostgreSQL. Item delivery is reserved in PostgreSQL, performed on the server thread, and then acknowledged.
- Failed immediate item delivery falls back to an available settlement; it is never silently dropped.
- A crash after inventory insertion but before database acknowledgement can leave `DELIVERING` with an ambiguous outcome. Such rows are logged/audited for manual resolution and are never automatically reissued.
- Exosuit item delivery (`suits.delivery_status`: `AVAILABLE -> DELIVERING -> DELIVERED` with a single `delivery_token`) follows the identical reservation, `AVAILABLE` fallback, and non-auto-reissue manual audit contract (`ADR-008`).

## Schema management
- Flyway (`<module>/src/main/resources/db/migration/V*__*.sql`) is the authoritative versioned schema migration system (`ADR-007`). `SchemaUtils.create` is not a versioned migration system and is not used for runtime or test schema evolution.
- Destructive or incompatible schema changes require a new versioned Flyway migration and an explicit rollback plan.

## Suit carrier data and dynamic parameter boundary (Phase 2.5+)
- Individual suit data (immutable mint-time spec snapshot, fuel/heat/charges runtime state, cipher lock `encryption_uuid`/`encryption_strength`, and `decryption_progress`) lives inside the `suit` custom-data compound directly on the item (`ItemStack` `CUSTOM_DATA["suit"]`) or active wearing entity.
- The server evaluates suit data **only while an entity/player is actively wearing the suit** and never preloads owned/stored suits into server heap memory.
- PostgreSQL `suit_blueprints` stores reusable blueprint definitions and portable encoded strings for minting; updating or retiring a blueprint never mutates already-minted suits. PostgreSQL `suits`/`suit_events` tracks only purchase, 3-step delivery preservation, and permadeath audit records.
- Live economy, world-atmosphere, safezone, and physics/monitor tunables are persisted in PostgreSQL `system_parameters` (with `parameter_audit_log`) and exposed to the 20 TPS server thread via lock-free immutable snapshots (`AtomicReference`), allowing zero-reload updates without violating `INV-THR-001`.

## Physical armory, combat HUD & deployment boundaries (Phase 3A redesign — ADR-011)
- Core & functional part definitions (`suit_part_definitions`) are PostgreSQL-backed and exposed via lock-free snapshots (`AtomicReference`); code keeps only `behavior_key` execution handlers. Each minted physical core and `SuitPartItem` bakes its own vintage spec into NBT (`INV-SPEC-IMMUTABLE`), and armory shipment persists full snapshots (`baked_spec_json`, `loadout_json`, `armor_snapshot_json`, `sealed`) into PostgreSQL `suits` so delayed `/suit claim` never recomputes specs from live catalogs.
- Regular players access customization only via the world Polymer `ArmoryStationBlock`, which opens a per-player transactional `sgui` workbench session (isolating public-armory concurrency and returning all uncommitted physical cores, parts, and 4-piece armor on close/failure — `INV-PART-CONSERVATION`); `/suit armory` is restricted to OP testing.
- Combat Mode (`Sneak + F`) uses a zero-inventory-mutation server-side virtual hotbar packet overlay (`1=Muzzle, 2..N=Tactical, 9=Unequip/Dock`) so survival items never leave `player.inventory` and cannot vanish or duplicate on crash (`INV-COMBAT-HUD-SAFE`).
- Confirmed pilot death (`ServerPlayer.die` `HEAD`) permanently destroys only the Core (`ACTIVE -> DESTROYED`) while clearing deployed slots first and dropping real 4-piece armor plus `RECOVERABLE` parts exactly once (`INV-DEATH-LOOT-ONCE`).
- World-docked suits (`ARMOR_STAND_DOCK`, Phase 3A-2) persist full `CUSTOM_DATA["suit"]` on the ArmorStand entity across chunk unloads, enforce `INV-CIPHER-KEY` on wear/retrieval, and drop a locked carrier item when broken outside safezones so enemy guilds can capture them for decryption.

## Platform modules, social graph & zone protection boundaries (Phase 3P — ADR-014/015/016 + 2026-12-03 Audit Hardening)
- Gradle modules form a one-way DAG: `core-design` ← `social` ← `zone-protection` ← `combat-ballistics` ← `suit-game`. Lower modules never depend on `suit-game`; integration happens through ports/SPIs (`GuildDisbandGuard`/`GuildDisbandListener`, `ZoneEvictionHandler`, `ShieldBatteryCostProvider`, `ZoneDuelVerifier`).
- Each module owns its Flyway migrations (`<module>/src/main/resources/db/migration`, rollback SQL in `db/rollback`); version numbers are global (`V1` core-design, `V2~V6`·`V8_1`·`V8_4` suit-game, `V7`/`V7_1`/`V8_2` social, `V8`/`V8_3` zone-protection, next `V9` combat-ballistics).
- Global lock order (deadlock-free DAG): `users (FOR NO KEY UPDATE)` → `guilds (canonical FOR UPDATE)` → `zones (parent→child / canonical FOR UPDATE)` → child tables. All 4 balance-debit services (`BazaarService`, `ZoneService`, `SuitService`, `SuitArmoryService`) lock `users` with `FOR NO KEY UPDATE` to avoid PostgreSQL FK `FOR KEY SHARE` deadlocks.
- Startup/shutdown & idempotency boundaries: `PROD` startup completes DB/Flyway/registry/social/zone bootstrap fail-closed in `SERVER_STARTING` (blocking logins until ready and failing closed on error); `SERVER_STOPPING` drains in-flight IO and chained `server.execute` tasks via `managedBlock` task pumping before cancelling `ioScope` and closing PostgreSQL; Bazaar sell paths persist `bazaar_idempotency_keys` (`V8_1`) to prevent ambiguous-error double refunds.
- Hot-path IFF (`SocialIffResolver`) and zone lookups (`ZoneSnapshotCache` chunk index, `ZonePolicyEvaluator`) run on the server thread with zero DB I/O via `AtomicReference` snapshots refreshed with single-flight coalescing (`requestedVersion`/`loadedVersion`) and dirty retry (`INV-SOC-002`, `INV-ZONE-003`). Live shield HP is tracked lock-free in `ZoneShieldCombatEngine` and batch-checkpointed asynchronously to PostgreSQL.
- Shield battery recharge debits `users.balance` under `FOR NO KEY UPDATE` (`INV-CNC-002`) and advances `zone_shield_schedules.shield_epoch` (`V8_3`) so stale async shield checkpoints cannot overwrite paid recharges; `BREACHED` is reachable only via verified duel (`ZoneDuelVerifier`) or `WAR` grace + Shield Timer + shield HP collapse (`INV-ZONE-004`).
- Planned (Stage 3): all ballistic/weapon damage must flow through a single `CombatResolutionPipeline` that consults social IFF and zone policy/shield absorption exactly once (`INV-CMB-001 ~ 005`, see `platform_foundation_plan.md` §5).

## Planned 3-tier independent JAR & expansion boundaries (`Phase 3M+` — `ADR-017 ~ ADR-019`)
> Detailed specs: [modular_jar_architecture_spec.md](specs/modular_jar_architecture_spec.md) · [expansion_systems_spec.md](specs/expansion_systems_spec.md)
- **3-tier Fabric-native independent JARs (`Phase 3M`, `ADR-017`)**: After `Stage 3`, the 5-module JiJ layout evolves into 16 independent Fabric mod JARs (**Core 1** `suit-core` + **Service 10** `social`/`zone`/`combat`/`storage`/`economy`/`vessel-core`/`mothership`/`research`/`news-quest`/`construction` + **Feature 5** `exosuit`/`guild-ships`/`robotics`/`industry`/`planets`) using `suit:module` entrypoints and a Core `CapabilityRegistry` (no custom classloader; full Mixin compatibility; optional `suggests` adapters prevent `NoClassDefFoundError` — planned `INV-MOD-001`).
- **Per-module Flyway history (`ADR-017`)**: Each independent JAR owns `classpath:db/migration/<module>` with an isolated history table `flyway_history_<module>` so any valid subset of optional JARs boots cleanly without global version-gap failures (planned `INV-MOD-002`). Cross-module DB FKs are restricted to hard `depends` targets; soft `suggests` links use logical references. Global lock DAG extends to `users (FOR NO KEY UPDATE) → guilds → vessels/zones → domain roots → child ledgers/deliveries` (planned `INV-MOD-003`).
- **2-tier Storage (`suit-storage`, `ADR-018`)**: DB-backed virtual Cargo/shelves use PostgreSQL `FOR UPDATE` + 3-step `AVAILABLE -> DELIVERING -> DELIVERED` (keeping Bazaar escrow/settlements in their own verified tables while sharing the Cargo lore). Mothership personal Cargo is permanently immune to player raids but allows civic crime sanctions (`WITHDRAW_ONLY` quota shrink, freeze, audited confiscation to treasury/auction); Guild Ship Cargo is lootable under `BREACHED` via the same 3-step lock. Item-component storage (backpacks, worn suit cargo) stays in `CUSTOM_DATA` with strict nesting depth `1` (planned `INV-STR-001 ~ 003`).
- **Mothership Research & Contract Quests (`ADR-018/019`)**: Global season tech unlocks via `ResearchGate` SPI (`suit-research`) enforce EULA-compliant global unlocks, permanent cosmetic-only donor perks, per-node donation pacing caps, and idempotent receipt keys (planned `INV-RES-001`). Player/guild contract quests (`suit-news-quest`) require full upfront PostgreSQL escrow (planned `INV-QST-001`).
- **Construction & Robotics (`ADR-019`)**: Tick-sliced auto-construction and structure teleportation (`suit-construction`) reject combat/siege states, exclude vanilla container payloads, and `Unbind` DB Cargo terminals before relocation (planned `INV-CST-001`). All turrets, Cymaera-style procedural Display-Entity IK spider bots (0-entity virtual ship hangars, wave orbital drops, 3-tier IK LOD), and optional `[suit-exosuit]` House Party Protocol autonomous suits (`INV-CORE-ONCE`/`INV-CIPHER-KEY`/`INV-DEATH-LOOT-ONCE`) MUST route every attack/self-destruct through `CombatResolutionPipeline`, `SocialIffResolver`, and `ZonePolicyEvaluator`/`ZoneShieldCombatEngine` (planned `INV-ROB-001 ~ 003`).

