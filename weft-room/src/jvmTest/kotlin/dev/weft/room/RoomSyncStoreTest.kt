package dev.weft.room

import dev.weft.core.Change
import dev.weft.core.DeletePolicy
import dev.weft.core.EntityKey
import dev.weft.core.Hlc
import dev.weft.core.NodeId
import dev.weft.core.Ops
import dev.weft.core.Value
import dev.weft.core.crdt.FractionalIndex
import dev.weft.engine.MemoryStore
import dev.weft.engine.OpStatus
import dev.weft.engine.SyncEngine
import dev.weft.engine.TransportException
import dev.weft.testing.FakeServer
import dev.weft.testing.FakeTransport
import dev.weft.testing.NetworkLink
import dev.weft.testing.SyncHarness
import dev.weft.testing.VirtualClock
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * These tests use real time (`runBlocking`), not `runTest`: Room's connection pool uses timeouts
 * internally, and a virtual clock would make them fire at once.
 */
class RoomSyncStoreTest {
    private val schema = TestDatabase_WeftSchema
    private val opened = ArrayList<TestDatabase>()
    private val databases = HashMap<RoomSyncStore, TestDatabase>()

    @AfterTest
    fun closeDatabases() {
        opened.forEach { runCatching { it.close() } }
    }

    private fun open(path: String? = null): TestDatabase = openTestDatabase(path).also { opened += it }

    private fun harness(replicas: Int, seed: Long = 0, skew: List<Long> = emptyList()): SyncHarness<RoomSyncStore> = SyncHarness.create(
        replicas, seed, skew,
        snapshot = { it.snapshot() },
        storeFactory = { node, clock ->
            val db = open()
            RoomSyncStore(db, schema, clock, newNode = { node }).also { databases[it] = db }
        },
    )

    private val RoomSyncStore.db: TestDatabase get() = databases.getValue(this)
    private val RoomSyncStore.cards: CardDao get() = db.cards()

    // --- KSP output -------------------------------------------------------------------------

    @Test
    fun generatedSchemaDescribesTheAnnotatedEntities() {
        val cards = schema.tables.single { it.table == "cards" }
        assertEquals("id", cards.primaryKey)
        assertEquals("cards", cards.collection)
        assertEquals(
            listOf("title" to ColumnKind.Field, "done" to ColumnKind.Field, "list_id" to ColumnKind.Field, "position" to ColumnKind.Field,
                "votes" to ColumnKind.Counter, "labels" to ColumnKind.Set, "estimate" to ColumnKind.Field, "notes" to ColumnKind.Text, "status" to ColumnKind.Conflict),
            cards.columns.map { it.name to it.kind },
            "@SyncIgnore and @Ignore properties are left out, @ColumnInfo names are used",
        )
        val notes = schema.tables.single { it.table == "Note" }
        assertEquals("notes-v1", notes.collection)
        assertEquals(DeletePolicy.EditWins, notes.deletePolicy)
    }

    // --- Capturing DAO writes ---------------------------------------------------------------

    @Test
    fun daoWritesBecomeOps(): Unit = runBlocking {
        val db = open()
        val store = RoomSyncStore(db, schema, VirtualClock(), newNode = { NodeId("phone") })
        val cards = db.cards()
        val key = EntityKey("cards", "c1")

        cards.insert(Card("c1", "Write tests", votes = 2, labels = SyncSets.encode(listOf("qa"))))
        assertEquals(5, store.capture(), "title, done, position, votes, labels; null columns produce nothing")
        assertEquals(NodeId("phone"), store.node())

        cards.rename("c1", "Write more tests")
        assertEquals(1, store.capture())
        assertEquals(Change.Assign("title", Value.Text("Write more tests")), store.pending(100).last().change)

        cards.setDone("c1", false) // sets done to its current value and title to itself
        assertEquals(0, store.capture(), "an UPDATE that changes nothing produces no op")

        cards.vote("c1", 3); cards.vote("c1", -1)
        assertEquals(2, store.capture())
        assertEquals(4L, store.entity(key)?.counter("votes"))
        assertEquals(Change.CounterTotals("votes", 5, 1), store.pending(100).last().change)

        cards.setLabels("c1", SyncSets.encode(listOf("urgent", "backend")))
        assertEquals(3, store.capture(), "two adds and one remove")
        assertEquals(setOf("urgent", "backend"), store.entity(key)!!.set("labels").map { (it as Value.Text).value }.toSet())

        cards.setExpanded("c1", true)
        assertEquals(0, store.capture(), "a @SyncIgnore column is local only")

        cards.delete("c1")
        assertEquals(1, store.capture())
        assertEquals(Change.Delete, store.pending(100).last().change)
        assertTrue(store.entity(key)!!.isDeleted())

        assertEquals(12, store.pendingCount.first())
        assertEquals(setOf(key), store.pendingEntities.first())
        assertTrue(store.recentOps.first().all { it.status == OpStatus.Pending })
        val ids = store.pending(100).map { it.id }
        assertEquals(ids.sorted(), ids, "pending ops come back in the order they were made")
    }

    @Test
    fun changingASyncedPrimaryKeyIsRefused(): Unit = runBlocking {
        val db = open()
        RoomSyncStore(db, schema).initialize()
        db.cards().insert(Card("c1", "t"))
        val error = assertFailsWith<Exception> { db.cards().changeId("c1", "c2") }
        assertTrue(error.message.orEmpty().contains("primary key of a synced row"), error.message)
    }

    @Test
    fun rowsThatExistedBeforeWeftWasAddedAreSyncedOnFirstUse(): Unit = runBlocking {
        val db = open()
        db.cards().insert(Card("old-1", "Created before sync existed", votes = 7))
        db.notes().insert(Note(42, "legacy note"))
        val store = RoomSyncStore(db, schema, VirtualClock())
        assertTrue(store.capture() > 0)
        val state = assertNotNull(store.entity(EntityKey("cards", "old-1")))
        assertEquals(Value.Text("Created before sync existed"), state.field("title"))
        assertEquals(7L, state.counter("votes"))
        assertNotNull(store.entity(EntityKey("notes-v1", "42")))
        // A second store over the same database does not capture them again.
        assertEquals(0, RoomSyncStore(db, schema, VirtualClock()).capture())
    }

    @Test
    fun aSchemaThatDoesNotMatchTheDatabaseFailsWithAUsefulMessage(): Unit = runBlocking {
        val db = open()
        val missing = assertFailsWith<IllegalStateException> {
            RoomSyncStore(db, WeftSchema(SyncTable("nope", "id", emptyList()))).initialize()
        }
        assertTrue(missing.message!!.contains("does not exist"))
        val wrongKey = assertFailsWith<IllegalStateException> {
            RoomSyncStore(db, WeftSchema(SyncTable("cards", "title", emptyList()))).initialize()
        }
        assertTrue(wrongKey.message!!.contains("single primary key"))
        val unsynced = assertFailsWith<IllegalStateException> {
            RoomSyncStore(db, WeftSchema(SyncTable("cards", "id", listOf(SyncColumn("done"))))).initialize()
        }
        assertTrue(unsynced.message!!.contains("must be nullable or have a default"), unsynced.message)
        assertFailsWith<IllegalArgumentException> { SyncTable("cards; DROP TABLE cards", "id", emptyList()) }
    }

    // --- Applying remote ops ----------------------------------------------------------------

    @Test
    fun aRowWrittenThroughOneDatabaseAppearsInTheOtherThroughItsDao(): Unit = runBlocking {
        val harness = harness(2)
        val (a, b) = harness.replicas.map { it.store }
        a.cards.insert(Card("c1", "Ship v1", done = true, listId = "todo", position = "a5", votes = 3, labels = SyncSets.encode(listOf("x", "y")), estimate = 2.5))
        harness.settle()
        harness.assertConverged()
        assertEquals(a.cards.get("c1"), b.cards.get("c1"))
        assertEquals(Card("c1", "Ship v1", true, "todo", "a5", 3, """["x","y"]""", 2.5), b.cards.get("c1"))
        assertEquals(0, b.pendingCount.first(), "applying remote ops must not be captured as local edits")

        b.cards.rename("c1", "Ship v1.1"); b.cards.vote("c1", 2); b.cards.setLabels("c1", SyncSets.encode(listOf("y", "z")))
        harness.settle()
        assertEquals(Card("c1", "Ship v1.1", true, "todo", "a5", 5, """["y","z"]""", 2.5), a.cards.get("c1"))

        a.cards.delete("c1")
        harness.settle()
        harness.assertConverged()
        assertNull(b.cards.get("c1"))
        assertEquals(0, a.pendingCount.first() + b.pendingCount.first())
    }

    @Test
    fun roomFlowsEmitWhenRemoteChangesArrive(): Unit = runBlocking {
        val harness = harness(2)
        val (a, b) = harness.replicas.map { it.store }
        b.initialize()
        assertEquals(emptyList(), b.cards.observeAll().first())
        a.cards.insert(Card("c1", "Seen through a Flow"))
        harness.settle()
        val seen = withTimeout(10_000) { b.cards.observeAll().first { it.isNotEmpty() } }
        assertEquals("Seen through a Flow", seen.single().title)
    }

    @Test
    fun twoClientsEditTheSameCardOfflineThenReconnect(): Unit = runBlocking {
        val harness = harness(2)
        val (phone, laptop) = harness.replicas
        phone.store.cards.insert(Card("c1", "Plan launch"))
        harness.settle()
        harness.replicas.forEach { it.link.partitioned = true }
        harness.clock.advance(1_000)
        phone.store.cards.rename("c1", "Plan launch (phone)"); phone.store.cards.vote("c1", 2)
        phone.store.cards.setLabels("c1", SyncSets.encode(listOf("urgent")))
        harness.clock.advance(1_000)
        laptop.store.cards.rename("c1", "Plan launch (laptop)"); laptop.store.cards.setDone("c1", true); laptop.store.cards.vote("c1", 3)
        laptop.store.cards.setLabels("c1", SyncSets.encode(listOf("q3")))

        harness.healAndSettle()
        harness.assertConverged()
        val expected = Card("c1", "Plan launch (laptop)", done = true, votes = 5, labels = """["q3","urgent"]""")
        assertEquals(expected, phone.store.cards.get("c1"))
        assertEquals(expected, laptop.store.cards.get("c1"))
    }

    @Test
    fun aTextColumnRecordsOnlyWhatChanged(): Unit = runBlocking {
        val db = open()
        val store = RoomSyncStore(db, schema, VirtualClock(), newNode = { NodeId("phone") })
        val cards = db.cards()
        cards.insert(Card("c1", "Release", notes = "Ship on Friday"))
        store.capture()
        val insert = store.pending(100).last()
        assertEquals(Change.TextInsert("notes", 0, null, "Ship on Friday"), insert.change)

        cards.setNotes("c1", "Ship on Monday")
        assertEquals(2, store.capture(), "one remove and one insert")
        val (remove, add) = store.pending(100).takeLast(2).map { it.change }
        assertEquals(3, (remove as Change.TextRemove).spans.sumOf { it.length })
        assertEquals("Mon", (add as Change.TextInsert).text)

        cards.setNotes("c1", "Ship on Monday")
        assertEquals(0, store.capture())
        assertEquals("Ship on Monday", store.entity(EntityKey("cards", "c1"))!!.text("notes"))
    }

    @Test
    fun typingIntoATextColumnQueuesOneOpNotOnePerKeystroke(): Unit = runBlocking {
        val harness = harness(2)
        val (phone, laptop) = harness.replicas
        phone.store.cards.insert(Card("c1", "Release"))
        harness.settle()
        val sentence = "Typed one key at a time."
        for (i in 1..sentence.length) {
            phone.store.cards.setNotes("c1", sentence.take(i))
            assertEquals(1, phone.store.capture())
        }
        assertEquals(1, phone.store.pendingCount.first())
        assertEquals(Change.TextInsert("notes", 0, null, sentence), phone.store.pending(10).single().change)
        // That op has now been handed out for upload, so the next keystroke must not alter it.
        phone.store.cards.setNotes("c1", "$sentence!")
        phone.store.capture()
        assertEquals(listOf(sentence, "!"), phone.store.pending(10).map { (it.change as Change.TextInsert).text })

        harness.settle()
        harness.assertConverged()
        assertEquals("$sentence!", laptop.store.cards.get("c1")?.notes)
    }

    @Test
    fun aKeepConflictsColumnShowsTheNewestValueAndRemembersTheOther(): Unit = runBlocking {
        val harness = harness(2)
        val (phone, laptop) = harness.replicas
        phone.store.cards.insert(Card("c1", "Release", status = "open"))
        harness.settle()
        assertEquals(listOf(Value.Text("open")), laptop.store.conflicts("cards", "c1", "status"))

        harness.replicas.forEach { it.link.partitioned = true }
        harness.clock.advance(1_000)
        phone.store.cards.setStatus("c1", "blocked")
        harness.clock.advance(1_000)
        laptop.store.cards.setStatus("c1", "done")
        harness.healAndSettle()
        harness.assertConverged()

        // The column reads like last-writer-wins, but the other value was not thrown away.
        assertEquals("done", phone.store.cards.get("c1")?.status)
        assertEquals("done", laptop.store.cards.get("c1")?.status)
        for (replica in harness.replicas) {
            assertEquals(listOf(Value.Text("done"), Value.Text("blocked")), replica.store.conflicts("cards", "c1", "status"))
        }

        // Writing the column again, here with the value that had lost, resolves it everywhere.
        phone.store.cards.setStatus("c1", "blocked")
        harness.settle()
        harness.assertConverged()
        assertEquals("blocked", laptop.store.cards.get("c1")?.status)
        assertEquals(listOf(Value.Text("blocked")), laptop.store.conflicts("cards", "c1", "status"))

        // Choosing the value the column already shows cannot be said with an UPDATE; there is a call for it.
        harness.replicas.forEach { it.link.partitioned = true }
        phone.store.cards.setStatus("c1", "red"); harness.clock.advance(1_000); laptop.store.cards.setStatus("c1", "green")
        harness.healAndSettle()
        assertEquals(listOf(Value.Text("green"), Value.Text("red")), phone.store.conflicts("cards", "c1", "status"))
        phone.store.cards.setStatus("c1", "green")
        assertEquals(0, phone.store.capture(), "an UPDATE to the same value is not a write")
        phone.store.resolveConflict("cards", "c1", "status", Value.Text("green"))
        harness.settle()
        harness.assertConverged()
        assertEquals(listOf(Value.Text("green")), laptop.store.conflicts("cards", "c1", "status"))
        assertEquals("green", laptop.store.cards.get("c1")?.status)
        phone.store.resolveConflict("cards", "c1", "status", Value.Text("green"))
        assertEquals(0, phone.store.pendingCount.first(), "nothing to resolve, nothing written")

        // A write made after seeing the previous one simply replaces it: no conflict.
        laptop.store.cards.setStatus("c1", "shipped")
        harness.settle()
        assertEquals(listOf(Value.Text("shipped")), phone.store.conflicts("cards", "c1", "status"))
        assertEquals(emptyList(), phone.store.conflicts("cards", "missing", "status"))
    }

    @Test
    fun twoClientsEditDifferentPartsOfTheSameNotesOffline(): Unit = runBlocking {
        val harness = harness(2)
        val (phone, laptop) = harness.replicas
        phone.store.cards.insert(Card("c1", "Release", notes = "Ship the release on Friday"))
        harness.settle()
        assertEquals("Ship the release on Friday", laptop.store.cards.get("c1")?.notes)

        harness.replicas.forEach { it.link.partitioned = true }
        harness.clock.advance(1_000)
        phone.store.cards.setNotes("c1", "Ship the beta release on Friday")
        harness.clock.advance(1_000)
        laptop.store.cards.setNotes("c1", "Ship the release on Monday, not before")

        harness.healAndSettle()
        harness.assertConverged()
        assertEquals("Ship the beta release on Monday, not before", phone.store.cards.get("c1")?.notes)
        assertEquals("Ship the beta release on Monday, not before", laptop.store.cards.get("c1")?.notes)
    }

    @Test
    fun aNewDatabaseIsFilledFromTheServersSnapshotAfterTheLogWasTrimmed(): Unit = runBlocking {
        val harness = harness(2)
        val (writer, late) = harness.replicas
        late.link.partitioned = true
        writer.store.cards.insert(Card("c1", "First", votes = 2, labels = SyncSets.encode(listOf("x")), notes = "Some notes"))
        writer.store.cards.insert(Card("c2", "Second"))
        writer.store.cards.insert(Card("c3", "Deleted later"))
        repeat(20) { writer.store.cards.rename("c1", "First v$it"); writer.store.cards.vote("c1", 1) }
        writer.store.cards.delete("c3")
        harness.settle()
        harness.server.trim()

        late.link.partitioned = false
        harness.settle()
        harness.assertConverged()
        assertEquals(writer.store.cards.all(), late.store.cards.all())
        assertEquals(Card("c1", "First v19", votes = 22, labels = """["x"]""", notes = "Some notes"), late.store.cards.get("c1"))
        assertNull(late.store.cards.get("c3"), "a deleted row arrives as a tombstone, not as a row")
        assertEquals(0, late.store.capture(), "rows written from a snapshot are not mistaken for local edits")
    }

    @Test
    fun localRowEditsSurviveAResyncFromTheSnapshot(): Unit = runBlocking {
        val harness = harness(2)
        val (stayed, away) = harness.replicas
        stayed.store.cards.insert(Card("c1", "Plan", notes = "Agenda."))
        harness.settle()
        away.link.partitioned = true
        away.store.cards.vote("c1", 3)
        away.store.cards.setNotes("c1", "Agenda. Bring snacks.")
        away.store.cards.insert(Card("c2", "Made offline"))
        repeat(10) { stayed.store.cards.rename("c1", "Plan v$it") }
        stayed.store.cards.setNotes("c1", "Monday: Agenda.")
        harness.settle()
        harness.server.trim()

        away.link.partitioned = false
        harness.settle()
        harness.assertConverged()
        val expected = Card("c1", "Plan v9", votes = 3, notes = "Monday: Agenda. Bring snacks.")
        assertEquals(expected, stayed.store.cards.get("c1"))
        assertEquals(expected, away.store.cards.get("c1"))
        assertEquals("Made offline", stayed.store.cards.get("c2")?.title)
    }

    @Test
    fun aRowIsHeldBackUntilEveryMandatoryColumnHasArrived(): Unit = runBlocking {
        val db = open()
        val store = RoomSyncStore(db, schema, VirtualClock(1_000))
        val key = EntityKey("cards", "c9")
        val remote = NodeId("other")
        store.applyRemote(listOf(Ops.assign(Hlc(900, 0, remote), key, "done", Value.Int64(1))), 1)
        store.applyRemote(listOf(Ops.increment(Hlc(901, 0, remote), key, "votes", 4, null)), 2)
        assertNull(db.cards().get("c9"), "title and position are NOT NULL and have not arrived")
        store.applyRemote(listOf(Ops.assign(Hlc(902, 0, remote), key, "title", Value.Text("late title"))), 3)
        assertNull(db.cards().get("c9"))
        store.applyRemote(listOf(Ops.assign(Hlc(903, 0, remote), key, "position", Value.Text("a1"))), 4)
        assertEquals(Card("c9", "late title", done = true, position = "a1", votes = 4), db.cards().get("c9"))
        assertEquals(4L, store.cursor())
        assertEquals(0, store.pendingCount.first())
        // Replaying old pages changes nothing and cannot move the cursor back.
        store.applyRemote(listOf(Ops.assign(Hlc(902, 0, remote), key, "title", Value.Text("late title"))), 3)
        assertEquals(4L, store.cursor())
    }

    @Test
    fun deleteVersusEditFollowsEachTablesPolicy(): Unit = runBlocking {
        val harness = harness(2)
        val (a, b) = harness.replicas.map { it.store }
        a.cards.insert(Card("c1", "v1")); a.db.notes().insert(Note(1, "v1"))
        harness.settle()
        harness.replicas.forEach { it.link.partitioned = true }
        a.cards.delete("c1"); a.db.notes().delete(1)
        harness.clock.advance(500)
        b.cards.rename("c1", "edited later"); b.db.notes().edit(1, "edited later")
        harness.healAndSettle()
        harness.assertConverged()
        for (store in listOf(a, b)) {
            assertNull(store.cards.get("c1"), "cards use DeleteWins: the row stays deleted")
            assertEquals(listOf(Note(1, "edited later")), store.db.notes().all(), "notes use EditWins: the later edit brings the row back")
        }
        // Re-inserting a deleted card restores it, and the edit made under the tombstone was kept.
        a.cards.insert(Card("c1", "edited later"))
        harness.settle()
        harness.assertConverged()
        assertEquals("edited later", b.cards.get("c1")?.title)
    }

    @Test
    fun insertOrReplaceSyncsAsTheNewRow(): Unit = runBlocking {
        val harness = harness(2)
        val (a, b) = harness.replicas.map { it.store }
        a.cards.insert(Card("c1", "first", votes = 2))
        harness.settle()
        a.cards.insertOrReplace(Card("c1", "replaced", votes = 2, done = true))
        a.cards.upsert(Card("c2", "upserted")); a.cards.upsert(Card("c2", "upserted twice"))
        a.cards.update(Card("c1", "updated", votes = 6, done = true))
        harness.settle()
        harness.assertConverged()
        assertEquals(a.cards.all(), b.cards.all())
        assertEquals(listOf("updated" to 6L, "upserted twice" to 0L), b.cards.all().map { it.title to it.votes })
    }

    @Test
    fun opsRefusedByTheServerAreRolledBackInTheTable(): Unit = runBlocking {
        val harness = harness(2, skew = listOf(0L, 600_000L))
        val (honest, skewed) = harness.replicas.map { it.store }
        honest.cards.insert(Card("c1", "honest", votes = 1))
        harness.settle()
        skewed.cards.rename("c1", "from the future"); skewed.cards.vote("c1", 10)
        skewed.cards.insert(Card("c2", "never accepted"))
        assertEquals("from the future", skewed.cards.get("c1")?.title)
        harness.settle()
        harness.assertConverged()
        assertEquals(Card("c1", "honest", votes = 1), skewed.cards.get("c1"), "the refused edits were undone")
        assertNull(skewed.cards.get("c2"), "the refused insert was undone")
        assertEquals(5, skewed.rejected().size, "rename, vote, and the three ops of the insert")
        assertEquals(skewed.rejected().size, skewed.rejectedCount.first())
        assertEquals(0, skewed.pendingCount.first())
    }

    @Test
    fun aRoomClientAndAnInMemoryClientConverge(): Unit = runBlocking {
        val clock = VirtualClock()
        val server = FakeServer(clock)
        val db = open()
        val room = RoomSyncStore(db, schema, clock, newNode = { NodeId("android") })
        val memory = MemoryStore(NodeId("web"), clock)
        val roomEngine = SyncEngine(room, FakeTransport(server))
        val memoryEngine = SyncEngine(memory, FakeTransport(server))
        val key = EntityKey("cards", "c1")

        db.cards().insert(Card("c1", "from Room", votes = 1))
        roomEngine.syncOnce(); memoryEngine.syncOnce()
        assertEquals("from Room", memory.get(key)?.text("title"))
        assertEquals(false, memory.get(key)?.bool("done"), "SQLite integers read as booleans")

        clock.advance(10)
        memory.write { set(key, "title", "from the web client"); increment(key, "votes", 2); add(key, "labels", "web"); set(key, "done", 1L) }
        memoryEngine.syncOnce(); roomEngine.syncOnce()
        assertEquals(Card("c1", "from the web client", done = true, votes = 3, labels = """["web"]"""), db.cards().get("c1"))
        assertEquals(memory.snapshot(), room.snapshot())
    }

    // --- Convergence and persistence --------------------------------------------------------

    @Test
    fun randomDaoWorkloadAcrossPartitionedDatabasesConverges(): Unit = runBlocking {
        checkAll(PropTestConfig(seed = 4242, iterations = 25), Arb.long()) { seed ->
            val random = Random(seed)
            val harness = harness(replicas = 3, seed = seed)
            val ids = listOf("c1", "c2", "c3")
            repeat(70) {
                val replica = harness.replicas[random.nextInt(3)]
                val cards = replica.store.cards
                val id = ids[random.nextInt(ids.size)]
                when (random.nextInt(19)) {
                    17, 18 -> cards.setStatus(id, listOf("open", "blocked", "done", null)[random.nextInt(4)])
                    16 -> harness.server.trim(keep = random.nextInt(8))
                    14, 15 -> cards.get(id)?.let { card ->
                        val at = random.nextInt(card.notes.length + 1)
                        val cut = (at + random.nextInt(3)).coerceAtMost(card.notes.length)
                        cards.setNotes(id, card.notes.substring(0, at) + listOf("a", "bc", " ", "")[random.nextInt(4)] + card.notes.substring(cut))
                    }
                    0 -> replica.link.partitioned = !replica.link.partitioned
                    1 -> { replica.link.lostReplyRate = random.nextDouble(0.5); replica.link.duplicateRate = random.nextDouble() }
                    2 -> harness.clock.advance(random.nextLong(1, 1_000))
                    3, 4, 5 -> try { replica.engine.syncOnce() } catch (_: TransportException) { }
                    6 -> cards.delete(id)
                    7 -> cards.vote(id, random.nextLong(-2, 4))
                    8 -> cards.setLabels(id, SyncSets.encode(listOf("a", "b", "c").filter { random.nextBoolean() }))
                    9 -> cards.move(id, FractionalIndex.between(null, null, random))
                    10 -> cards.setDone(id, random.nextBoolean())
                    11 -> cards.upsert(Card(id, "upsert-${random.nextInt(100)}", votes = random.nextLong(0, 3)))
                    else -> if (cards.get(id) == null) cards.insert(Card(id, "new-${random.nextInt(100)}")) else cards.rename(id, "t-${random.nextInt(100)}")
                }
            }
            harness.healAndSettle()
            try { harness.assertConverged() } catch (e: AssertionError) { throw AssertionError("seed=$seed: ${e.message}") }
            val tables = harness.replicas.map { it.store.cards.all() }
            assertEquals(1, tables.toSet().size, "seed=$seed: every device's table holds the same rows: $tables")
            // The rows are exactly what the merged state says they should be.
            val states = harness.server.snapshot()
            for (card in tables[0]) {
                val state = states.getValue(EntityKey("cards", card.id))
                assertEquals(state.counter("votes"), card.votes, "seed=$seed")
                assertEquals(state.field("title"), Value.Text(card.title), "seed=$seed")
            }
            val ops = harness.server.ops().map { it.id }
            assertEquals(ops.size, ops.toSet().size, "seed=$seed: no op stored twice")
            opened.forEach { it.close() }; opened.clear()
        }
    }

    @Test
    fun aCrashBetweenPushAndAcknowledgementLosesNothingAndDuplicatesNothing(): Unit = runBlocking {
        val directory = Files.createTempDirectory("weft-room-test").toFile()
        val path = directory.resolve("app.db").absolutePath
        val clock = VirtualClock()
        val server = FakeServer(clock)
        val link = NetworkLink(Random(1))

        var db = open(path)
        var store = RoomSyncStore(db, schema, clock)
        val node = store.node()
        db.cards().insert(Card("c1", "written before the crash", votes = 2))
        db.cards().vote("c1", 3)
        link.lostReplyRate = 1.0 // the server stores the push, the app never hears back
        assertFailsWith<TransportException> { SyncEngine(store, FakeTransport(server, link)).syncOnce() }
        assertEquals(5, server.ops().size)
        db.cards().rename("c1", "written just before the process died") // captured by the trigger only
        db.close()

        db = open(path)
        store = RoomSyncStore(db, schema, clock)
        assertEquals(node, store.node(), "the node id is stored in the database")
        link.lostReplyRate = 0.0
        val result = SyncEngine(store, FakeTransport(server, link)).syncOnce()
        assertEquals(6, result.pushed, "five ops are acknowledged as duplicates, one is new")
        assertEquals(6, server.ops().size)
        assertEquals(6, server.ops().map { it.id }.toSet().size)
        assertEquals(5L, server.snapshot().getValue(EntityKey("cards", "c1")).counter("votes"))
        assertEquals(server.snapshot(), store.snapshot())
        assertEquals(0, store.pendingCount.first())

        // After another restart the cursor is where it was left and the counter carries on.
        db.close()
        db = open(path)
        store = RoomSyncStore(db, schema, clock)
        assertEquals(6L, store.cursor())
        db.cards().vote("c1", 1)
        SyncEngine(store, FakeTransport(server, link)).syncOnce()
        assertEquals(6L, server.snapshot().getValue(EntityKey("cards", "c1")).counter("votes"))
        db.close()
        directory.deleteRecursively()
    }

    @Test
    fun startCapturingPicksUpDaoWritesOnItsOwn(): Unit = runBlocking {
        val db = open()
        val store = RoomSyncStore(db, schema)
        val job = store.startCapturing(this)
        db.cards().insert(Card("c1", "noticed automatically"))
        withTimeout(10_000) { store.pendingCount.first { it > 0 } }
        assertEquals(3, store.pendingCount.first())
        job.cancel()
    }

    @Test
    fun syncSetTextIsCanonical() {
        assertEquals("[]", SyncSets.encode(emptyList()))
        assertEquals("""["a","b"]""", SyncSets.encode(listOf("b", "a", "b")))
        assertEquals(setOf("a", "b\"c"), SyncSets.decode(SyncSets.encode(listOf("a", "b\"c"))))
        assertEquals(emptySet(), SyncSets.decode(null))
        assertEquals(emptySet(), SyncSets.decode("not json"))
        assertEquals("""["a","c"]""", SyncSets.minus(SyncSets.plus("""["a","b"]""", "c"), "b"))
    }
}
