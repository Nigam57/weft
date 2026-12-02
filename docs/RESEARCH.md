# Research

Done on 2026-12-02 with live web searches, before any code was written. Versions come from Maven
Central, Google Maven and official docs on that date. Items marked *unverified* could not be
confirmed from a primary source and should not be quoted as fact.

## 1. Similar projects

### CRDT document libraries

| Project | Licence | Approach | Strengths | Weaknesses | What Weft borrows |
|---|---|---|---|---|---|
| [Automerge](https://github.com/automerge/automerge) | MIT | JSON-like document CRDT with full change history; Rust core with bindings | Rich types, history, transport-agnostic sync | Document-shaped, no SQL querying, history grows; JVM only through a JNI wrapper, not KMP | The idea that the sync protocol is separate from the transport |
| [Yjs](https://github.com/yjs/yjs) / [y-crdt](https://github.com/y-crdt/y-crdt) | MIT | Sequence CRDT (YATA) tuned for collaborative text | Very fast, big editor ecosystem, state-vector diff sync | Editor focus, opaque binary document, no official Kotlin binding found | "Tell me what you have, I send what you lack" delta sync |
| [Loro](https://github.com/loro-dev/loro) | MIT | Rust CRDT with Fugue text, movable tree, version control | Modern algorithms, shallow snapshots | Document model; Kotlin only through FFI | Snapshot plus trimmed history as the compaction model; Fugue if Weft adds text |

### SQLite and Postgres sync engines

| Project | Licence | Approach | Strengths | Weaknesses | What Weft borrows |
|---|---|---|---|---|---|
| [cr-sqlite](https://github.com/vlcn-io/cr-sqlite) | MIT | SQLite extension that turns tables into per-column LWW "CRRs" and exposes a changes virtual table | Closest design to Weft; pure SQL surface | Last feature release January 2024; native extension loading is awkward under Room and KMP | Per-peer version cursor; the sync-bit guard that stops triggers echoing remote changes |
| [PowerSync](https://github.com/powersync-ja/powersync-kotlin) | Apache-2.0 (service too, since 2026-11-03) | Service tails Postgres/MongoDB/MySQL into buckets streamed to client SQLite; writes queue locally and upload through your backend | Production grade; Kotlin SDK for Android, JVM and Apple; self-hostable | Needs the service, a source database and your own write API; the server is authoritative, so there is no client-side merge; web is a separate JS SDK | The upload-queue shape and checkpointed pulls |
| [Electric](https://electric-sql.com/blog/2024/07/17/electric-next) | Apache-2.0 | Read-path sync of Postgres "shapes" over HTTP | Simple, cacheable fan-out | No write path or conflict resolution; no Kotlin client; acquired by Databricks/Neon in August 2026 and changing direction | Offset-based long-poll log protocol |
| [Replicache](https://replicache.dev/) / [Zero](https://zero.rocicorp.dev/docs/open-source) | Zero is Apache-2.0; Replicache's licence is *unverified* | Named mutators replayed on an authoritative server | Server rebase preserves invariants CRDTs cannot | TypeScript only; needs Postgres | Mutation ids for idempotent replay |

### Mobile databases with sync

| Project | Licence | Approach | Strengths | Weaknesses | What Weft borrows |
|---|---|---|---|---|---|
| [WatermelonDB](https://watermelondb.dev/docs/Sync/Backend) | MIT | Reactive SQLite for React Native with pull/push primitives | Simple two-endpoint protocol | JS only; you build the backend and the conflict handling | Changed-column tracking; a protocol small enough to reimplement |
| [Couchbase Lite](https://github.com/couchbase/couchbase-lite-core) | Mixed, including BSL 1.1 | Embedded JSON document database with revision-tree replication | Mature | Licensing; heavy server stack | Pluggable conflict resolvers (as a roadmap idea) |
| [Realm / Atlas Device Sync](https://www.mongodb.com/docs/atlas/device-sdks/deprecation/) | Apache-2.0 (local database) | Object database; sync was a proprietary service | Was easy to adopt | **Sync reached end of life on 2025-09-30**; the Kotlin SDK is community-only | The lesson: a proprietary sync backend is a platform risk |
| [Firestore offline](https://firebase.google.com/docs/firestore/manage-data/enable-offline) | Proprietary service | Local cache with queued writes | Zero ops, realtime listeners | Lock-in, not self-hostable, last write wins per document by arrival order, no official KMP SDK | Pending-write metadata surfaced to the UI |

### Kotlin and KMP landscape

| Project | Licence | Status | Notes |
|---|---|---|---|
| [CharlieTap/synk](https://github.com/CharlieTap/synk) | Apache-2.0 | last push November 2023 | State-based CRDT with HLC; the closest KMP prior art, appears dormant |
| [concordant/c-crdtlib](https://github.com/concordant/c-crdtlib) | MIT | last push September 2022 | KMP CRDT types from Inria; dormant |
| [Arsenoal/syncforge](https://github.com/Arsenoal/syncforge) | Apache-2.0 | active in 2026 | KMP outbox with push/pull and conflict policies; not CRDT-first |
| PowerSync Kotlin SDK | Apache-2.0 | active | Server-authoritative, see above |

**The gap Weft fills.** No maintained, Apache-2.0, KMP-native library was found that combines an
HLC-ordered op log, typed CRDTs (per-field LWW, PN-counter, OR-Set, ordered list), a Room store
and a small self-hostable reference server. Weft does not copy code from any of the above. The
fractional-index algorithm follows the public description in the CC0-licensed
[rocicorp/fractional-indexing](https://github.com/rocicorp/fractional-indexing) and is written from scratch in Kotlin.

## 2. Papers and references

**Hybrid Logical Clocks.** Kulkarni, Demirbas, Madappa, Avva, Leone, 2014
([PDF](https://cse.buffalo.edu/tech-reports/2014-04.pdf)). A timestamp is `(l, c)`: `l` is the
largest physical time seen, `c` a counter that breaks ties. It preserves "happened before implies
smaller timestamp" while staying close to wall time. The paper suggests 48 bits of `l` and 16 of
`c`, which Weft uses.

```
local or send event:  l' = l;  l = max(l', pt);  c = (l == l') ? c + 1 : 0
receive event m:      l' = l;  l = max(l', l.m, pt)
                      c = (l == l' == l.m) ? max(c, c.m) + 1
                        : (l == l')        ? c + 1
                        : (l == l.m)       ? c.m + 1 : 0
```

*Drift.* The paper bounds `l - pt` by the clock-sync error and proposes ignoring out-of-bound
messages. CockroachDB uses a 500 ms maximum offset between servers; Actual Budget, which runs on
user devices, rejects timestamps more than five minutes ahead. Phone clocks are user-settable, and
a single far-future timestamp would otherwise win every last-writer-wins merge forever, so Weft
rejects remote timestamps beyond a configurable bound (default one minute).

**CRDTs.** Shapiro, Preguiça, Baquero, Zawirski, 2011, "Conflict-free Replicated Data Types" and
"A comprehensive study of Convergent and Commutative Replicated Data Types". State-based replicas
converge if merge is a join on a semilattice: commutative, associative and idempotent. Op-based
replicas need causal, exactly-once delivery. *Takeaway:* Weft cannot assume either delivery
guarantee over a flaky mobile network, so every op is a small **state delta** that is merged with
the join.

**Delta-state CRDTs.** Almeida, Shoker, Baquero, 2016 ([arXiv](https://arxiv.org/abs/1603.01529)).
Mutators return small deltas that are themselves lattice states. That gives op-sized messages with
state-based robustness: duplicates and reordering are harmless. This is Weft's core design.

**PN-Counter** (Shapiro et al.). Two grow-only per-replica totals, P and N; value is ΣP − ΣN;
merge is pointwise max. *Takeaway:* an op carries the issuing replica's new totals, not the
increment, so redelivery cannot double count.

**OR-Set.** Bieniusa et al., 2012 ([arXiv](https://arxiv.org/abs/1210.3368)). Each add gets a
unique tag; a remove deletes only the tags it has observed, so a concurrent add wins. The
optimized variant replaces tombstones with a version vector but needs causal delivery. *Takeaway:*
Weft uses the tag form with removed-tag tombstones because it tolerates any delivery order.

**RGA.** Roh, Jeon, Kim, Lee, 2011. Elements are inserted after a reference element; deletes
leave tombstones. The alternative to fractional indexing: no key growth, but it needs a tree
traversal that does not map onto `ORDER BY`. Kept for the stretch text CRDT.

**Fractional indexing.** [Figma, 2017](https://www.figma.com/blog/realtime-editing-of-ordered-sequences/):
positions are arbitrary-precision fractions stored as strings, insert takes the midpoint.
Greenspan's variant (implemented by Rocicorp) adds a variable-length integer head so appends grow
logarithmically. Known pitfalls:
- *Identical keys.* Two replicas inserting between the same neighbours compute the same key.
  Figma's server reassigns one; Weft has no central arbiter, so it adds random jitter to
  generated keys and always sorts by `(key, entity id)` so equal keys still order identically.
- *Growth.* Repeated inserts at one spot add about one character per five or six inserts.
- *Interleaving.* Concurrent runs of inserts interleave, so this is unsuitable for text.

**Anti-entropy.** Dynamo uses Merkle trees per key range; Merkle-CRDTs use a DAG of ops;
[Actual Budget](https://github.com/actualbudget/actual/blob/master/packages/crdt/src/crdt/merkle.ts)
keeps a trie of HLC minutes with XOR-ed hashes. *Takeaway:* a server-assigned cursor is the fast
path for a client/server topology; a Merkle check is a roadmap item for integrity and repair.

**Tombstone garbage collection.** Baquero, Almeida, Shoker, 2017
([arXiv](https://arxiv.org/abs/1710.04469)). An op is causally stable once every replica has it;
only then can tombstones be dropped. With open device membership that needs an expiry policy.
Roadmap, not v1.

## 3. Technology feasibility

| Library | Version | Notes |
|---|---|---|
| Kotlin | 2.4.21 | 2.5.0 artifacts appeared on the research day with no announcement; not used |
| Gradle | 9.8.1 | already on this PC; one minor above Kotlin's documented ceiling (9.7.0), which only means possible deprecation warnings |
| Android Gradle Plugin | 9.5.3 | needs Gradle 9.6+; already in the local cache alongside Kotlin 2.4.21 |
| Android KMP plugin | `com.android.kotlin.multiplatform.library` 9.5.3 | the supported route in AGP 9; `com.android.library` plus KMP is deprecated |
| KSP | 2.3.14 | own version line; per-target configurations only |
| Room | `androidx.room3` 3.0.3 | targets Android, JVM, iOS, macOS, Linux **and js / wasmJs** |
| androidx.sqlite | 2.7.1 | `sqlite-bundled` for Android/JVM/native, `sqlite-web` for browsers |
| SQLDelight | 2.4.1 | web-worker driver exists; docs only cover a non-persistent sql.js worker |
| Compose Multiplatform | 1.13.0 (fallback 1.12.2) | Kotlin/Wasm target is Beta; needs WasmGC browsers and WebGL2 |
| Ktor | 3.6.2 | client engines and WebSockets for js and wasmJs |
| kotlinx.serialization | 1.13.0 | JSON and CBOR |
| kotlinx.coroutines | 1.11.0 | |
| Kotest | 6.2.7 | `kotest-property` is published for js and wasmJs; the Kotest *framework* needs its own Gradle plugin plus KSP outside the JVM |
| kotlinx-benchmark | 0.5.0 | |
| Kover | 0.9.11 | JVM coverage |
| Dokka | 2.3.0 | |
| vanniktech maven-publish | 0.37.0 | Central Portal only since OSSRH was retired |
| Exposed / sqlite-jdbc | 1.6.1 / 3.54.1.0 | reference server |
| WorkManager | 2.12.0 | Android only |

**Room on KMP.** KSP is wired per target (`kspAndroid`, `kspJvm`, …). The database needs
`@ConstructedBy` plus an `expect object … : RoomDatabaseConstructor`. Raw SQL, including
`CREATE TRIGGER`, can run from `RoomDatabase.Callback` and `useWriterConnection`. Room's
invalidation tracker should be refreshed after writes made through a raw connection.

**A second KSP processor feeding Room** is not reliable: whether Room's processor sees entities
generated by another processor in the same compilation is unsettled, with open issues on non-JVM
targets. KSP also still cannot generate into `commonMain`
([google/ksp#567](https://github.com/google/ksp/issues/567)).

**Web.** Room 3 supports browsers, but ships no worker: the app must supply a SQLite-WASM worker
with OPFS, the web driver is limited to one connection, and the support is about five months old.

## 4. Pitfalls to design around

**SQLite triggers**
- `INSERT OR REPLACE` is a delete plus an insert. Delete triggers fire only with
  `recursive_triggers` on, which Room turns on and a plain connection does not. Either way a
  per-field update is lost. Weft documents `@Upsert` / `UPDATE` instead of REPLACE.
- `UPDATE OF col` fires when the column is in the `SET` list, not when it changes. Each trigger
  needs `WHEN OLD.col IS NOT NEW.col`.
- Use `AFTER` triggers only; key change rows by primary key, never by rowid.
- **Echo loops.** Applying remote changes fires the capture triggers. cr-sqlite guards triggers
  with a sync bit; Weft uses a one-row flag table checked in every trigger's `WHEN`.

**WorkManager**
- Periodic work has a 15 minute minimum and inexact timing; expedited work has quotas that depend
  on the standby bucket; nothing runs in Doze outside maintenance windows.
- So: sync on foreground and on write, use one-time work with a network constraint for "sync when
  back online", and treat periodic work as a safety net.

**Windows and Gradle**
- Long paths are enabled on this PC; the project root and caches are short (`D:\Weft`, `D:\dev`).
- The Kotlin Gradle plugin downloads Node.js by default; it is told to use the installed Node 22.
- On this PC the JVM cannot reach some hosts over IPv6, so the build sets
  `java.net.preferIPv4Stack=true`.

## 5. Tools and skills in this environment

Android SDK, emulator and AVDs, JDK 17, Node 22, Chrome, Docker and the GitHub CLI are installed
(see `ENV_INVENTORY.md`). The build needs nothing else. Mermaid diagrams are written by hand as
GitHub renders them natively.

## 6. Go / no-go and plan

**Go.**

| Question | Decision |
|---|---|
| Storage on Android and Desktop | Room 3 (`androidx.room3`) with the bundled SQLite driver. No SQLDelight fallback needed. |
| How KSP is used | `:weft-ksp` reads `@Syncable` entities and generates a **schema description and trigger SQL** per target. It does not generate Room entities or DAOs, so it never feeds Room's processor. Generic runtime code does the merge-apply. |
| Change capture | `AFTER` triggers with per-column `WHEN` guards and a flag table against echo loops. |
| Does web ship | **Yes, as experimental.** `:weft-core`, `:weft-engine`, `:weft-transport-ktor` and `:weft-compose` get `js` and `wasmJs` targets. The demo's web build is `wasmJs` (Compose for Web is Beta). |
| Storage on web | The store is an interface. Web uses the in-memory store with a browser-persistence snapshot, not Room's five-month-old web driver. Room-on-web goes on the roadmap. |
| CRDT design | Delta-state: every op is a lattice delta, merge is the join. One merge implementation in `:weft-core`, used by every store and the server. |
| Sync topology | Client/server with a server-assigned sequence cursor, WebSocket for live fan-out, HTTP for batch and fallback. |
| Property tests | `kotest-property` driven from `kotlin.test`, so the same tests can run on every target without the Kotest framework plugin. |
| Avoid | Chained KSP processors, `kspCommonMainMetadata`, REPLACE on synced tables, optimized OR-Set (needs causal delivery), rebalancing fractional keys. |

Order of work: Desktop and Android first, web last, so web cannot block the core.
