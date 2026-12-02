# Weft progress

**Read this first in every session**, then `docs/DECISIONS.md` and `git log -20`. Continue from
"Next step". Never redo finished work. Run `. .\scripts\env.ps1` before any command.

## Current milestone: M8 (stretch, partly done: text yes, blobs no)

## Next step

M0 to M7 are complete; see `FINAL_REPORT.md`. Possible next work, in order:

1. Keep CI green (it runs on every push to the private repo `Nigam57/weft`).
2. Roadmap item 1: server-side log compaction and snapshots (it should also prune text tombstones).
3. M8 remainder: blob sync, then multi-value registers.
4. Try the notes field by hand in two Desktop clients (`.\scripts\demo.ps1`); it is only covered by tests.

## Milestones

- [x] **M0** Research, environment inventory, scaffold, version catalog, CI skeleton, empty modules compile
  - [x] Environment inventory (`docs/ENV_INVENTORY.md`), `scripts/env.ps1`, `D:\dev` caches
  - [x] Research phase (`docs/RESEARCH.md`) with go/no-go
  - [x] Gradle scaffold, version catalog, convention plugin (`build-logic`)
  - [x] CI workflow (`.github/workflows/ci.yml`)
- [x] **M1** `:weft-core`: HLC, LWW, tombstones, PN-counter, OR-Set, fractional list, serialization, property tests
- [x] **M2** `:weft-testing` harness and the convergence suite on a fake network
- [x] **M3** `:weft-engine`: op-log store interface, delta sync, retry, idempotency, in-memory store
- [x] **M4** `:weft-room` + `:weft-ksp`: annotations, codegen, Room store, persistence tests
- [x] **M5** `:weft-server` + `:weft-transport-ktor`: end-to-end tests against a real local server
- [x] **M6** `:weft-compose` + `:demo`: Desktop, Android and web (experimental)
- [x] **M7** Benchmarks, docs, README, demo script, publishing setup, polish
- [ ] **M8** (stretch) text CRDT, then blob sync
  - [x] Collaborative text: `TextCrdt`, `WriteScope.editText`, `@SyncText`, notes in the demo
  - [x] Text made fit for long documents: runs, no deleted content, in-place edits
  - [ ] Blob sync
  - [ ] Multi-value register

## Known issues

- JVM networking on this PC needs `-Djava.net.preferIPv4Stack=true` (set in `gradle.properties` and `scripts/env.ps1`).
- Compose Multiplatform is pinned to 1.12.2: 1.13.0 needs Android platform 37.1, which is not installed.
- Library modules compile against API 37 (required by current OkHttp and Compose); platform 37 is installed.
- The Docker image has never been built (the daemon was not running).
- Drag and drop has never been tried by hand; only the move logic is tested.
- The demo's notes text box (typing, cursor handling while remote edits arrive) has not been used by hand.
- Demo databases made before the notes column are wiped on first start (destructive migration).
- macOS is untested. CI covers Windows and Linux.
- Use `.\scripts\gw.ps1 <tasks>` to run Gradle: it sources the environment and logs to `D:\dev\tmp\gradle-last.log`.
- Room tests must use `runBlocking`, not `runTest`: virtual time makes Room's connection-pool timeouts fire instantly and hang the test.

## Test status

All green as of the last commit: 128 tests, 416 executions.
Run `.\scripts\gw.ps1 allTests :weft-ksp:test :weft-server:test :demo:jvmTest`, then `python scripts\test-summary.py`.

| Module | Tests | Targets |
|---|---|---|
| weft-core | 71 | JVM, Android host, JS, Wasm |
| weft-engine | 17 | JVM, Android host, JS, Wasm |
| weft-testing | 8 | JVM, Android host, JS, Wasm |
| weft-room | 19 | JVM (needs the bundled SQLite driver) |
| weft-server | 12 | JVM, against a real server on a local port |
| demo | 1 | JVM, renders the UI off screen |

## Session log

- 2026-12-02: project started. Inventory done, nothing installed, caches on `D:\dev`.
- 2026-12-02: M0-M3 done. Core CRDTs, engine, in-memory store, test harness. Rejected ops roll back (confirmed vs pending state).
- 2026-12-02: M4 done. Room 3 store with trigger capture and merge-apply; KSP generates `WeftSchema` from `@Syncable` entities.
- 2026-12-02: M5 done. Ktor + SQLite reference server, Ktor client transport (HTTP + WebSocket), e2e tests incl. server restart.
- 2026-12-02: M6 done. Compose UI kit; demo verified on Desktop (packaged app), the Android emulator and headless Chrome.
- 2026-12-02: M7 done. Benchmarks, README, docs, CI and release workflows; publishing verified with `publishToMavenLocal`.
- 2026-12-02: M8 part 1 done. Collaborative text (state-based RGA) through core, engine, Room, KSP and the demo; GIF and benchmarks regenerated.
- 2026-12-02: Pushed to the private repo `Nigam57/weft`. First CI run: Windows green, Linux failed only because `gradlew` was not executable (fixed).
- 2026-12-02: Text CRDT reworked for long texts (decisions 50 to 54). Doubles made bit-exact in JSON (decision 55).
