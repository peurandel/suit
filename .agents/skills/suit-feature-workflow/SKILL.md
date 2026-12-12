---
name: suit-feature-workflow
description: >-
  Use this skill when starting a new feature, bug fix, or refactoring task in
  the Suit Minecraft Fabric project to follow the repository's spec-first vibe
  coding workflow and post-task memory updates.
---

# Suit Feature & Fix Workflow

Follow this procedure for any non-trivial feature or bug fix in the Suit repository. Project rules live exclusively in the root `AGENTS.md`.

## Steps

1. **Load current context**:
   - Read `STRUCTURE.md`, `.agent/memory/context.md`, `.agent/plans/roadmap.md`, and `.agent/architecture.md`.
   - If working with Git branches or commits, read `.agent/git/workflow.md` and run `git status -sb` and `git branch --show-current`.
2. **Draft spec & plan before coding**:
   - For new features, create a spec under `.agent/specs/` using `.agent/templates/spec.md`.
   - Create or update an implementation plan using `.agent/templates/plan.md`.
   - Verify whether the change touches `users.balance`, `bazaar_orders`, `bazaar_settlements`, or BUY/SELL Escrow; if yes, activate the `suit-bazaar-audit` skill as well.
3. **Implement within architecture boundaries**:
   - Keep all PostgreSQL / blocking I/O on `SuitCoreRuntime.ioScope` (`Dispatchers.IO`).
   - Keep all Minecraft inventory, player, world, and sgui mutations on the server thread (`server.execute`).
4. **Verify (Definition of Done)**:
   - Run `./gradlew test`, `./gradlew build`, and `git diff --check`.
   - Never report skipped DB integration tests as passed; report them as **미검증** and record follow-up tasks.
5. **Sync `.agent/` memory**:
   - Update `.agent/memory/context.md` and `.agent/plans/roadmap.md`.
   - Archive completed phase details in `.agent/history/phases.md` (and move completed plans to `.agent/history/plans/`).
   - Append an ADR to `.agent/memory/decisions.md` if an architectural decision was made.

