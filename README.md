# Weft

[![CI](https://github.com/Nigam57/weft/actions/workflows/ci.yml/badge.svg)](https://github.com/Nigam57/weft/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)
![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF.svg)
![Platforms](https://img.shields.io/badge/platforms-Android%20%7C%20Desktop%20%7C%20Web%20(experimental)-informational.svg)

**Offline-first, conflict-free sync for Kotlin Multiplatform apps.** Use Room, add a few
annotations, and your app works with no network and syncs across Android and Desktop without you
writing sync code. Weft records every local change as a small operation, ships operations
between devices through a tiny server, and merges concurrent edits deterministically with CRDTs,
so every device ends up with the same data no matter what order the changes arrived in.

![Two clients edit the same card offline, reconnect and converge](docs/assets/demo.gif)

*Rendered from the real UI by an automated test (`DemoScenarioTest`): two devices go offline,
each edits the same card, they reconnect, and both show the same merged board.*

## What you get

| | |
|---|---|
| **Works offline** | Writes are local and instant. They queue while offline and upload when the network returns. |
| **Per-field last-writer-wins** | Strings, numbers, booleans, enums, timestamps. Edits to different fields of one row never conflict. |
| **Counters** | Likes, votes, stock: increments from every device add up instead of overwriting each other. |
| **Sets** | Tags, members: merged per element, and a concurrent add wins over a remove. |
| **Ordered lists** | Drag-to-reorder with fractional indexing; concurrent moves converge. |
| **Collaborative text** | Notes and documents: two people editing different parts of the same text both keep their edits. |
| **Conflicts you can see** | For the few fields where silently losing an edit is costly, keep both values and let the app or the user decide. |
| **Files** | Photos and documents next to your data: stored once per content, uploaded and downloaded in resumable pieces, verified by hash. |
| **Deletes** | Tombstones with a choice of policy: a delete wins, or a later edit brings the row back. |
| **Hybrid Logical Clocks** | Deterministic ordering that tolerates clock skew and rejects far-future timestamps. |
| **Room integration** | Keep your entities and DAOs. Triggers capture changes; merged data is written back to your tables. |
| **Sync engine** | Batching, cursors, idempotent retries, exponential backoff with jitter, live updates over WebSocket. |
| **No history to replay** | A new device, or one that was away for a month, downloads the merged state, not every edit ever made. The server drops old ops. |
| **Reference server** | A small Ktor + SQLite server you can self-host, with a Dockerfile. |
| **Compose UI kit** | A sync status chip, a pending badge and an op-log inspector. |
| **Test kit** | A fake server, a fault-injecting network and a multi-replica harness for your own tests. |

## Quick start

> Weft is not on Maven Central yet. Until it is, build from source and use
> `publishToMavenLocal`, or include the modules in your build. See [docs/PUBLISHING.md](docs/PUBLISHING.md).

```kotlin
// 1. Mark your Room entities.
@Syncable
@Entity(tableName = "cards")
data class Card(
    @PrimaryKey val id: String,                    // use UUIDs, not auto-increment
    val title: String,                             // last writer wins, per field
    val done: Boolean = false,
    @SyncOrder val position: String,               // fractional index: drag to reorder
    @SyncCounter val votes: Long = 0,              // every device's votes add up
    @SyncSet val labels: String = SyncSets.EMPTY,  // per-element merge, add wins
    @SyncText val notes: String = "",              // edits to different parts of the text all survive
    @SyncKeepConflicts val status: String? = null, // shows the newest value, keeps the other for you
)

// 2. List them. Weft's KSP processor generates the actual object, as Room does for databases.
@SyncSchema(entities = [Card::class])
@Suppress("KotlinNoActualForExpect")
expect object AppSchema : WeftSchema

// 3. Start syncing.
val store = RoomSyncStore(database, AppSchema)
val engine = SyncEngine(store, KtorTransport("https://sync.example.com", token))
store.startCapturing(scope)
engine.start(scope)

// 4. Keep using your DAOs. That is all.
dao.rename(cardId, "Works offline")
dao.vote(cardId, 1)                                // UPDATE cards SET votes = votes + :delta

// 5. Show what sync is doing.
val state by engine.collectAsSyncState()
SyncStatusIndicator(state)
```

Files travel next to the data. Store one, keep its reference in any text column, and fetch it
where it is needed:

```kotlin
val blobs = BlobSync(FileBlobStorage(filesDir.resolve("blobs")), KtorBlobTransport(url, token))
val engine = SyncEngine(store, transport, blobs = blobs)   // uploads files before the ops that mention them

val photo = blobs.add(jpegBytes, "image/jpeg")
dao.setPhoto(cardId, photo.toString())
// on another device, when the card is opened:
val bytes = BlobRef.parse(card.photo)?.let { blobs.fetch(it) }
```

Not using Room? `MemoryStore` gives the same sync on every target with a small document API:

```kotlin
val store = MemoryStore()
store.write {
    set(card, "title", "Hello")
    increment(card, "votes", 1)
    add(card, "labels", "urgent")
}
```

## Try the demo

A collaborative task board: lists, cards, drag-to-reorder, labels, assignees, votes, an offline
switch, per-card "pending" markers, and an inspector that shows the op log, HLC timestamps and
each merge decision.

```powershell
.\scripts\demo.ps1            # a server and two Desktop clients (alice and bob)
.\scripts\run-server.ps1      # only the server, on http://localhost:8080
.\scripts\run-android.ps1     # the Android app on an emulator
.\scripts\run-web.ps1         # the browser app on http://localhost:8788 (experimental)
.\scripts\demo.ps1 -Record    # replay the scripted demo and regenerate the GIF above
```

**Conflict playground:** switch on *Work offline* in two clients, edit the same card in each
(rename it, vote, change labels, drag it elsewhere), switch it off, and watch both converge.
Open the inspector to see which op won and why.

| Android | Browser | Inspector |
|---|---|---|
| <img src="docs/assets/android.png" width="220" alt="Android client"> | <img src="docs/assets/web.png" width="360" alt="Browser client"> | <img src="docs/assets/demo-5-inspector.png" width="420" alt="Op-log inspector"> |

On macOS or Linux the same Gradle tasks work without the scripts:
`./gradlew :weft-server:run`, `./gradlew :demo:run --args="alice"`.

## Platforms

| Platform | Status | Storage | Notes |
|---|---|---|---|
| Android | Done | Room 3 (SQLite) | minSdk 24. Background sync through WorkManager. |
| Desktop (JVM) | Done | Room 3 (SQLite) | Developed on Windows; CI runs the tests on Windows and Linux, and on macOS on request. |
| Web (Kotlin/Wasm and JS) | Experimental | in-memory store + `localStorage` | Core, engine, transport and Compose helpers build for `js` and `wasmJs`; the demo runs on `wasmJs`. No Room on web yet. |
| iOS | Planned | (Room 3 supports it) | Shared code is iOS-ready; building it needs a Mac. See the [roadmap](docs/ROADMAP.md). |

## Architecture

```mermaid
flowchart TB
    subgraph App["Your app"]
        UI["Compose UI"]
        DAO["Room DAOs"]
    end
    subgraph Weft["Weft on the device"]
        COMPOSE["weft-compose<br/>status chip, inspector"]
        ROOM["weft-room<br/>triggers, capture, merge-apply"]
        KSP["weft-ksp<br/>@Syncable to schema"]
        ENGINE["weft-engine<br/>SyncEngine, MemoryStore, scheduling"]
        CORE["weft-core<br/>HLC, CRDTs, ops, codec, protocol"]
        TRANSPORT["weft-transport-ktor<br/>HTTP + WebSocket"]
    end
    SERVER["weft-server<br/>Ktor + SQLite: op log and merged state"]
    OTHER["Other devices"]

    UI --> COMPOSE
    UI --> DAO
    DAO -->|"SQLite triggers"| ROOM
    KSP -.->|generates| ROOM
    COMPOSE --> ENGINE
    ROOM --> ENGINE
    ENGINE --> CORE
    ENGINE --> TRANSPORT
    TRANSPORT <-->|"push, pull, live"| SERVER
    SERVER <--> OTHER
```

| Module | Targets | What it is |
|---|---|---|
| `weft-core` | Android, JVM, JS, Wasm | Pure Kotlin: clock, CRDT types, op model, JSON/CBOR codec, protocol. |
| `weft-engine` | Android, JVM, JS, Wasm | The sync engine, the store interface, the in-memory store, scheduling. |
| `weft-room` + `weft-ksp` | Android, JVM | The Room store, the annotations and their processor. |
| `weft-transport-ktor` | Android, JVM, JS, Wasm | Client transport. |
| `weft-compose` | Android, JVM, JS, Wasm | Compose Multiplatform helpers. |
| `weft-server` | JVM | Reference server. |
| `weft-testing` | Android, JVM, JS, Wasm | Fake server, network simulator, virtual clock, harness. |

[docs/HOW_IT_WORKS.md](docs/HOW_IT_WORKS.md) explains CRDTs, the clock, each merge rule, the
protocol and the tradeoffs in plain words.

## Why trust it

Sync bugs hide in rare interleavings, so the test suite generates them:

- **Merge laws.** Property tests check that every CRDT's merge is commutative, associative and
  idempotent, the three laws that make order and duplicates irrelevant.
- **Convergence.** Random workloads on 2 to 5 replicas with partitions, dropped requests, lost
  replies and duplicated pushes; after the network heals every replica must equal the server.
- **Room.** The same random workload through real DAOs and SQLite on several databases.
- **Crashes.** Restarts at arbitrary points during sync: no op lost, none stored twice.
- **Clock skew.** A fast clock within tolerance, and a wildly wrong clock whose ops are refused
  and rolled back.
- **A real server.** Auth, cursor pagination, idempotency, durability across restarts, and two
  engines syncing through a server outage, over real HTTP and WebSockets.
- **A trimmed log.** Random workloads while the server keeps dropping old ops: devices that fall
  behind catch up from a snapshot and keep their unsent edits.
- **Text against a model.** The text type is compared, op by op, with a slow per-character
  definition, including on forged and contradictory input.
- **Interrupted transfers.** File uploads and downloads cut off at every stage, a server restart
  in the middle, and bytes that do not match their hash.
- **The UI itself.** Tests type into the demo's notes box key by key and drag a card to another
  list with touch events.

172 tests; the multiplatform ones run on JVM, Android, JS and Wasm (535 executions).
Every failure prints the seed that reproduces it.

## Benchmarks

Measured on one desktop machine; full tables and method in [docs/BENCHMARKS.md](docs/BENCHMARKS.md).

| | |
|---|---|
| Merging ops in memory | about 2 million ops/s |
| Size of one op (CBOR) | 88 bytes |
| Editing 10 cards in a 20,000-card board | 1 KB uploaded, versus 4.3 MB for full-state sync |
| New device, 100,000 ops of history, in-memory store over HTTP | 0.5 s |
| New device, 100,000 ops of history, Room store | 0.5 s |
| New device, 1,000,000 ops of history (20,000 rows), Room store | 1.1 s |

A new device does not replay history: the server keeps the merged state and sends that. Replaying
the same million ops took two minutes.

## How Weft compares

| | Weft | Firebase Firestore | PowerSync | ElectricSQL | Automerge | Realm | Manual Room sync |
|---|---|---|---|---|---|---|---|
| Offline writes | Yes | Yes (queued) | Yes (upload queue) | Not provided (read path only) | Yes | Local database only | You build it |
| Conflict handling | CRDT merge on the device: per-field LWW, counters, sets, ordered lists, plain text; optionally both values kept | Last write wins per document | Your backend decides (server-authoritative) | None built in | CRDT, with full history | Sync service ended in 2025 | You build it |
| Kotlin Multiplatform | Android, Desktop; web experimental; iOS planned | No official KMP SDK (community wrapper) | Android, JVM, Apple; web is a separate JS SDK | No Kotlin client | JVM and Android through JNI | Community-maintained, no sync | Room: Android, JVM, iOS |
| Local data model | Your Room tables | Documents | SQLite views | Postgres shapes | JSON documents | Objects | Your Room tables |
| Backend | One small server (Ktor + SQLite) | Google Cloud | PowerSync service + your database + your write API | Postgres + Electric | Optional sync server | None | Your own API |
| Self-hostable | Yes | No | Yes | Yes | Yes | n/a | Yes |
| Licence | Apache-2.0 | Proprietary service | Apache-2.0 | Apache-2.0 | MIT | Apache-2.0 | n/a |
| Maturity | New (0.1), not yet used in production | Production | Production | Production | Production | Sync discontinued | Depends on you |

Where the others are the better choice:

- **PowerSync** and **ElectricSQL** if Postgres is your source of truth and your server should
  have the final say on every write. They are production systems with years of use.
- **Firestore** if you want no servers at all and document-level last-write-wins is enough.
- **Automerge** if your data is a document with history and branching, such as a collaborative
  editor. Weft's text type is plain text without formatting.
- **Weft** if you have a Kotlin Multiplatform app on Room, want it to work offline, and want
  concurrent edits merged rather than overwritten, with a backend small enough to read in an
  afternoon.

## Limitations

Read these before adopting it. The reasoning is in [docs/HOW_IT_WORKS.md](docs/HOW_IT_WORKS.md).

- Weft is new (version 0.1) and has not been run in production.
- CRDTs make devices agree; they cannot enforce rules across rows such as uniqueness or
  "never below zero". Enforce those on a server.
- Last-writer-wins keeps one of two concurrent edits to the same field. Mark a column
  `@SyncKeepConflicts` to be handed both instead. For long text use
  `@SyncText`, which merges them. It is plain text only.
- Files are held in memory while they are added or fetched, so they suit photos and documents,
  not video, and the server never deletes a file.
- Deleted rows, removed set elements and deleted text leave small tombstones that are never
  pruned, on devices and on the server.
- One token grants access to one shared data set. No per-user permissions yet.
- Synced tables need a single-column primary key, and schema changes beyond adding nullable
  columns are not handled automatically.
- A device whose clock is more than a minute fast has its writes refused until the clock is fixed.

## Documentation

| | |
|---|---|
| [How it works](docs/HOW_IT_WORKS.md) | CRDTs, HLC, merge rules, protocol, tradeoffs |
| [Benchmarks](docs/BENCHMARKS.md) | Numbers and method |
| [Roadmap](docs/ROADMAP.md) | What is not built yet |
| [Decisions](docs/DECISIONS.md) | Why things are the way they are |
| [Research](docs/RESEARCH.md) | Prior art and what Weft borrowed |
| [Publishing](docs/PUBLISHING.md) | How to release to Maven Central |

## Roadmap

Tombstone pruning, web hardening (IndexedDB or Room on web), iOS, schema migrations, rich text,
streaming and garbage collection for files, access control and end-to-end encryption. Details in
[docs/ROADMAP.md](docs/ROADMAP.md).

## Contributing

Issues and pull requests are welcome. [CONTRIBUTING.md](CONTRIBUTING.md) explains how to build,
what a change needs, and how to report a convergence bug (send the seed). Please follow the
[Code of Conduct](CODE_OF_CONDUCT.md).

## Licence

[Apache License 2.0](LICENSE). The fractional-index algorithm follows the public description in
the CC0-licensed [rocicorp/fractional-indexing](https://github.com/rocicorp/fractional-indexing);
the implementation is original. See [docs/RESEARCH.md](docs/RESEARCH.md) for prior art.
