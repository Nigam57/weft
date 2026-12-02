package dev.weft.server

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
    private fun start(path: String = ":memory:", port: Int = 0, realTime: Boolean = false): Running = runBlocking {
        val log = OpLog(path)
        val clock: () -> Long = if (realTime) System::currentTimeMillis else ({ now })
        val server = startWeftServer(log, ServerConfig(setOf(token, "second-token"), now = clock), port = port, host = "127.0.0.1")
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
}
