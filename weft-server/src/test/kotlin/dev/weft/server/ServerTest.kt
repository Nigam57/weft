package dev.weft.server

import dev.weft.transport.ktor.KtorBlobTransport
import dev.weft.engine.BlobCorruptException
import dev.weft.engine.BlobNotFoundException
import dev.weft.engine.MemoryBlobStorage
import dev.weft.engine.BlobSync
import dev.weft.core.protocol.BlobStatus
import dev.weft.core.Sha256
import dev.weft.core.protocol.SnapshotResponse
import dev.weft.core.EntityKey
import dev.weft.core.Hlc
import dev.weft.core.NodeId
import dev.weft.core.Op
import dev.weft.core.Ops
import dev.weft.core.Value
import dev.weft.core.codec.WeftCodec
import dev.weft.core.codec.WireFormat
import dev.weft.core.protocol.LiveFrame
import dev.weft.core.protocol.PullResponse
import dev.weft.core.protocol.PushRequest
import dev.weft.core.protocol.PushResponse
import dev.weft.core.protocol.RejectReason
import dev.weft.engine.MemoryStore
import dev.weft.engine.SyncEngine
import dev.weft.engine.SyncStatus
import dev.weft.engine.TransportException
import dev.weft.transport.ktor.KtorTransport
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.EmbeddedServer
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Every test here talks to a real server on a real local port, over real HTTP and WebSockets. */
class ServerTest {
    private val token = "test-token"
    private var now = 1_700_000_000_000L
    private val closers = ArrayList<() -> Unit>()
    private val http = HttpClient { install(WebSockets) }.also { client -> closers += { client.close() } }
    private val alice = NodeId("alice")
    private val bob = NodeId("bob")

    private class Running(val log: OpLog, val server: EmbeddedServer<*, *>, val url: String)

    /** @param realTime use the system clock instead of the fixed test clock (needed when clients do). */
    private fun start(path: String = ":memory:", port: Int = 0, realTime: Boolean = false, blobs: java.io.File? = null): Running = runBlocking {
        val log = OpLog(path)
        val clock: () -> Long = if (realTime) System::currentTimeMillis else ({ now })
        val server = startWeftServer(
            log, ServerConfig(setOf(token, "second-token"), now = clock), port = port, host = "127.0.0.1",
            blobs = blobs?.let { BlobFiles(it, maxBlobBytes = 60_000) },
        )
        val actual = server.engine.resolvedConnectors().first().port
        Running(log, server, "http://127.0.0.1:$actual").also { running -> closers += { running.server.stop(50, 200); running.log.close() } }
    }

    @AfterTest
    fun shutDown() {
        closers.asReversed().forEach { runCatching(it) }
    }

    private fun op(node: NodeId, n: Int, collection: String = "cards", wall: Long = now): Op =
        Ops.assign(Hlc(wall, n, node), EntityKey(collection, "e$n"), "title", Value.Text("v$n"))

    private suspend fun push(url: String, ops: List<Op>, node: NodeId = alice, auth: String? = "Bearer $token"): PushResponse {
        val response = http.post("$url/v1/ops") {
            auth?.let { header("Authorization", it) }
            contentType(ContentType.Application.Json)
            setBody(WeftCodec.encode(PushRequest.serializer(), PushRequest(node = node, ops = ops), WireFormat.Json))
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return WeftCodec.json.decodeFromString(PushResponse.serializer(), response.bodyAsText())
    }

    private suspend fun pull(url: String, query: String): PullResponse {
        val response = http.get("$url$query") { header("Authorization", "Bearer $token") }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return WeftCodec.json.decodeFromString(PullResponse.serializer(), response.bodyAsText())
    }

    // --- Auth -------------------------------------------------------------------------------

    @Test
    fun requestsWithoutAValidTokenAreRefused(): Unit = runBlocking {
        val running = start()
        for (auth in listOf(null, "Bearer wrong", "Basic $token", "Bearer ")) {
            val pushed = http.post("${running.url}/v1/ops") { auth?.let { header("Authorization", it) }; setBody("{}") }
            assertEquals(HttpStatusCode.Unauthorized, pushed.status, "push with '$auth'")
            val pulled = http.get("${running.url}/v1/ops") { auth?.let { header("Authorization", it) } }
            assertEquals(HttpStatusCode.Unauthorized, pulled.status, "pull with '$auth'")
            assertTrue(pulled.bodyAsText().contains("unauthorized"))
        }
        assertEquals(HttpStatusCode.Unauthorized, http.get("${running.url}/v1/collections/cards/ops").status)
        assertEquals(0, running.log.size(), "nothing was stored")
        // Health needs no token; either configured token works, as header or query parameter.
        assertEquals(HttpStatusCode.OK, http.get("${running.url}/health").status)
        assertEquals(HttpStatusCode.OK, http.get("${running.url}/v1/ops") { header("Authorization", "Bearer second-token") }.status)
        assertEquals(HttpStatusCode.OK, http.get("${running.url}/v1/ops?token=$token").status)
    }

    @Test
    fun theLiveSocketRefusesABadTokenAndTheTransportReportsItAsFatal(): Unit = runBlocking {
        val running = start()
        var first: String? = null
        http.webSocket(running.url.replace("http", "ws") + "/v1/live?node=alice&cursor=0&token=wrong") {
            first = (incoming.receive() as Frame.Text).readText()
        }
        assertTrue(first!!.contains("unauthorized"))

        val transport = KtorTransport(running.url, "wrong").also { closers += { it.close() } }
        val pushError = assertFailsWith<TransportException> { transport.pull(0, 10, null) }
        assertTrue(!pushError.retryable, "a rejected token must not be retried")
        val liveError = assertFailsWith<TransportException> { transport.live(alice, 0)!!.first() }
        assertTrue(!liveError.retryable)
    }

    // --- Idempotency and validation ---------------------------------------------------------

    @Test
    fun pushingTheSameOpsAgainStoresThemOnce(): Unit = runBlocking {
        val running = start()
        val ops = List(5) { op(alice, it) }
        assertEquals(PushResponse(accepted = 5, duplicates = 0, serverSeq = 5), push(running.url, ops))
        assertEquals(PushResponse(accepted = 0, duplicates = 5, serverSeq = 5), push(running.url, ops))
        // A retry that overlaps a new batch stores only what is new.
        assertEquals(PushResponse(accepted = 2, duplicates = 3, serverSeq = 7), push(running.url, ops.takeLast(3) + op(alice, 5) + op(alice, 6)))
        assertEquals(7, running.log.size())
        val stored = pull(running.url, "/v1/ops").ops
        assertEquals((1L..7L).toList(), stored.map { it.seq })
        assertEquals(stored.map { it.op.id }.toSet().size, 7)
    }

    @Test
    fun opsFromTheFarFutureAndMalformedOpsAreRejectedIndividually(): Unit = runBlocking {
        val running = start()
        val good = op(alice, 1)
        val future = op(alice, 2, wall = now + 61_000)
        val justInside = op(alice, 3, wall = now + 60_000)
        val invalid = Ops.assign(Hlc(now, 4, alice), EntityKey("", "x"), "title", Value.Null)
        val response = push(running.url, listOf(good, future, justInside, invalid))
        assertEquals(2, response.accepted)
        assertEquals(listOf(future.id to RejectReason.ClockDrift, invalid.id to RejectReason.Invalid), response.rejected.map { it.id to it.reason })
        assertEquals(listOf(good.id, justInside.id), pull(running.url, "/v1/ops").ops.map { it.op.id })
    }

    @Test
    fun malformedOversizedAndWrongVersionRequestsGetClearErrors(): Unit = runBlocking {
        val running = start()
        suspend fun post(body: String) = http.post("${running.url}/v1/ops") {
            header("Authorization", "Bearer $token"); contentType(ContentType.Application.Json); setBody(body)
        }
        val malformed = post("this is not json")
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        assertTrue(malformed.bodyAsText().contains("malformed"))
        assertEquals(HttpStatusCode.BadRequest, post("""{"v":99,"n":"alice","o":[]}""").status)
        val tooMany = WeftCodec.encode(PushRequest.serializer(), PushRequest(node = alice, ops = List(1001) { op(alice, it) }), WireFormat.Json).decodeToString()
        assertEquals(HttpStatusCode.PayloadTooLarge, post(tooMany).status)
        assertEquals(HttpStatusCode.BadRequest, http.get("${running.url}/v1/ops?since=abc") { header("Authorization", "Bearer $token") }.status)
        assertEquals(HttpStatusCode.BadRequest, http.get("${running.url}/v1/ops?limit=0") { header("Authorization", "Bearer $token") }.status)
        assertEquals(HttpStatusCode.BadRequest, http.get("${running.url}/v1/ops?exclude=bad%20id") { header("Authorization", "Bearer $token") }.status)
        assertEquals(0, running.log.size())
    }

    // --- Cursor pagination ------------------------------------------------------------------

    @Test
    fun pullPagesThroughTheLogWithoutGapsOrRepeats(): Unit = runBlocking {
        val running = start()
        push(running.url, List(23) { op(alice, it) })
        val seen = ArrayList<Long>()
        var cursor = 0L
        var pages = 0
        do {
            val page = pull(running.url, "/v1/ops?since=$cursor&limit=5")
            assertTrue(page.ops.size <= 5)
            seen += page.ops.map { it.seq }
            assertTrue(page.nextCursor >= cursor)
            cursor = page.nextCursor
            pages++
        } while (page.hasMore)
        assertEquals((1L..23L).toList(), seen)
        assertEquals(5, pages)
        assertEquals(23L, cursor)
        val caughtUp = pull(running.url, "/v1/ops?since=$cursor&limit=5")
        assertEquals(PullResponse(emptyList(), 23, hasMore = false), caughtUp)
        assertEquals(PullResponse(emptyList(), 999, hasMore = false), pull(running.url, "/v1/ops?since=999"), "a cursor never moves backwards")
    }

    @Test
    fun excludeSkipsTheCallersOwnOpsButStillAdvancesTheCursor(): Unit = runBlocking {
        val running = start()
        push(running.url, listOf(op(alice, 1), op(alice, 2)), alice)
        push(running.url, listOf(op(bob, 3)), bob)
        push(running.url, listOf(op(alice, 4)), alice)
        val forAlice = pull(running.url, "/v1/ops?since=0&exclude=alice")
        assertEquals(listOf(3L), forAlice.ops.map { it.seq })
        assertEquals(4L, forAlice.nextCursor, "the cursor passes alice's own trailing op")
        val paged = pull(running.url, "/v1/ops?since=0&exclude=bob&limit=2")
        assertEquals(listOf(1L, 2L), paged.ops.map { it.seq })
        assertTrue(paged.hasMore)
        assertEquals(listOf(4L), pull(running.url, "/v1/ops?since=${paged.nextCursor}&exclude=bob&limit=2").ops.map { it.seq })
    }

    @Test
    fun perCollectionEndpointReturnsOnlyThatCollection(): Unit = runBlocking {
        val running = start()
        push(running.url, listOf(op(alice, 1, "cards"), op(alice, 2, "lists"), op(alice, 3, "cards"), op(alice, 4, "lists")))
        assertEquals(listOf(1L, 3L), pull(running.url, "/v1/collections/cards/ops").ops.map { it.seq })
        val lists = pull(running.url, "/v1/collections/lists/ops?since=2")
        assertEquals(listOf(4L), lists.ops.map { it.seq })
        assertEquals(4L, lists.nextCursor)
        assertTrue(pull(running.url, "/v1/collections/nothing/ops").ops.isEmpty())
    }

    @Test
    fun cborAndJsonAreNegotiatedPerRequest(): Unit = runBlocking {
        val running = start()
        val cbor = KtorTransport(running.url, token, format = WireFormat.Cbor).also { closers += { it.close() } }
        val json = KtorTransport(running.url, token, format = WireFormat.Json).also { closers += { it.close() } }
        assertEquals(3, cbor.push(PushRequest(node = alice, ops = List(3) { op(alice, it) })).accepted)
        assertEquals(3, json.push(PushRequest(node = alice, ops = List(3) { op(alice, it) })).duplicates)
        assertEquals(cbor.pull(0, 100, null), json.pull(0, 100, null))
        assertEquals(listOf(2L, 3L), json.pull(1, 100, bob).ops.map { it.seq })
    }

    // --- Durability -------------------------------------------------------------------------

    @Test
    fun theLogSurvivesAServerRestart(): Unit = runBlocking {
        val file = Files.createTempFile("weft-server", ".db").toFile().also { it.deleteOnExit() }
        val first = start(file.absolutePath)
        push(first.url, List(4) { op(alice, it) })
        first.server.stop(50, 200); first.log.close()

        val second = start(file.absolutePath)
        assertEquals(4, second.log.size())
        assertEquals(PushResponse(accepted = 1, duplicates = 4, serverSeq = 5), push(second.url, List(5) { op(alice, it) }))
        assertEquals((1L..5L).toList(), pull(second.url, "/v1/ops").ops.map { it.seq })
    }

    // --- Live channel -----------------------------------------------------------------------

    @Test
    fun theLiveSocketSendsTheBacklogThenNewOpsAndAcceptsPushes(): Unit = runBlocking {
        val running = start()
        push(running.url, listOf(op(alice, 1), op(bob, 2)), alice)
        http.webSocket(running.url.replace("http", "ws") + "/v1/live?token=$token") {
            // No query parameters: introduce ourselves with a hello frame.
            send(Frame.Text(WeftCodec.json.encodeToString(LiveFrame.serializer(), LiveFrame.Hello(node = bob, cursor = 0))))
            suspend fun next(): LiveFrame = WeftCodec.json.decodeFromString(LiveFrame.serializer(), (withTimeout(5_000) { incoming.receive() } as Frame.Text).readText())

            val backlog = next() as LiveFrame.Ops
            assertEquals(listOf(1L), backlog.ops.map { it.seq }, "bob's own op is not echoed back")
            assertEquals(2L, backlog.cursor)

            push(running.url, listOf(op(alice, 3)), alice)
            assertEquals(listOf(3L), (next() as LiveFrame.Ops).ops.map { it.seq })

            send(Frame.Text(WeftCodec.json.encodeToString(LiveFrame.serializer(), LiveFrame.Push(batch = 7, ops = listOf(op(bob, 4), op(bob, 2))))))
            val ack = next() as LiveFrame.Ack
            assertEquals(7L, ack.batch)
            assertEquals(1, ack.response.accepted)
            assertEquals(1, ack.response.duplicates)

            send(Frame.Text("garbage"))
            assertEquals("malformed", (next() as LiveFrame.Error).code)
        }
        assertEquals(4, running.log.size())
    }

    // --- End to end -------------------------------------------------------------------------

    @Test
    fun twoEnginesSyncLiveThroughTheRealServerAndSurviveItsRestart(): Unit = runBlocking {
        val file = Files.createTempFile("weft-e2e", ".db").toFile().also { it.deleteOnExit() }
        var running = start(file.absolutePath, realTime = true)
        val port = running.url.substringAfterLast(':').toInt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { closers += { it.cancel() } }
        val card = EntityKey("cards", "c1")

        val phone = MemoryStore(NodeId("phone"))
        val laptop = MemoryStore(NodeId("laptop"))
        val quick = dev.weft.engine.SyncConfig(backoff = dev.weft.engine.Backoff(initial = kotlin.time.Duration.parse("100ms"), max = kotlin.time.Duration.parse("500ms")))
        val phoneEngine = SyncEngine(phone, KtorTransport(running.url, token).also { closers += { it.close() } }, quick)
        val laptopEngine = SyncEngine(laptop, KtorTransport(running.url, token, format = WireFormat.Json).also { closers += { it.close() } }, quick)
        phoneEngine.start(scope); laptopEngine.start(scope)

        suspend fun eventually(what: String, check: suspend () -> Boolean) {
            try { withTimeout(20_000) { while (!check()) delay(25) } } catch (e: Exception) { throw AssertionError("Timed out waiting for: $what", e) }
        }

        eventually("both engines are live") { phoneEngine.state.value.live && laptopEngine.state.value.live }
        phone.write { set(card, "title", "typed on the phone"); increment(card, "votes", 2) }
        eventually("the laptop sees the phone's write through the WebSocket") { laptop.get(card)?.text("title") == "typed on the phone" }
        laptop.write { set(card, "title", "edited on the laptop"); add(card, "labels", "urgent") }
        eventually("the phone sees the laptop's edit") { phone.get(card)?.text("title") == "edited on the laptop" }

        // The server goes away. Both clients keep working and queue their writes.
        running.server.stop(50, 200); running.log.close()
        eventually("clients notice the outage") { phoneEngine.state.value.status == SyncStatus.Retrying && laptopEngine.state.value.status == SyncStatus.Retrying }
        phone.write { set(card, "title", "phone, while the server was down"); increment(card, "votes", 1) }
        delay(20)
        laptop.write { set(card, "title", "laptop, while the server was down"); increment(card, "votes", 4); add(card, "labels", "q3") }
        assertEquals("phone, while the server was down", phone.get(card)?.text("title"))

        // It comes back on the same port with the same database file.
        running = start(file.absolutePath, port, realTime = true)
        eventually("everything is uploaded") { phoneEngine.state.value.isFullySynced && laptopEngine.state.value.isFullySynced }
        eventually("both replicas converge") { phone.snapshot() == laptop.snapshot() }
        val merged = assertNotNull(phone.get(card))
        assertEquals("laptop, while the server was down", merged.text("title"))
        assertEquals(7L, merged.counter("votes"))
        assertEquals(listOf("q3", "urgent"), merged.strings("labels"))
        assertEquals(running.log.size(), running.log.read(0, 1000).ops.map { it.op.id }.toSet().size.toLong())
        phoneEngine.stop(); laptopEngine.stop()
    }

    // --- Merged state, snapshots and trimming the log ------------------------------------------

    private suspend fun snapshot(url: String, query: String = ""): SnapshotResponse {
        val response = http.get("$url/v1/snapshot$query") { header("Authorization", "Bearer $token") }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return WeftCodec.json.decodeFromString(SnapshotResponse.serializer(), response.bodyAsText())
    }

    @Test
    fun theSnapshotIsTheMergedStateInPages(): Unit = runBlocking {
        val running = start()
        val card = EntityKey("cards", "c1")
        push(running.url, List(7) { op(alice, it) })
        push(running.url, listOf(Ops.increment(Hlc(now, 50, alice), card, "votes", 3, null), Ops.assign(Hlc(now, 51, alice), card, "title", Value.Text("old"))))
        push(running.url, listOf(Ops.increment(Hlc(now, 52, bob), card, "votes", 2, null), Ops.assign(Hlc(now + 1, 0, bob), card, "title", Value.Text("new"))), node = bob)

        val first = snapshot(running.url, "?limit=5")
        assertEquals(5, first.entities.size)
        assertEquals(11L, first.cursor)
        val next = assertNotNull(first.next)
        val second = snapshot(running.url, "?limit=5&afterCollection=${next.collection}&afterEntity=${next.entity}")
        assertEquals(3, second.entities.size)
        assertEquals(null, second.next)
        val all = (first.entities + second.entities).associate { it.key to it.state }
        assertEquals(all.keys.sorted(), (first.entities + second.entities).map { it.key }, "pages are in key order and do not overlap")
        assertEquals(5L, all.getValue(card).counter("votes"))
        assertEquals(Value.Text("new"), all.getValue(card).field("title"))

        assertEquals(HttpStatusCode.Unauthorized, http.get("${running.url}/v1/snapshot").status)
        assertEquals(HttpStatusCode.BadRequest, http.get("${running.url}/v1/snapshot?afterEntity=x&token=$token").status)
        assertEquals(HttpStatusCode.BadRequest, http.get("${running.url}/v1/snapshot?limit=0&token=$token").status)
    }

    @Test
    fun aTrimmedLogSendsOldCursorsToTheSnapshotAndKeepsCounting(): Unit = runBlocking {
        val file = Files.createTempFile("weft-trim", ".db").toFile().also { it.deleteOnExit() }
        val first = start(file.absolutePath)
        push(first.url, List(10) { op(alice, it) })
        assertEquals(6, first.log.trim(through = 6))
        assertEquals(0, first.log.trim(through = 3), "already gone")
        assertEquals(4, first.log.size())
        assertEquals(6L, first.log.floor)

        assertTrue(pull(first.url, "/v1/ops?since=0").snapshotRequired)
        assertTrue(pull(first.url, "/v1/ops?since=5").snapshotRequired)
        assertTrue(pull(first.url, "/v1/collections/cards/ops?since=2").snapshotRequired)
        val recent = pull(first.url, "/v1/ops?since=6")
        assertEquals((7L..10L).toList(), recent.ops.map { it.seq })
        assertEquals(10, snapshot(first.url).entities.size, "the state still holds everything")

        // A forgotten op that is pushed again is stored again; merging it twice changes nothing.
        val before = snapshot(first.url).entities
        assertEquals(PushResponse(accepted = 1, duplicates = 1, serverSeq = 11), push(first.url, listOf(op(alice, 0), op(alice, 9))))
        assertEquals(before, snapshot(first.url).entities)

        // Trim everything and restart: sequence numbers must carry on, not start again.
        assertEquals(5, first.log.trim(through = Long.MAX_VALUE))
        first.server.stop(50, 200); first.log.close()
        val second = start(file.absolutePath)
        assertEquals(0, second.log.size())
        assertEquals(11L, second.log.floor)
        assertEquals(11L, snapshot(second.url).cursor)
        assertEquals(PushResponse(accepted = 1, duplicates = 0, serverSeq = 12), push(second.url, listOf(op(alice, 20))))
        assertEquals(listOf(12L), pull(second.url, "/v1/ops?since=11").ops.map { it.seq })
    }

    @Test
    fun opsOlderThanTheRetentionAreDroppedByAge(): Unit = runBlocking {
        val running = start()
        push(running.url, List(3) { op(alice, it) })
        now += 10_000
        push(running.url, List(3) { op(alice, 10 + it) })
        assertEquals(3, running.log.trimOlderThan(now - 5_000))
        assertEquals(3L, running.log.floor)
        assertEquals(0, running.log.trimOlderThan(now - 5_000))
        assertEquals(6, running.log.entityCount())
    }

    @Test
    fun aDatabaseFromBeforeTheServerKeptStateIsUpgradedOnOpen(): Unit = runBlocking {
        val file = Files.createTempFile("weft-legacy", ".db").toFile().also { it.deleteOnExit() }
        val first = start(file.absolutePath)
        push(first.url, List(6) { op(alice, it) })
        val expected = snapshot(first.url)
        first.server.stop(50, 200); first.log.close()
        java.sql.DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE state"); it.execute("DROP TABLE meta") }
        }
        val second = start(file.absolutePath)
        assertEquals(expected, snapshot(second.url))
    }

    @Test
    fun anEngineThatWasAwayPastTheLogResyncsThroughTheRealServer(): Unit = runBlocking {
        val running = start(realTime = true)
        val card = EntityKey("cards", "c1")
        val phone = MemoryStore(NodeId("phone"))
        val laptop = MemoryStore(NodeId("laptop"))
        val phoneEngine = SyncEngine(phone, KtorTransport(running.url, token).also { closers += { it.close() } })
        val laptopEngine = SyncEngine(laptop, KtorTransport(running.url, token, format = WireFormat.Json).also { closers += { it.close() } })

        phone.write { set(card, "title", "v0"); editText(card, "notes", "Notes.") }
        phoneEngine.syncOnce(); laptopEngine.syncOnce()
        laptop.write { editText(card, "notes", "Notes. Typed offline on the laptop.") }
        repeat(30) { i -> phone.write { set(card, "title", "v${i + 1}"); increment(card, "votes", 1) } }
        phone.write { editText(card, "notes", "Phone first. Notes.") }
        phoneEngine.syncOnce()
        running.log.trim(Long.MAX_VALUE)

        laptopEngine.syncOnce()
        phoneEngine.syncOnce()
        assertEquals(phone.snapshot(), laptop.snapshot())
        assertEquals("v30", laptop.get(card)?.text("title"))
        assertEquals(30L, laptop.get(card)?.counter("votes"))
        assertEquals("Phone first. Notes. Typed offline on the laptop.", phone.get(card)?.mergedText("notes"))

        // A brand-new device with a paged snapshot, in both encodings.
        for (format in WireFormat.entries) {
            val fresh = MemoryStore(NodeId("fresh-${format.name}"))
            val transport = KtorTransport(running.url, token, format = format).also { closers += { it.close() } }
            SyncEngine(fresh, transport, dev.weft.engine.SyncConfig(snapshotPageSize = 1)).syncOnce()
            assertEquals(phone.snapshot(), fresh.snapshot(), format.name)
        }
    }

    // --- Blobs ------------------------------------------------------------------------------

    private fun blobDirectory(): java.io.File = Files.createTempDirectory("weft-server-blobs").toFile().also { it.deleteOnExit() }

    @Test
    fun aFileTravelsThroughTheRealServerInPiecesAndIsVerified(): Unit = runBlocking {
        val running = start(blobs = blobDirectory())
        val bytes = kotlin.random.Random(4).nextBytes(50_000)
        val sender = BlobSync(MemoryBlobStorage(), KtorBlobTransport(running.url, token).also { closers += { it.close() } }, chunkBytes = 8_000)
        val receiver = BlobSync(MemoryBlobStorage(), KtorBlobTransport(running.url, token).also { closers += { it.close() } }, chunkBytes = 7_000)
        val ref = sender.add(bytes, "image/png")
        assertFailsWith<BlobNotFoundException> { receiver.fetch(ref) }
        assertEquals(1, sender.uploadPending())
        assertTrue(bytes.contentEquals(receiver.fetch(ref)))
        // Uploading something the server already has costs one status request and no data.
        val again = BlobSync(MemoryBlobStorage(), KtorBlobTransport(running.url, token).also { closers += { it.close() } })
        again.add(bytes)
        assertEquals(1, again.uploadPending())
    }

    @Test
    fun theBlobRoutesEnforceOffsetsHashesSizesAndTokens(): Unit = runBlocking {
        val directory = blobDirectory()
        val running = start(blobs = directory)
        val bytes = kotlin.random.Random(5).nextBytes(1_000)
        val hash = Sha256.hex(bytes)
        val transport = KtorBlobTransport(running.url, token).also { closers += { it.close() } }

        assertEquals(BlobStatus(0, false), transport.status(hash))
        assertEquals(BlobStatus(400, false), transport.upload(hash, 0, bytes.copyOf(400)))
        // A piece at the wrong place is refused and the reply says where the server stands.
        assertEquals(BlobStatus(400, false), transport.upload(hash, 700, bytes.copyOfRange(700, 1_000)))
        assertEquals(BlobStatus(400, false), transport.upload(hash, 0, bytes.copyOf(400)), "a repeated piece is not stored twice")
        // Completing early fails the hash check and discards what was collected.
        assertFailsWith<BlobCorruptException> { transport.complete(hash) }
        assertEquals(BlobStatus(0, false), transport.status(hash))
        assertFailsWith<BlobNotFoundException> { transport.download(hash, 0, 10) }

        transport.upload(hash, 0, bytes)
        assertEquals(BlobStatus(1_000, true), transport.complete(hash))
        assertEquals(BlobStatus(1_000, true), transport.complete(hash), "completing twice is harmless")
        assertEquals(BlobStatus(1_000, true), transport.upload(hash, 0, bytes), "so is sending it again")
        assertTrue(bytes.copyOfRange(990, 1_000).contentEquals(transport.download(hash, 990, 500)))
        assertEquals(0, transport.download(hash, 5_000, 10).size)
        assertTrue(java.io.File(directory, hash).isFile)

        // A blob larger than the limit (60,000 bytes here) is refused piece by piece.
        val big = Sha256.hex(byteArrayOf(1))
        transport.upload(big, 0, ByteArray(50_000))
        val tooLarge = assertFailsWith<TransportException> { transport.upload(big, 50_000, ByteArray(20_000)) }
        assertEquals(413, tooLarge.status)
        transport.discard(big)
        assertEquals(BlobStatus(0, false), transport.status(big))

        assertEquals(HttpStatusCode.Unauthorized, http.get("${running.url}/v1/blobs/$hash/status").status)
        assertEquals(HttpStatusCode.Unauthorized, http.get("${running.url}/v1/blobs/$hash").status)
        assertEquals(HttpStatusCode.BadRequest, http.get("${running.url}/v1/blobs/not-a-hash/status?token=$token").status)
        assertEquals(HttpStatusCode.BadRequest, http.get("${running.url}/v1/blobs/..%2F..%2Fsecret?token=$token").status)
        val denied = assertFailsWith<TransportException> { KtorBlobTransport(running.url, "wrong").also { closers += { it.close() } }.status(hash) }
        assertTrue(!denied.retryable)

        // A server started without a blob directory says so.
        val plain = start()
        val disabled = assertFailsWith<TransportException> { KtorBlobTransport(plain.url, token).also { closers += { it.close() } }.status(hash) }
        assertEquals(404, disabled.status)
    }

    @Test
    fun anUploadResumesAfterTheServerRestarts(): Unit = runBlocking {
        val directory = blobDirectory()
        val bytes = kotlin.random.Random(6).nextBytes(30_000)
        val storage = MemoryBlobStorage()
        val first = start(blobs = directory)
        val ref = BlobSync(storage, KtorBlobTransport(first.url, token).also { closers += { it.close() } }).add(bytes)
        KtorBlobTransport(first.url, token).also { closers += { it.close() } }.upload(ref.hash, 0, bytes.copyOf(12_000))
        first.server.stop(50, 200); first.log.close()

        val second = start(blobs = directory)
        val transport = KtorBlobTransport(second.url, token).also { closers += { it.close() } }
        assertEquals(BlobStatus(12_000, false), transport.status(ref.hash), "what was uploaded before the restart is still there")
        assertEquals(1, BlobSync(storage, transport, chunkBytes = 10_000).uploadPending())
        assertTrue(bytes.contentEquals(BlobSync(MemoryBlobStorage(), transport).fetch(ref)))
    }
}
