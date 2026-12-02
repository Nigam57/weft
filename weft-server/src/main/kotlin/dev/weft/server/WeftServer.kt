package dev.weft.server

import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import dev.weft.core.protocol.SnapshotResponse
import dev.weft.core.EntityKey
import dev.weft.core.HlcClock
import dev.weft.core.NodeId
import dev.weft.core.codec.WeftCodec
import dev.weft.core.codec.WeftFormatException
import dev.weft.core.codec.WireFormat
import dev.weft.core.protocol.ErrorResponse
import dev.weft.core.protocol.LiveFrame
import dev.weft.core.protocol.PullResponse
import dev.weft.core.protocol.PushRequest
import dev.weft.core.protocol.PushResponse
import dev.weft.core.protocol.WeftProtocol
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.readBuffer
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.io.readByteArray
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy

/**
 * Settings for the reference server.
 *
 * @property tokens the bearer tokens that may sync. Every holder of a token shares one data set.
 * @property maxDriftMillis how far ahead of the server's clock an op's timestamp may be.
 * @property maxBatch the largest push, and the largest page a pull may ask for.
 * @property maxBodyBytes the largest request body accepted.
 * @property allowBrowserOrigins whether to answer CORS preflights, needed by the web client.
 * @property logRetentionMillis how long an op stays in the log before it is dropped; null keeps
 *   every op for ever. Dropping loses nothing: the server keeps the merged state, and a replica
 *   that was away for longer simply starts again from a snapshot of it.
 * @property trimIntervalMillis how often old ops are looked for.
 * @property now the server's wall clock; replaceable in tests.
 */
public data class ServerConfig(
    public val tokens: Set<String>,
    public val maxDriftMillis: Long = HlcClock.DEFAULT_MAX_DRIFT_MILLIS,
    public val maxBatch: Int = WeftProtocol.MAX_BATCH,
    public val maxBodyBytes: Long = 8L * 1024 * 1024,
    public val allowBrowserOrigins: Boolean = true,
    public val logRetentionMillis: Long? = DEFAULT_LOG_RETENTION_MILLIS,
    public val trimIntervalMillis: Long = 60L * 60 * 1000,
    public val now: () -> Long = System::currentTimeMillis,
) {
    init {
        require(tokens.isNotEmpty() && tokens.none { it.isBlank() }) { "At least one non-blank token is required" }
        require(logRetentionMillis == null || logRetentionMillis > 0) { "logRetentionMillis must be positive, or null to keep everything" }
        require(trimIntervalMillis > 0) { "trimIntervalMillis must be positive" }
    }

    public companion object {
        /** Thirty days. */
        public const val DEFAULT_LOG_RETENTION_MILLIS: Long = 30L * 24 * 60 * 60 * 1000
    }
}

/**
 * Installs the Weft sync API into a Ktor application.
 *
 * | Route | Purpose |
 * |---|---|
 * | `GET /health` | liveness check, no auth |
 * | `POST /v1/ops` | push a batch of ops (idempotent) |
 * | `GET /v1/ops?since=&limit=&exclude=` | pull ops after a cursor |
 * | `GET /v1/collections/{collection}/ops?since=&limit=` | pull one collection's ops |
 * | `GET /v1/snapshot?limit=&afterCollection=&afterEntity=` | a page of the merged state |
 * | `WS /v1/live?node=&cursor=&token=` | live feed of other replicas' ops; also accepts pushes |
 *
 * HTTP bodies are JSON or CBOR, chosen by `Content-Type` and `Accept`. WebSocket frames are JSON
 * text. Authenticate with `Authorization: Bearer <token>`, or `?token=` where headers cannot be
 * set (browser WebSockets).
 */
public fun Application.weftModule(log: OpLog, config: ServerConfig) {
    install(WebSockets) {
        pingPeriod = 20.seconds
        maxFrameSize = config.maxBodyBytes
    }
    if (config.allowBrowserOrigins) {
        install(CORS) {
            anyHost()
            allowMethod(HttpMethod.Get)
            allowMethod(HttpMethod.Post)
            allowHeader(HttpHeaders.Authorization)
            allowHeader(HttpHeaders.ContentType)
            allowHeader(HttpHeaders.Accept)
        }
    }

    config.logRetentionMillis?.let { retention ->
        launch {
            while (isActive) {
                log.trimOlderThan(config.now() - retention)
                delay(config.trimIntervalMillis)
            }
        }
    }
    routing {
        get("/health") { call.respondText("""{"status":"ok","seq":${log.head.value}}""", ContentType.Application.Json) }

        post("/v1/ops") {
            if (!call.authorized(config)) return@post call.fail(HttpStatusCode.Unauthorized, "unauthorized", "Missing or invalid token")
            val body = call.receiveChannel().readBuffer(config.maxBodyBytes + 1).readByteArray()
            if (body.size > config.maxBodyBytes) return@post call.fail(HttpStatusCode.PayloadTooLarge, "too_large", "Body exceeds ${config.maxBodyBytes} bytes")
            val request = try {
                WeftCodec.decode(PushRequest.serializer(), body, call.requestFormat())
            } catch (e: WeftFormatException) {
                return@post call.fail(HttpStatusCode.BadRequest, "malformed", e.message ?: "Malformed body")
            }
            if (request.version != WeftProtocol.VERSION) {
                return@post call.fail(HttpStatusCode.BadRequest, "unsupported_version", "This server speaks protocol ${WeftProtocol.VERSION}")
            }
            if (request.ops.size > config.maxBatch) {
                return@post call.fail(HttpStatusCode.PayloadTooLarge, "too_large", "At most ${config.maxBatch} ops per push")
            }
            call.reply(PushResponse.serializer(), log.append(request.ops, config.now(), config.maxDriftMillis))
        }

        get("/v1/snapshot") {
            if (!call.authorized(config)) return@get call.fail(HttpStatusCode.Unauthorized, "unauthorized", "Missing or invalid token")
            val query = call.request.queryParameters
            val limit = query["limit"]?.let { it.toIntOrNull() ?: return@get call.fail(HttpStatusCode.BadRequest, "bad_request", "limit must be a number") }
                ?: config.maxBatch
            if (limit < 1) return@get call.fail(HttpStatusCode.BadRequest, "bad_request", "limit must be >= 1")
            val collection = query["afterCollection"]
            val entity = query["afterEntity"]
            if ((collection == null) != (entity == null)) {
                return@get call.fail(HttpStatusCode.BadRequest, "bad_request", "afterCollection and afterEntity go together")
            }
            val after = if (collection != null && entity != null) EntityKey(collection, entity) else null
            call.reply(SnapshotResponse.serializer(), log.snapshot(after, limit.coerceAtMost(config.maxBatch)))
        }
        get("/v1/ops") { call.pull(log, config, collection = null) }

        get("/v1/collections/{collection}/ops") { call.pull(log, config, collection = call.parameters["collection"]) }

        webSocket("/v1/live") {
            if (!call.authorized(config)) {
                send(encodeFrame(LiveFrame.Error("unauthorized", "Missing or invalid token")))
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized"))
                return@webSocket
            }
            var node = call.request.queryParameters["node"]?.takeIf(NodeId::isValid)?.let(::NodeId)
            var cursor = call.request.queryParameters["cursor"]?.toLongOrNull()
            if (node == null || cursor == null) {
                // No query parameters: the client introduces itself with a Hello frame instead.
                val hello = (incoming.receive() as? Frame.Text)?.let { decodeFrame(it.readText()) } as? LiveFrame.Hello
                if (hello == null || hello.version != WeftProtocol.VERSION) {
                    send(encodeFrame(LiveFrame.Error("bad_hello", "Expected a hello frame for protocol ${WeftProtocol.VERSION}")))
                    close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, "bad hello"))
                    return@webSocket
                }
                node = hello.node
                cursor = hello.cursor
            }
            val self: NodeId = node
            var position: Long = cursor

            // Feed: whenever the log grows, send everything after this client's position.
            val feed = launch {
                log.head.collectLatest { head ->
                    while (position < head) {
                        val page = log.read(position, config.maxBatch, exclude = self)
                        if (page.snapshotRequired) {
                            send(encodeFrame(LiveFrame.Error("resync", "The log no longer reaches back to cursor $position; pull to get a snapshot")))
                            close(CloseReason(CloseReason.Codes.NORMAL, "resync"))
                            break
                        }
                        position = page.nextCursor
                        if (page.ops.isNotEmpty()) send(encodeFrame(LiveFrame.Ops(page.ops, page.nextCursor)))
                        if (!page.hasMore) break
                    }
                }
            }
            try {
                for (frame in incoming) {
                    val text = (frame as? Frame.Text)?.readText() ?: continue
                    when (val message = decodeFrame(text)) {
                        is LiveFrame.Push -> {
                            if (message.ops.size > config.maxBatch) {
                                send(encodeFrame(LiveFrame.Error("too_large", "At most ${config.maxBatch} ops per push")))
                            } else {
                                send(encodeFrame(LiveFrame.Ack(message.batch, log.append(message.ops, config.now(), config.maxDriftMillis))))
                            }
                        }
                        null -> send(encodeFrame(LiveFrame.Error("malformed", "Could not read frame")))
                        else -> Unit
                    }
                }
            } finally {
                feed.cancel()
            }
        }
    }
}

private suspend fun ApplicationCall.pull(log: OpLog, config: ServerConfig, collection: String?) {
    if (!authorized(config)) return fail(HttpStatusCode.Unauthorized, "unauthorized", "Missing or invalid token")
    val query = request.queryParameters
    val since = query["since"]?.let { it.toLongOrNull() ?: return fail(HttpStatusCode.BadRequest, "bad_request", "since must be a number") } ?: 0L
    val limit = query["limit"]?.let { it.toIntOrNull() ?: return fail(HttpStatusCode.BadRequest, "bad_request", "limit must be a number") } ?: config.maxBatch
    if (since < 0 || limit < 1) return fail(HttpStatusCode.BadRequest, "bad_request", "since must be >= 0 and limit >= 1")
    val exclude = query["exclude"]?.let {
        if (!NodeId.isValid(it)) return fail(HttpStatusCode.BadRequest, "bad_request", "exclude is not a valid node id")
        NodeId(it)
    }
    reply(PullResponse.serializer(), log.read(since, limit.coerceAtMost(config.maxBatch), exclude, collection))
}

private fun ApplicationCall.authorized(config: ServerConfig): Boolean {
    val header = request.header(HttpHeaders.Authorization)
    val token = if (header != null && header.startsWith("Bearer ", ignoreCase = true)) header.substring(7).trim() else request.queryParameters["token"]
    // Compare against every token without stopping early, so timing does not reveal a match.
    var match = false
    if (token != null) for (candidate in config.tokens) if (constantTimeEquals(candidate, token)) match = true
    return match
}

private fun constantTimeEquals(a: String, b: String): Boolean =
    java.security.MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

private fun ApplicationCall.requestFormat(): WireFormat =
    if (request.header(HttpHeaders.ContentType).orEmpty().contains("cbor", ignoreCase = true)) WireFormat.Cbor else WireFormat.Json

private fun ApplicationCall.responseFormat(): WireFormat =
    if (request.header(HttpHeaders.Accept).orEmpty().contains("cbor", ignoreCase = true)) WireFormat.Cbor else WireFormat.Json

private suspend fun <T> ApplicationCall.reply(serializer: SerializationStrategy<T>, value: T, status: HttpStatusCode = HttpStatusCode.OK) {
    val format = responseFormat()
    respondBytes(WeftCodec.encode(serializer, value, format), ContentType.parse(format.contentType), status)
}

private suspend fun ApplicationCall.fail(status: HttpStatusCode, code: String, message: String) {
    respondBytes(
        WeftCodec.encode(ErrorResponse.serializer(), ErrorResponse(code, message), WireFormat.Json),
        ContentType.Application.Json, status,
    )
}

private fun encodeFrame(frame: LiveFrame): Frame.Text =
    Frame.Text(WeftCodec.json.encodeToString(LiveFrame.serializer() as SerializationStrategy<LiveFrame>, frame))

private fun decodeFrame(text: String): LiveFrame? = try {
    WeftCodec.json.decodeFromString(LiveFrame.serializer() as DeserializationStrategy<LiveFrame>, text)
} catch (_: Exception) {
    null
}
