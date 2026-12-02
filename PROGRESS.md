# Weft progress

**Read this first in every session**, then `docs/DECISIONS.md` and `git log -20`. Continue from
"Next step". Never redo finished work. Run `. .\scripts\env.ps1` before any command.

## Current milestone: M16 (ship 0.1.0), waiting for the owner

## Next step

Everything that can be done without the owner's accounts is done: version 0.1.0 is tagged and
released on the private repository `Nigam57/weft`, CI is green on Windows, Linux and macOS. What
is left needs the owner (see `FINAL_REPORT.md`, "What only you can do"):

1. Make the repository public.
2. Publish to Maven Central (`docs/PUBLISHING.md`).

After that, the roadmap (`docs/ROADMAP.md`), in this order unless told otherwise: tombstone
pruning, attachments and a conflict screen in the demo, web storage, iOS.

## Plan to ship

| # | Milestone | Done when |
|---|---|---|
| M9 | Log compaction and snapshots: the server keeps merged state, serves it as a snapshot, and trims its op log; a new or long-absent device starts from the snapshot | cold start of 1M ops no longer replays history; tests for bootstrap, resync after trimming, pending ops surviving a resync |
| M10 | Squash bursts of text keystrokes into one op before upload | a typed sentence uploads as one op; convergence tests unchanged |
| M11 | UI tests that type in the notes box and drag cards with real pointer events | the two interactions "never tried by hand" are exercised by tests |
| M12 | Multi-value register: keep both sides of a conflict for the app to resolve | core type, engine and Room support, tests |
| M13 | Blob sync: content-addressed files, resumable upload and download | server endpoints, client API, tests incl. interrupted transfer |
| M14 | Text leftovers: prune numbering of long-deleted text; long text in its own Room table | only if measurements after M9 and M10 still justify them; otherwise recorded as a decision |
| M15 | Docker image built and run; macOS added to CI | image serves a sync; CI green on three systems |
| M16 | Ship: version 0.1.0, changelog, tag, GitHub release, repo public, Maven Central | needs the owner for Sonatype and GPG credentials; everything else prepared |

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
  - [x] Blob sync (M13)
  - [x] Multi-value register (M12)
- [x] **M9** Log compaction and snapshots
- [x] **M10** Squash text keystroke ops
- [x] **M11** UI tests for notes typing and drag and drop
- [x] **M12** Multi-value register
- [x] **M13** Blob sync
- [x] **M14** Text leftovers: measured again and not built (decision 68)
- [x] **M15** Docker image (built and smoke-tested in CI), macOS CI (on request)
- [ ] **M16** Ship 0.1.0
  - [x] Version, changelog, tag, GitHub release (private), release workflow that tolerates missing secrets
  - [x] Consumer project built against the published artifacts
  - [x] Desktop and Android apps re-run against a real server
  - [ ] Repository public (owner)
  - [ ] Maven Central (owner: Sonatype account and GPG key)

## Known issues

- JVM networking on this PC needs `-Djava.net.preferIPv4Stack=true` (set in `gradle.properties` and `scripts/env.ps1`).
- Compose Multiplatform is pinned to 1.12.2: 1.13.0 needs Android platform 37.1, which is not installed.
- Library modules compile against API 37 (required by current OkHttp and Compose); platform 37 is installed.
- The Docker image is built and run only in CI (Linux), not on this PC.
- Typing in the notes box and dragging cards are covered by `BoardUiTest` (Desktop, synthetic input), not by a person or on a phone.
- Demo databases made before the notes column are wiped on first start (destructive migration).
- CI covers Windows and Linux on every push, and macOS when started by hand (`gh workflow run CI -f macos=true`).
- Use `.\scripts\gw.ps1 <tasks>` to run Gradle: it sources the environment and logs to `D:\dev\tmp\gradle-last.log`.
- Room tests must use `runBlocking`, not `runTest`: virtual time makes Room's connection-pool timeouts fire instantly and hang the test.

## Test status

All green as of the last commit: 172 tests, 535 executions.
Run `.\scripts\gw.ps1 allTests :weft-ksp:test :weft-server:test :demo:jvmTest`, then `python scripts\test-summary.py`.

| Module | Tests | Targets |
|---|---|---|
| weft-core | 79 | JVM, Android host, JS, Wasm |
| weft-engine | 21 | JVM, Android host, JS, Wasm (4 of them JVM only) |
| weft-testing | 25 | JVM, Android host, JS, Wasm |
| weft-room | 23 | JVM (needs the bundled SQLite driver) |
| weft-server | 20 | JVM, against a real server on a local port |
| demo | 4 | JVM, renders the UI off screen |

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
- 2026-12-02: M9 done. Server keeps merged state, serves snapshots, trims its log; clients bootstrap and resync from snapshots (decisions 57 to 61).
- 2026-12-02: M10 done. Keystroke ops are squashed in both stores (decision 62).
- 2026-12-02: M11 done. `BoardUiTest` drives typing, a remote edit into an open box, and drag and drop.
- 2026-12-02: M12 done. Multi-value register in core, engine, Room and KSP (decision 63).
- 2026-12-02: M13 done. File sync: content-addressed, resumable, verified (decisions 64 to 67).
- 2026-12-02: Android SDK and emulators moved to D: by the owner; `env.ps1` follows. M14 closed by decision 68.
- 2026-12-02: M15 done (Docker image and macOS verified in CI). Desktop and Android apps re-run against a real server. Version 0.1.0 prepared.
