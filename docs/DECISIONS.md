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
