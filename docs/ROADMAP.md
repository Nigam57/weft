# Roadmap

What exists today is in the README. This is what does not exist yet, roughly in priority order.

## Next

### Tombstone pruning
The server keeps merged state, serves snapshots and drops old ops (see `HOW_IT_WORKS.md`), so
neither its database nor a first sync grows with history any more. What still accumulates is
tombstones: deleted rows, removed OR-Set tags, and the numbering of deleted text. Pruning them
safely needs causal stability: proof that every device has seen the delete, with an expiry for
devices that never return (which must then start again from a snapshot and lose unsent edits
that refer to pruned data).

### Web hardening
The browser target works and is marked experimental.
- Replace the whole-snapshot `localStorage` persistence with IndexedDB, or with Room 3's web
  driver (SQLite compiled to WebAssembly on OPFS) once it has matured, so web shares the Room
  schema.
- Run the browser test suites in CI (they run on Node today).
- A production (optimized) web bundle; the demo script serves the development build.

### iOS
All shared code is in `commonMain` and uses only multiplatform dependencies; Room 3, Ktor and
Compose Multiplatform all support iOS. Adding it means declaring `iosArm64` and
`iosSimulatorArm64` in the convention plugin, an `NSURLSession`-backed Ktor engine, a
`BGTaskScheduler` implementation of `SyncScheduler`, and an Xcode demo target. It has not been
done because building and testing for iOS needs a Mac.

### Schema migrations
Adding a nullable column already works. Renames, type changes and splitting a table need a
versioned mapping between column names and field names, so that old and new clients can sync
during a rollout.

## Later

### Collaborative text, the rest of it
Plain collaborative text exists (`@SyncText`) and is compact: runs instead of characters, no
deleted content, edits applied in place. Still missing:
- a Compose text field binding that sends the user's actual inserts and deletes and keeps the
  cursor in place when remote edits arrive, instead of comparing whole texts;
- squashing a burst of keystroke ops into one op before it is uploaded (the op log, not the
  state, is now where typing costs bytes);
- dropping the numbering of long-deleted stretches once every device has seen the delete. This
  needs the server to know what every device has seen, so it belongs with log compaction. After
  the content is gone it saves little;
- formatting (rich text), which needs a separate CRDT for spans;
- a tree-shaped index for texts of millions of characters. Today an edit costs a copy of the
  visible text, which is microseconds at 100,000 characters but not free;
- storing a very long text as rows of its own in Room instead of one value per column.

### Files and images
Content-addressed blobs: an op references a hash; the bytes upload in resumable chunks to a
separate endpoint and download on demand.

### Multi-value registers
An option to keep both sides of a conflict and hand them to the app instead of picking a winner.

### Access control
Per-user tokens and per-collection or per-row rules on the server. Today a token grants access to
one shared data set.

### End-to-end encryption
Encrypt op payloads on the device. The server would order and relay ciphertext, which fits the
design because the server never needs to read values. Field names and timing stay visible.

### Integrity checks
A Merkle summary of each replica's op set, to detect and repair silent divergence.

### Peer-to-peer
Ops already merge in any order, so devices could exchange them directly over a local network.
What is missing is discovery, transport and a cursor per peer.

### Publishing
Maven Central publishing is configured but nothing has been published. See `PUBLISHING.md`.
