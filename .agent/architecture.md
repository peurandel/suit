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
- Flyway (`src/main/resources/db/migration/V*__*.sql`) is the authoritative versioned schema migration system (`ADR-007`). `SchemaUtils.create` is not a versioned migration system and is not used for runtime or test schema evolution.
- Destructive or incompatible schema changes require a new versioned Flyway migration and an explicit rollback plan.

