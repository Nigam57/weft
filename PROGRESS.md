# Weft progress

**Read this first in every session**, then `docs/DECISIONS.md` and `git log -20`. Continue from
"Next step". Never redo finished work. Run `. .\scripts\env.ps1` before any command.

## Current milestone: M0

## Next step

Finish the research phase (`docs/RESEARCH.md`), then scaffold the modules and get an empty build green.

## Milestones

- [ ] **M0** Research, environment inventory, scaffold, version catalog, CI skeleton, empty modules compile
  - [x] Environment inventory (`docs/ENV_INVENTORY.md`), `scripts/env.ps1`, `D:\dev` caches
  - [ ] Research phase (`docs/RESEARCH.md`) with go/no-go
  - [ ] Gradle scaffold, version catalog, all modules compile
  - [ ] CI skeleton
- [ ] **M1** `:weft-core`: HLC, LWW, tombstones, PN-counter, OR-Set, fractional list, serialization, property tests
- [ ] **M2** `:weft-testing` harness and the convergence suite on a fake network
- [ ] **M3** `:weft-engine`: op-log store interface, delta sync, retry, idempotency, in-memory store
- [ ] **M4** `:weft-room` + `:weft-ksp`: annotations, codegen, Room store, persistence tests
- [ ] **M5** `:weft-server` + `:weft-transport-ktor`: end-to-end tests against a real local server
- [ ] **M6** `:weft-compose` + `:demo`: Desktop, then Android, then web if feasible
- [ ] **M7** Benchmarks, docs, README, demo script, polish
- [ ] **M8** (stretch) text CRDT, then blob sync

## Known issues

None yet.

## Session log

- 2026-12-02: project started. Inventory done, nothing installed, caches on `D:\dev`.
