# How Weft works

This page explains the ideas behind Weft in plain words: what a CRDT is, how Weft orders events,
how each data type merges, how devices talk to the server, and what the design gives up.

## The problem

Two people use the same app on different devices. Both are offline. Both edit the same card.
Later both come back online. What should the card look like?

A naive sync keeps whichever copy uploads last and silently throws the other away. Weft instead
treats every edit as a small fact ("the title became X at time T", "device A has added 3 votes")
and defines, for each kind of data, a rule for combining facts. The rules are built so that:

- it does not matter in which **order** facts arrive;
- it does not matter if a fact arrives **twice**;
- it does not matter how facts are **grouped** into messages.

Any two devices that have received the same facts show exactly the same data. That property is
called *strong eventual consistency*, and data types built this way are called CRDTs
(conflict-free replicated data types).

## CRDTs in one paragraph

Give every piece of state a `merge(a, b)` function with three properties: `merge(a, b)` equals
`merge(b, a)` (commutative), `merge(merge(a, b), c)` equals `merge(a, merge(b, c))`
(associative), and `merge(a, a)` equals `a` (idempotent). "Take the maximum" is the simplest
example. With those three laws, a replica can absorb updates in any order, any number of times,
and always land on the same result. Weft's test suite checks these laws for every type with
thousands of random inputs (`LatticeLawsTest`).

## Ops are small pieces of state

Weft's unit of change is the **op**:

```kotlin
Op(id = <timestamp>, collection = "cards", entity = "c1", change = Assign("title", "Ship it"))
```

Many systems treat ops as commands that must be delivered exactly once and in causal order. A
phone on a train cannot promise that. So in Weft an op is a *delta*: a tiny piece of CRDT state.
Applying an op means merging that piece into the entity (`EntityState.apply(op)` is literally
`merge(op.toDelta())`). Because merge is idempotent and commutative, the network may duplicate,
reorder and regroup ops freely. This design is known as a delta-state CRDT.

## Time: the Hybrid Logical Clock

"Last writer wins" needs a definition of "last" that every device agrees on. Wall clocks are not
enough: they drift, and users change them. Weft stamps every op with a Hybrid Logical Clock (HLC),
which has three parts:

| Part | Meaning |
|---|---|
| wall time (48 bits) | milliseconds since 1970, the largest the device has seen |
| counter (16 bits) | breaks ties within one millisecond |
| node id | the device that issued it; breaks ties between devices |

Two rules keep it honest:

1. **When writing**, take `max(own clock, physical time)`; if physical time has not moved, bump
   the counter. So a device's stamps always increase, even if its wall clock stalls or steps back.
2. **When receiving** a stamp from elsewhere, move the own clock up to it. So anything written
   after seeing an edit is ordered after that edit.

Stamps compare by wall time, then counter, then node id. Two different ops never tie, so every
merge has exactly one winner and every device picks the same one. A stamp prints as
`01930a3b4c5d-0001-alice`, which sorts correctly as plain text.

### Clock skew

A device whose clock is ten minutes fast would win every conflict for ten minutes, and one set a
year ahead would win for a year. Weft bounds this:

- The **server** refuses ops stamped more than a tolerance (one minute by default) ahead of its
  own clock. The server is the referee for drift.
- A **client** whose op is refused drops it: the local edit is rolled back to what every other
  device sees, and the refusal is reported (`rejectedCount`), so the device cannot drift away.
- A client never lets a remote stamp drag its own clock beyond the tolerance.

Skew *within* the tolerance is harmless for convergence. It only biases which edit wins.

## The data types

| Type | Used for | Merge rule | Concurrent edits |
|---|---|---|---|
| LWW register | text, numbers, booleans, enums, dates | keep the value with the greater stamp | the later one wins, per field |
| Tombstone | deleting rows | a last-writer-wins "deleted" flag | see below |
| PN-counter | likes, votes, stock | per device, keep the larger running total | all increments count |
| OR-Set | tags, members | union of adds and of removed tags | add wins over remove |
| Multi-value register | a price, a status, a meeting time | union of writes, minus the writes each one replaced | both values are kept until someone resolves them |
| Text | notes, descriptions, documents | union of inserted characters and of removed ones | both edits are kept |
| Ordered list | board order, playlists | a fractional-index key in a LWW register | moves of different items both apply |

### Last-writer-wins register

Each field of each row is its own register. If Alice renames a card and Bob ticks its checkbox,
both edits survive because they touch different fields. Only two edits of the *same field* are in
conflict, and the later stamp wins.

### Delete versus edit

Deleting writes a tombstone; the row's data is kept underneath. Then:

- **`DeleteWins`** (default): the row stays deleted until someone restores it. An edit that races
  with the delete is still merged underneath, so a restore brings back the latest data.
- **`EditWins`**: an edit stamped later than the delete brings the row back.

Either way every device applies the same rule to the same facts and agrees.

### PN-counter

A counter cannot be a register: if two devices each add one to 5, a register ends at 6 and one
vote is lost. Instead, each device keeps two totals that only grow: everything it has added and
everything it has subtracted. The value is the sum of all additions minus the sum of all
subtractions. An op carries the device's **running totals** rather than "+1", and merging takes
the larger total per device. A duplicated op therefore changes nothing, and votes from different
devices add up.

### OR-Set

Every add gets a unique tag (the op's stamp). A remove lists the tags it has *seen* for that
element, and only those are removed. If Bob removes "urgent" while Alice, who has not seen the
remove, adds "urgent" again, Alice's add has a tag Bob never listed. It survives: add wins.
Removed tags are remembered so a late duplicate of an old add cannot resurrect it.

### Multi-value register

Last-writer-wins is simple and silent: of two concurrent writes, one disappears. For most fields
that is right. For some it is not: if two people set a price at the same moment, you may want to
know.

A `@SyncKeepConflicts` column records, with every write, which earlier writes its device could
see. A write made after seeing another replaces it, as usual. Two writes that did not see each
other replace neither, so both survive. The column itself shows the newer one, so code that only
reads the column behaves exactly as before; `RoomSyncStore.conflicts` returns all the values,
for the app to show, combine or put to the user. Writing the column again replaces everything
visible at that moment and ends the conflict on every device.

It is the same mechanism as the set (a write is an add that removes what it saw), so it merges
the same way and costs the same: one remembered tag per write.

### Collaborative text

A register is the wrong tool for a paragraph: if Alice fixes a typo at the start while Bob adds a
sentence at the end, one of them loses everything they typed. A `@SyncText` column is a sequence
CRDT instead (a Replicated Growable Array, in its tree form).

- Every character has a permanent id: the device that typed it and a number. A device numbers
  each character one above the highest number it has seen in that text, so anything typed after
  seeing a character has a higher number than it.
- An insert says "these characters go after character X", not "at position 7", so it still means
  the same thing after other people's edits have shifted everything.
- A delete names the characters it removes. Their numbers are remembered, so an insert anchored
  to a deleted character still has somewhere to go, but their content is dropped at once.
- To read the text, walk the tree of "typed after" links. Where several characters were typed
  after the same one, the one with the higher id comes first. That rule depends only on the set
  of inserts and deletes, so every device that has the same ops shows the same text.

The state is just two growing sets, inserted characters and removed numbers, and merging is their
union. So text merges like every other type: in any order, with duplicates, with no extra
protocol. A run whose anchor has not arrived yet is kept and stays hidden until it does.

Text typed in one go stays together. Two people typing at the same spot get one run after the
other, never letters shuffled together.

Three things keep long texts cheap:

- **Runs.** Characters a device types one after another get consecutive numbers, so they are
  stored as one run: a start number and a string. A paragraph typed straight through costs
  little more than its own bytes however many keystrokes it took, and the state is the same
  whether those keystrokes arrived one by one, out of order or twice.
- **No deleted content.** Of a deleted stretch only a range of numbers remains.
- **Editing in place.** An edit numbered above everything already there (every local keystroke,
  and remote edits arriving in order) is spliced into the visible text directly. Only an edit
  that arrives out of order makes Weft walk the tree again.

Apps do not have to speak in inserts and deletes. A text box or an `UPDATE` only says "the text
is now this", so Weft compares it with the text it has, keeps the common beginning and end, and
records the middle as one delete and one insert. One caveat follows: save as the user types, not
minutes later. The comparison is against the text as it stands on the device at that moment, and
if another device's edit has merged in since the user started, a late save would read that edit
as something the user deleted.

### Ordered lists with fractional indexing

Each item stores a short string key and the list is the items sorted by key. To drop an item
between two neighbours, generate a key between theirs (`"a0"` and `"a1"` give `"a0V"`). A move
writes one field of one row, so two people moving different cards never conflict, and two people
moving the same card settle on the later drop.

Two details matter in practice. Two devices dropping at the same spot would compute the same key,
so Weft appends a few random characters. And lists are always sorted by `(key, id)`, so even
equal keys order the same everywhere.

## How devices sync

```mermaid
sequenceDiagram
    participant A as Device A
    participant S as Server
    participant B as Device B
    Note over A: offline: edits queue locally
    A->>S: POST /v1/ops (pending ops)
    S-->>A: accepted / duplicates / rejected
    S-->>B: WebSocket: new ops after B's cursor
    A->>S: GET /v1/ops?since=cursor
    S-->>A: ops from other devices, next cursor
    Note over B: new, or away for a month
    B->>S: GET /v1/snapshot
    S-->>B: merged state of every row, and a cursor
```

The server keeps a log and gives each accepted op the next **sequence number**. A device
remembers the last number it has applied: its **cursor**.

- **Push** uploads the device's pending ops in batches. An op the server already has is
  acknowledged again and not stored twice, so a retry after a lost reply is always safe.
- **Pull** asks for everything after the cursor, a page at a time.
- **Live**: a WebSocket streams new ops as they are stored.
- **Snapshot** downloads the merged state of every row instead of the ops that led to it.

One round of sync is "push everything, then pull to the end". Both halves can be repeated at any
point, which is why the engine has no recovery logic beyond "try the round again", with
exponential backoff and jitter. While the device reports no network it simply waits.

### The log does not grow for ever

Besides the log, the server keeps the **merged state** of every row, updated in the same
transaction that stores an op. That state is everything the ops add up to, so old ops are
redundant, and the server drops them after a retention period (thirty days by default).

Two kinds of device need more than the log can give: a brand-new one, and one that was away for
longer than the retention. Both get a snapshot of the state, page by page, and then carry on
pulling ops from the snapshot's cursor. A snapshot is merged, not installed: the device keeps
its own unsent edits, and they are pushed as usual. Nothing is lost by being away too long; it is
only a different download.

This works because merging is idempotent. A snapshot may overlap with what the device already
has, pages may be read while new ops arrive, and a device may push an op again after the server
has dropped it from the log. Each of those merges the same information twice, which changes
nothing.

So a first sync costs time in proportion to the amount of data, not to how often it was edited.

### Files

A photo does not belong in an op: ops are replayed, merged and kept, and a megabyte in each would
make all of that slow. So a file ("blob") is stored apart from the data, and the data holds a
small **reference** to it: the SHA-256 of the content, its size and its type, as text in an
ordinary column. The reference syncs like any value. The bytes move separately:

- **Upload** happens at the start of a sync round, before ops are pushed, so a reference never
  reaches another device before the server has the file. It goes in pieces. Before sending, the
  device asks the server how much it already holds and continues from there, so a dropped
  connection costs at most one piece. When everything is there, the server hashes what it
  collected and only then makes the file available.
- **Download** happens when the app asks for a file, not before: a list of a thousand cards does
  not need a thousand attachments. It also goes in pieces, continues after the bytes already on
  the device, and is hashed before it counts.

Naming a file by its hash gives three things for free. The same file is stored and sent once,
however many rows mention it. Every transfer can be verified by the receiver. And a file never
changes, so there is nothing to merge: replacing a picture means adding the new one and writing
its reference, which is an ordinary last-writer-wins write.

### Local state: confirmed and pending

Each store keeps two things per row: the state built from ops the **server has confirmed**, and
the local ops still **pending**. The app sees them merged, so local edits show instantly. When
the server acknowledges an op it moves to confirmed; if it is refused, it is dropped and the row
falls back.

### In a Room database

You keep using your DAOs. Weft adds a few tables and triggers to the same database:

1. `AFTER INSERT/UPDATE/DELETE` triggers note what changed in `weft_changes`, in the same
   transaction as your write, so nothing can be missed.
2. **Capture** turns those notes into stamped ops by comparing them with the stored CRDT state.
   That is how `UPDATE cards SET votes = votes + 1` becomes a counter op.
3. **Apply** merges remote ops and writes the result back into your tables, with the triggers
   switched off for that moment so the changes do not echo back as local edits.

Each step is one SQLite transaction: a crash leaves all of it or none of it.

## Tradeoffs

Weft makes choices that are right for many apps and wrong for some.

- **Convergence, not invariants.** CRDTs guarantee everyone agrees; they cannot guarantee rules
  that span rows, such as "stock never goes below zero" or "names are unique". Enforce those on a
  server, or model them so that they merge (reservations instead of a shared stock number).
- **Last writer wins loses the earlier edit of the same field.** That is right for a checkbox and
  wrong for a paragraph, which is what the text type is for.
- **Text is plain, and its skeleton never shrinks.** There is no formatting. Deleted content is
  dropped, but the numbering of deleted stretches and the op for every keystroke are kept, so a
  field that is edited for years keeps growing slowly. `docs/BENCHMARKS.md` has the numbers.
- **Time decides.** Within the drift tolerance, a device with a fast clock wins ties.
- **Tombstones stay.** The server drops old ops, but deleted rows, removed set elements and the
  numbering of deleted text are remembered for ever, on devices and on the server, because
  dropping them safely needs proof that every device has seen the delete.
- **A server is required.** Devices sync through it, not directly with each other.
- **No per-user permissions yet.** Everyone with a token shares one data set.
- **Schema changes need care.** Adding a nullable column is safe. Renames and type changes are
  not handled automatically.

## Where to look in the code

| Idea | File |
|---|---|
| HLC | `weft-core/.../Hlc.kt`, `HlcClock.kt` |
| CRDT types | `weft-core/.../crdt/` |
| Ops and entity merge | `weft-core/.../Op.kt`, `EntityState.kt` |
| Wire protocol | `weft-core/.../protocol/Protocol.kt` |
| Sync rounds, backoff, live | `weft-engine/.../SyncEngine.kt` |
| Triggers, capture, apply | `weft-room/.../RoomSyncStore.kt` |
| Server | `weft-server/.../WeftServer.kt`, `OpLog.kt` |
| Proof by tests | `LatticeLawsTest`, `ConvergenceSuiteTest`, `RoomSyncStoreTest`, `ServerTest` |
