---
name: suit-bazaar-audit
description: >-
  Use this skill whenever modifying, reviewing, or testing Bazaar, balance,
  order, trade, escrow, settlement, or inventory delivery logic in the Suit
  project to enforce INV-* invariants and mandatory concurrency testing.
---

# Suit Bazaar & Economy Invariant Workflow

Use this workflow for any change touching economy, Bazaar, inventory delivery, or settlement code. Authoritative project rules remain in `AGENTS.md`.

## Steps

1. **Read authoritative references**:
   - Read `.agent/invariants.md` (all 39 `INV-*` IDs and traceability table).
   - Read `.agent/testing.md` (Mandatory Concurrency Trigger and required scenarios).
   - Read `.agent/audit/2026-09-06-bazaar-rules-vs-code.md` (initial Bazaar audit baseline and `A-01 ~ A-05` resolution history) and `.agent/audit/2026-12-03-full-codebase-audit.md` (5-module 57-item audit baseline and full resolution history).
2. **Map affected invariants**:
   - List every impacted `INV-*` ID in the spec/plan and link each to its implementation function, PostgreSQL lock/SQL boundary, and test name.
3. **Enforce concurrency & recovery rules**:
   - Confirm PostgreSQL row locking (`SELECT ... FOR UPDATE` / `users FOR NO KEY UPDATE` under the global lock DAG) and conditional updates protect the final state transition (do not rely solely on in-process mutexes).
   - Confirm item settlements strictly follow `AVAILABLE -> DELIVERING -> DELIVERED` with no automatic reissue of stale `DELIVERING` rows.
4. **Write and run mandatory concurrency tests**:
   - Name tests starting with the primary invariant ID (e.g., `` `INV-CONS-004 concurrent fills cannot overfill an order` ``).
   - Verify success count, final state, and conserved totals under real concurrent contention.
   - Use only `SUIT_TEST_DB_*` credentials; never fall back to `SUIT_DB_*`.
5. **Update traceability**:
   - Update the status table in `.agent/invariants.md` (`VERIFIED`, `PARTIAL`, `MISSING`) and record verification results in `.agent/memory/context.md`.

