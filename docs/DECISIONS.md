# Decisions

Running log. One line of reasoning per decision. Newest at the bottom.

| # | Date | Decision | Reason |
|---|---|---|---|
| 1 | 2026-12-02 | Reuse the installed Microsoft OpenJDK 17.0.18 on C: instead of unpacking a new JDK under `D:\dev\jdk`. | The inventory rule says to download only what is missing; a compatible JDK exists. `scripts/env.ps1` falls back to `D:\dev\jdk` if it is ever absent. |
| 2 | 2026-12-02 | Use Gradle 9.8.1, copied from the existing wrapper cache on C: into `D:\dev\gradle-home`. | Already on the PC, so the wrapper downloads nothing. |
| 3 | 2026-12-02 | Seed `D:\dev\gradle-ro-cache` from the existing C: dependency cache and set `GRADLE_RO_DEP_CACHE`. | Reuses 1.4 GB of artifacts already on the PC while keeping every new write on D:. |
| 4 | 2026-12-02 | Keep using the existing AVDs through `ANDROID_AVD_HOME`, while `ANDROID_USER_HOME` points at `D:\dev\android-user`. | The emulator and its AVDs must be reused as-is; only new Android user state moves to D:. |
| 5 | 2026-12-02 | Do not install Android `cmdline-tools`. | Platforms 35/36, build-tools and system images are already present; nothing needs `sdkmanager`. |
| 6 | 2026-12-02 | Stack: Kotlin 2.4.21, AGP 9.5.3 with `com.android.kotlin.multiplatform.library`, KSP 2.3.14, Room 3.0.3, Ktor 3.6.2, Compose Multiplatform 1.13.0. | Latest stable set per research; Kotlin 2.4.21 and AGP 9.5.3 were already in the local cache. Kotlin 2.5.0 appeared the same day without an announcement, so it is not used. |
| 7 | 2026-12-02 | Web ships as experimental: `js` and `wasmJs` targets on core, engine, transport and compose. | Every dependency publishes both targets; Compose for Web is Beta. |
| 8 | 2026-12-02 | Every op is a delta-state CRDT fragment and merge is a semilattice join. | Mobile networks give neither causal nor exactly-once delivery; this design needs neither, and one merge function serves clients and server. |
| 9 | 2026-12-02 | Counter ops carry the origin's running totals, not the increment. | Redelivery cannot double count and no dedup table is needed. |
| 10 | 2026-12-02 | OR-Set keeps removed tags as tombstones instead of the optimized version-vector form. | The optimized form needs causal delivery. Tombstone GC is on the roadmap. |
| 11 | 2026-12-02 | Delete is a last-writer-wins flag; default policy `DeleteWins`, optional `EditWins`. | A delete should not be undone by accident, but edits under a tombstone are kept so restore loses nothing. |
| 12 | 2026-12-02 | Fractional index keys follow the Greenspan/Rocicorp scheme, written from scratch, with optional random jitter and an id tie-break. | Logarithmic key growth for appends; jitter plus tie-break handles identical concurrent keys without a central arbiter. |
| 13 | 2026-12-02 | Client/server topology with a server-assigned sequence cursor; pushes over HTTP, live fan-out over WebSocket. | Simplest protocol that is idempotent and resumable; peer-to-peer is not a goal for v1. |
| 14 | 2026-12-02 | Stores keep server-confirmed state apart from pending local ops; a rejected op drops out and the entity reverts. | Found while writing the clock-skew test: otherwise a device with a wrong clock keeps its refused writes and never converges. |
| 15 | 2026-12-02 | A client merges every op the server sends even if its timestamp exceeds the client's drift bound, but does not advance its own clock for it. | The server is the arbiter of drift; skipping an op the server accepted would diverge. |
| 16 | 2026-12-02 | Property tests use `kotest-property` from `kotlin.test` + `runTest`, not the Kotest framework. | Runs unchanged on JVM, Android, JS and Wasm without the Kotest Gradle plugin and KSP. |
| 17 | 2026-12-02 | Maven group `io.github.nigam57`, packages `dev.weft.*`. | The group must be verifiable on Maven Central; a GitHub-based namespace needs no domain. |
| 18 | 2026-12-02 | `MemoryStore` persists a whole-state snapshot after each change. | Simple and atomic; fine for browsers and small data. Large data sets use the Room store. |
| 19 | 2026-12-02 | npm lock files auto-update instead of failing the build. | They change whenever a module gains a web target; the diff is still reviewable. |
| 20 | 2026-12-02 | Room 3 (`androidx.room3`) works with KSP on Android and JVM, so there is no SQLDelight fallback. | Verified by build and tests. |
| 21 | 2026-12-02 | The KSP processor generates a `WeftSchema` (plain data), not Room entities, DAOs or SQL files. Triggers and merge-apply SQL are built at runtime from that schema plus `PRAGMA table_info`. | Avoids chaining into Room's processor, which research flagged as unreliable; hand-written schemas work too. |
| 22 | 2026-12-02 | `@SyncSchema` on an `expect object` generates the `actual`; on any other class it generates `<Name>_WeftSchema`. | KSP cannot generate into `commonMain`; this mirrors Room's own `RoomDatabaseConstructor` pattern. |
| 23 | 2026-12-02 | Local changes are captured by `AFTER` triggers into `weft_changes` and stamped with HLCs in a later `capture` step, which diffs against the stored CRDT state. | SQL triggers cannot issue HLCs; diffing against state makes counters and sets correct even when several edits pile up. |
| 24 | 2026-12-02 | A one-row flag in `weft_meta` disables the triggers while Weft writes merged rows. | Prevents remote changes echoing back as local edits (same idea as cr-sqlite's sync bit). |
| 25 | 2026-12-02 | A remote row is inserted only once all its `NOT NULL` columns without defaults have arrived. | Ops can arrive in any order; inserting early would violate constraints. |
| 26 | 2026-12-02 | Set columns are stored as canonical JSON text (`SyncSets`), counters as plain integers. | Works with ordinary Room columns and DAO queries, no custom types required. |
| 27 | 2026-12-02 | `:weft-room` targets Android and JVM only. | Room 3's web driver is too new; web uses `MemoryStore`. |
| 28 | 2026-12-02 | The server stores its op log with plain `sqlite-jdbc`, not Exposed or SQLDelight. | One table and four statements; an ORM would add a dependency and nothing else. |
| 29 | 2026-12-02 | The server is an op relay: it validates, orders and fans out ops but does not materialize state. | Keeps the server tiny and schema-free. Server-side compaction and snapshots are on the roadmap. |
| 30 | 2026-12-02 | Pushes go over HTTP even when the WebSocket is open; the socket carries server-to-client ops (and accepts pushes for clients that want them). | HTTP pushes have simple request/response retry semantics; the socket only needs to be a feed. |
| 31 | 2026-12-02 | Browser WebSockets authenticate with `?token=` because they cannot set headers. | Standard workaround; documented as a reason to use short-lived tokens behind TLS. |
| 32 | 2026-12-02 | The Docker image packages a host-built distribution. | A Gradle build inside the container would need the Android SDK just to configure the other modules. |
