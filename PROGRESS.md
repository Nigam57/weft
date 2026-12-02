# Weft progress

**Read this first in every session**, then `docs/DECISIONS.md` and `git log -20`. Continue from
"Next step". Never redo finished work. Run `. .\scripts\env.ps1` before any command.

## Current milestone: M6

## Next step

Build `:weft-compose` and `:demo` (collaborative task board): Desktop first, then Android, then web (wasmJs).
Modules are added to `settings.gradle.kts` as they are built, so the tree always compiles.

## Milestones

- [x] **M0** Research, environment inventory, scaffold, version catalog, CI skeleton, empty modules compile
  - [x] Environment inventory (`docs/ENV_INVENTORY.md`), `scripts/env.ps1`, `D:\dev` caches
  - [x] Research phase (`docs/RESEARCH.md`) with go/no-go
  - [x] Gradle scaffold, version catalog, convention plugin (`build-logic`)
  - [ ] CI workflow (written with M7 polish; tracked there)
- [x] **M1** `:weft-core`: HLC, LWW, tombstones, PN-counter, OR-Set, fractional list, serialization, property tests
- [x] **M2** `:weft-testing` harness and the convergence suite on a fake network
- [x] **M3** `:weft-engine`: op-log store interface, delta sync, retry, idempotency, in-memory store
- [x] **M4** `:weft-room` + `:weft-ksp`: annotations, codegen, Room store, persistence tests
- [x] **M5** `:weft-server` + `:weft-transport-ktor`: end-to-end tests against a real local server
- [ ] **M6** `:weft-compose` + `:demo`: Desktop, then Android, then web if feasible
- [ ] **M7** Benchmarks, docs, README, demo script, polish
- [ ] **M8** (stretch) text CRDT, then blob sync

## Known issues

- JVM networking on this PC needs `-Djava.net.preferIPv4Stack=true` (set in `gradle.properties` and `scripts/env.ps1`).
- Use `.\scripts\gw.ps1 <tasks>` to run Gradle: it sources the environment and logs to `D:\dev	mp\gradle-last.log`.

## Test status

`.\scripts\gw.ps1 allTests` is green on JVM, Android host, JS (Node) and Wasm (Node):
`weft-core` 54 tests, `weft-testing` 8, `weft-engine` 17 (per target). `weft-room` 17 tests (JVM only: they need the bundled SQLite driver). `weft-server` 12 tests against a real server on a local port.

Room tests must use `runBlocking`, not `runTest`: virtual time makes Room's connection-pool timeouts fire instantly and hang the test.

## Session log

- 2026-12-02: project started. Inventory done, nothing installed, caches on `D:\dev`.
- 2026-12-02: M0-M3 done. Core CRDTs, engine, in-memory store, test harness. Rejected ops roll back (confirmed vs pending state).
- 2026-12-02: M4 done. Room 3 store with trigger capture and merge-apply; KSP generates `WeftSchema` from `@Syncable` entities.
- 2026-12-02: M5 done. Ktor + SQLite reference server, Ktor client transport (HTTP + WebSocket), e2e tests incl. server restart.
