# Suit Architecture Boundaries

## Source of truth
- PostgreSQL is the source of truth for balances, Bazaar orders, trades, escrow, settlements, and Exosuit ownership/delivery/permadeath records (`suits`, `suit_events`, `suit_cores`, `armory_deliveries`).
- Minecraft inventory and UI state may only be read or changed on the server thread (`INV-THR-002`).
- Database and other blocking I/O must run on `SuitCoreRuntime.ioScope` (`Dispatchers.IO`, `INV-THR-001`).

## Authentication and authorization boundary
- Suit does not authenticate Microsoft or Mojang credentials. It trusts only the UUID supplied by an online-mode Minecraft server after login succeeds.
- Commands derive the actor UUID from `ServerCommandSource.playerOrThrow`; a UUID supplied by a client is never accepted as proof of identity (`INV-IDN-001`).
- Order ownership and settlement ownership are always checked again in PostgreSQL (`INV-CNC-004`).
- Deployments using offline mode cannot treat UUID alone as a secure identity boundary.

## Bazaar execution boundary (`:suit-economy`)
- An accepted limit order is backed by escrow: BUY orders reserve coins and SELL orders reserve items before becoming active.
- Matching uses only persisted order and escrow data. Maker presence is never required (`INV-IDN-002 ~ 004`).
- PostgreSQL row locks and conditional updates are the final concurrency boundary. In-process mutexes are an optimization, not a correctness guarantee.
- Every fill creates an immutable trade record. Delivery state is kept separately as a settlement.
- `:suit-economy` has zero compile-time or runtime dependency on `:suit-exosuit`, `:suit-social`, or `:suit-zone`.

## Maker and taker settlement
- The instant buyer/seller (taker) receives the result immediately when possible.
- A limit-order owner (maker) receives fill proceeds through the trade log/settlement inbox, including while offline.
- Coin delivery is completed atomically in PostgreSQL. Item delivery is reserved in PostgreSQL, performed on the server thread, and then acknowledged.
- Failed immediate item delivery falls back to an available settlement; it is never silently dropped (`INV-INST-004`).
- A crash after inventory insertion but before database acknowledgement can leave `DELIVERING` with an ambiguous outcome. Such rows are logged/audited via `StaleDeliveryAuditor` SPI (`StaleDeliveryMonitor`) for manual resolution and are never automatically reissued (`INV-CNC-005`).
- Exosuit item delivery (`suits.delivery_status` and `armory_deliveries.delivery_status`: `AVAILABLE -> DELIVERING -> DELIVERED` with a single `delivery_token`) follows the identical reservation, `AVAILABLE` fallback, and non-auto-reissue manual audit contract (`ADR-008`, `ADR-013`).

## Schema management & per-module Flyway (`ADR-007`, `ADR-017`, `INV-MOD-002`)
- Each DB-owning Fabric JAR module owns its versioned Flyway migrations under `<module>/src/main/resources/db/migration/<domain>/V*__*.sql`, its explicit rollback SQL under `db/rollback/<domain>/`, and its isolated history table `flyway_history_<domain>` (**12 domains · 24 migrations + 24 rollbacks**):
  - `suit-core`: `flyway_history_core` (`V1`: `users`, `system_parameters`, `parameter_audit_log`)
  - `suit-social`: `flyway_history_social` (`V1~V3`: friends, blocks, guilds, diplomacy, mercenaries, invitations)
  - `suit-zone`: `flyway_history_zone` (`V1~V2`: zones, flags, ACLs, leases, shield schedules + `shield_epoch` + `zone.shield.coin_per_hp`)
  - `suit-combat`: `flyway_history_combat` (`V1`: SF weapon/ammo/attachment definitions)
  - `suit-economy`: `flyway_history_economy` (`V1~V2`: bazaar items, orders, escrow ledger, trades, settlements, idempotency keys, partial indexes)
  - `suit-storage`: `flyway_history_storage` (`V1~V3`: storage containers, entries, deliveries, sanction audits; `V2` drops `storage_deliveries.entry_id` FK to eliminate `40P01` deadlock; `V3` scopes `storage_deposit_idempotency` PK by `(actor_uuid, idempotency_key)`)
  - `suit-vessel-core`: `flyway_history_vessel` (`V1`: vessels, residual warp waves)
  - `suit-mothership`: `flyway_history_mothership` (`V1~V2`: council proposals/votes, shipyard orders; `V2` scopes idempotency key per `(buyer_uuid, idempotency_key)`)
  - `suit-research`: `flyway_history_research` (`V1`: research nodes, contributions, cosmetic entitlements)
  - `suit-news-quest`: `flyway_history_news_quest` (`V1~V2`: escrowed quest contracts, claims, 3 onboarding NPC tutorials; `V2` scopes contract idempotency key by `(issuer_uuid, idempotency_key)`)
  - `suit-exosuit`: `flyway_history_exosuit` (`V1~V4`: suits, events, blueprints, part definitions, cores, armory deliveries, docked stands & V4 utilities)
  - `suit-guild-ships`: `flyway_history_guild_ships` (`V1~V2`: guild ship registry, duel contracts; `V2` relaxes FKs for safe guild disband / zone delete)
- `SchemaUtils.create` is never used for runtime or test schema evolution.
- Existing pre-`Phase 3M` databases with a legacy single `flyway_schema_history` (`V1..V8_4`) are transparently upgraded by `LegacyFlywayMigrationBridge` (idempotent per-module baseline preserving 100% of live data; fails closed if legacy `8.4` is not applied).
- Cross-module DB FKs are restricted to hard `depends` targets; soft `suggests` links use logical references without DB FKs.

## 3-tier independent Fabric JAR boundaries (`Phase 3M` / `M4` — `ADR-017 ~ ADR-020`, `INV-MOD-001 ~ 003`)
- Production distribution consists of **12 standalone Fabric Mod JARs** assembled into `build/distributions/modules/` (verified by root `verifyModuleJars` and `:suit-core:verifyCoreJarInJar`):
  - **Core (1 JAR)**: `:suit-core` (JiJ bundles 12 shared runtime JARs: Exposed, PostgreSQL JDBC, Flyway, Jackson, HikariCP, Polymer, sgui; provides 7 Core APIs + `ResearchGate` SPI + SRE hooks; owns `CoreCombatTagMixin`).
  - **Service (9 JARs)**: `:suit-social`, `:suit-zone` (**20** `Zone*Mixin` + enforcement + `/zone`), `:suit-combat` (`combat V1` + `CombatBallisticIframeMixin`), `:suit-economy` (Bazaar + `ColdStartMarketMaker` + `/bazaar` + `sgui`), `:suit-storage` (`storage V1~V3`), `:suit-vessel-core` (`vessel V1`), `:suit-mothership` (`mothership V1~V2`), `:suit-research` (`research V1`), `:suit-news-quest` (`news_quest V1~V2`).
  - **Feature (2 JARs)**: `:suit-exosuit` (**5** Exosuit Mixins + Armory + Phase 3A-2 nanoparticles/docks/utilities + `/suit`), `:suit-guild-ships` (`guild_ships V1~V2` + `GuildShipDuelVerifier` + `GuildDisbandGuard`).
  - **Test-Only (non-distributed)**: `:suit-integration-tests` (cross-module concurrency/lock-DAG + Headless Server GameTest auditing all **27 Mixins**).
- **Zero split packages & optional isolation (`INV-MOD-001`)**: Every JAR owns disjoint Java/Kotlin packages and its own Mixin JSON. Modules discover via Fabric `suit:module` entrypoint (and `ServiceLoader` fallback for JUnit), sort deterministically via Kahn topological sort (`SuitModuleRegistry`), and communicate across optional boundaries via `CapabilityRegistry` (`ZoneSuitEnforcementHook`, `StaleDeliveryAuditor`, `SuitPermissionApi`, `SuitOwnershipApi`, `ResearchGate`, `MothershipHubService`) and `SuitEventBus`.
- **Global lock order (deadlock-free DAG, `INV-MOD-003`, `INV-CNC-002`)**: `users (FOR NO KEY UPDATE)` → `guilds (canonical FOR UPDATE)` → `zones (parent→child / canonical FOR UPDATE)` → child tables. All balance-debit services lock `users` with `FOR NO KEY UPDATE` to avoid PostgreSQL FK `FOR KEY SHARE` deadlocks.
- **Startup/shutdown & fail-closed boundaries (`INV-MOD-003`, `C-01`, `C-02`)**: `PROD` startup completes DB/per-module Flyway/topological preloads fail-closed in `SERVER_STARTING` (blocking logins until ready and aborting DB handle publication if any fail-closed module — `suit-core`, `suit-social`, `suit-zone`, `suit-combat`, `suit-research`, `suit-guild-ships` — fails preload); `SERVER_STOPPING` runs `onServerStoppingBeforeDrain`, drains in-flight IO and chained `server.execute` tasks via `managedBlock` task pumping, cancels `ioScope`, runs `onServerStoppingAfterDrain`, and closes PostgreSQL.

## Suit carrier, armory & cipher boundaries (`:suit-exosuit` — `ADR-010`, `ADR-011`, `ADR-013`)
- Individual suit data (immutable mint-time spec snapshot, fuel/heat/charges runtime state, `authorized_wearer_uuid`, cipher lock `encryption_uuid`/`encryption_strength`, `decryption_progress`, and nanoparticle state `INV-NANO-001`) lives inside `CUSTOM_DATA["suit"]` on the item (`ExosuitCarrierItem`). The server evaluates suit data only while worn (`INV-SPEC-IMMUTABLE`) via `SuitWornStateRegistry` + `SuitFlightController`.
- Core & functional part definitions (`suit_part_definitions`) are PostgreSQL-backed via lock-free snapshots (`AtomicReference`); `ArmoryStationBlock` opens a per-player transactional `sgui` workbench (`WorkbenchEscrow` state machine + `ArmoryCommitCoordinator`) committing atomically with `armory_deliveries` (`INV-CORE-ONCE`, `INV-PART-CONSERVATION`).
- Combat Mode (`Sneak + F`) uses a zero-inventory-mutation virtual hotbar packet overlay (`INV-COMBAT-HUD-SAFE`). Confirmed pilot death (`ServerPlayer.die` `HEAD`) destroys only the Core (`ACTIVE -> DESTROYED`) and drops 4-piece armor + `RECOVERABLE` parts once with deterministic idempotent fallback (`INV-DEATH-LOOT-ONCE`).

## Social graph & zone protection boundaries (`:suit-social`, `:suit-zone` — `ADR-014 ~ ADR-016`)
- Hot-path IFF (`SocialIffResolver`) and zone lookups (`ZoneSnapshotCache` chunk index + nested `bansByZone`, `ZonePolicyEvaluator`) run on the server thread with zero DB I/O via `AtomicReference` snapshots refreshed with single-flight coalescing (`requestedVersion`/`loadedVersion`) and independent per-module dirty retry (`INV-SOC-002`, `INV-ZONE-003`).
- Shield battery recharge debits `users.balance` under `FOR NO KEY UPDATE` (`INV-CNC-002`) and advances `zone_shield_schedules.shield_epoch` (`zone V2`) with live-epoch verification so stale async shield checkpoints cannot overwrite paid recharges; `BREACHED` is reachable only via verified duel (`GuildShipDuelVerifier`) or `WAR` grace + Shield Timer + shield HP collapse (`INV-ZONE-004`).

## Implemented M3/M4 & Planned Phase 4 expansion boundaries (`ADR-017 ~ ADR-020`)
> Detailed specs: [modular_jar_architecture_spec.md](specs/modular_jar_architecture_spec.md) · [expansion_systems_spec.md](specs/expansion_systems_spec.md)
- **Implemented (`M3` / `M4` / `M5-1~2`)**: `:suit-combat` (`INV-CMB-001 ~ 005`), `:suit-storage` (`INV-STR-001 ~ 003`), `:suit-research` (`INV-RES-001`), `:suit-vessel-core` (`INV-VSL-001`), `:suit-mothership` (`INV-MSH-001`), `:suit-guild-ships` (`INV-ZONE-004`), `:suit-news-quest` (`INV-QST-001`), `ColdStartMarketMaker` (`INV-MM-001`), Phase 3A-2 nanoparticles/docks/utilities (`INV-NANO-001`).
- **Planned (`Phase 4` — Post-Launch)**: `:suit-industry`, `:suit-construction` (`INV-CST-001`), `:suit-robotics` (`INV-ROB-001 ~ 003`), `:suit-planets`, Hermes LLM Factory AI.
