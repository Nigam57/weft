# Changelog

All notable changes are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and versions follow
[Semantic Versioning](https://semver.org/). Until 1.0, minor versions may break API.

## [Unreleased]

First version. Nothing has been published yet.

### Added
- `weft-core`: Hybrid Logical Clock with bounded drift; last-writer-wins register, PN-counter,
  OR-Set (add wins), fractional-index order keys, tombstones with `DeleteWins` and `EditWins`
  policies; delta-state op model; JSON and CBOR codec with a versioned envelope; sync protocol
  model.
- `weft-engine`: `SyncEngine` with batched idempotent push, cursor-paged pull, live channel,
  debounce, exponential backoff with jitter, and connectivity awareness; `MemoryStore` with
  optimistic writes, snapshot persistence and rollback of server-rejected ops; WorkManager and
  coroutine schedulers.
- `weft-room` and `weft-ksp`: `@Syncable`, `@SyncCounter`, `@SyncSet`, `@SyncOrder`,
  `@SyncIgnore`, `@SyncSchema`; `RoomSyncStore` with trigger-based change capture and merge-apply
  into the app's own tables; KSP generation of the schema.
- `weft-transport-ktor`: HTTP and WebSocket transport for Android, Desktop and browsers.
- `weft-server`: Ktor reference server with a SQLite op log, token auth, idempotent push, cursor
  pagination, per-collection endpoints, WebSocket fan-out and a Dockerfile.
- `weft-compose`: `SyncStatusIndicator`, `PendingBadge`, `SyncInspector`, `collectAsSyncState`.
- `weft-testing`: `FakeServer`, fault-injecting `NetworkLink`, `VirtualClock`, `SyncHarness`.
- Collaborative text: `TextCrdt` (a state-based Replicated Growable Array that stores runs,
  drops deleted content and applies in-order edits in place) in `weft-core`,
  `WriteScope.editText`, `insertText` and `deleteText` in `weft-engine`, and `@SyncText` columns
  in `weft-room`. Clients built before this cannot decode the two new op kinds.
- Log compaction: the server keeps the merged state of every entity, serves it as a paged
  snapshot (`GET /v1/snapshot`) and drops ops older than a retention period (thirty days by
  default, `WEFT_LOG_RETENTION_HOURS`). A new replica, or one away for longer than that, starts
  from the snapshot; its unsent edits are kept. `SyncStore.applySnapshot` and
  `Transport.snapshot` are new.
- Files: `BlobRef`, `BlobSync`, `BlobStorage` (`MemoryBlobStorage`, `FileBlobStorage`) and
  `BlobTransport` in `weft-engine`, `KtorBlobTransport`, and blob routes with an on-disk store
  in `weft-server` (`WEFT_BLOBS`, `WEFT_MAX_BLOB_MB`). Uploads and downloads resume and are
  verified by SHA-256. `SyncEngine` uploads files before the ops that mention them.
- Multi-value register: `MvRegister` in `weft-core`, `WriteScope.setKeepingConflicts` and
  `Entity.values` in `weft-engine`, `@SyncKeepConflicts` columns with `RoomSyncStore.conflicts`
  and `resolveConflict` in `weft-room`.
- Text keystrokes that continue each other are joined into one op before upload (`Ops.squash`).
- Doubles are now bit-exact in JSON on every platform (they travel as their IEEE 754 bits);
  extreme values previously could change in the last bit on Wasm.
- Demo task board for Android, Desktop and the browser (experimental), and benchmarks.
