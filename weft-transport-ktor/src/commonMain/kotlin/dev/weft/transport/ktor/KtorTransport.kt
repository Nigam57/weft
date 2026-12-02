package dev.weft.transport.ktor

import dev.weft.core.EntityKey
import dev.weft.core.protocol.SnapshotResponse
import dev.weft.core.NodeId
import dev.weft.core.codec.WeftCodec
import dev.weft.core.codec.WeftFormatException
import dev.weft.core.codec.WireFormat
import dev.weft.core.protocol.ErrorResponse
import dev.weft.core.protocol.LiveFrame
import dev.weft.core.protocol.PullResponse
import dev.weft.core.protocol.PushRequest
import dev.weft.core.protocol.PushResponse
import dev.weft.engine.Transport
import dev.weft.engine.TransportException
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.appendPathSegments
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.DeserializationStrategy

/**
 * A [Transport] that speaks the Weft protocol to a `weft-server` over HTTP and WebSocket, on
 * every platform Ktor supports.
 *
 * Batches go over HTTP (`POST /v1/ops`, `GET /v1/ops`), encoded as [format]. The live channel is
 * a WebSocket to `/v1/live`; when it drops, the engine falls back to HTTP and reconnects.
 *
 * @param baseUrl the server's address, for example `https://sync.example.com` or
 *   `http://10.0.2.2:8080` from an Android emulator.
 * @param token the bearer token the server expects.
 * @param client the Ktor client to use. Pass your own to share a connection pool or add logging;
 *   it needs the `WebSockets` plugin for live sync. The default one is created per transport.
 * @param format the encoding for HTTP bodies.
 * @param liveEnabled false disables the WebSocket; the engine then polls.
 */
public class KtorTransport(
    baseUrl: String,
    private val token: String,
    private val client: HttpClient = defaultClient(),
    private val format: WireFormat = WireFormat.Cbor,
    private val liveEnabled: Boolean = true,
) : Transport, AutoCloseable {

    private val base = baseUrl.trimEnd('/')

    override suspend fun push(request: PushRequest): PushResponse = exchange(PushResponse.serializer()) {
        client.post("$base/v1/ops") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, format.contentType)
            contentType(ContentType.parse(format.contentType))
            setBody(WeftCodec.encode(PushRequest.serializer(), request, format))
        }
    }

    override suspend fun pull(cursor: Long, limit: Int, exclude: NodeId?): PullResponse = exchange(PullResponse.serializer()) {
        client.get("$base/v1/ops") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, format.contentType)
            parameter("since", cursor)
            parameter("limit", limit)
            if (exclude != null) parameter("exclude", exclude.value)
        }
    }

    override suspend fun snapshot(after: EntityKey?, limit: Int): SnapshotResponse? = try {
        exchange(SnapshotResponse.serializer()) {
            client.get("$base/v1/snapshot") {
                header(HttpHeaders.Authorization, "Bearer $token")
                header(HttpHeaders.Accept, format.contentType)
                parameter("limit", limit)
                if (after != null) {
                    parameter("afterCollection", after.collection)
                    parameter("afterEntity", after.entity)
                }
            }
        }
    } catch (e: TransportException) {
        // A server from before snapshots existed: the engine replays the log instead.
        if (e.status == 404) null else throw e
    }

    override fun live(node: NodeId, cursor: Long): Flow<LiveFrame.Ops>? {
        if (!liveEnabled) return null
        val url = URLBuilder(base).apply {
            protocol = if (protocol == URLProtocol.HTTPS || protocol == URLProtocol.WSS) URLProtocol.WSS else URLProtocol.WS
            appendPathSegments("v1", "live")
            parameters.append("node", node.value)
            parameters.append("cursor", cursor.toString())
            // Browsers cannot set headers on a WebSocket, so the token travels in the query.
            parameters.append("token", token)
        }.buildString()
        return channelFlow {
            try {
                client.webSocket(url) {
                    for (frame in incoming) {
                        val text = (frame as? Frame.Text)?.readText() ?: continue
                        when (val message = WeftCodec.json.decodeFromString(LiveFrame.serializer(), text)) {
                            is LiveFrame.Ops -> send(message)
                            is LiveFrame.Error -> throw TransportException(
                                "Server closed the live channel: ${message.code}: ${message.message}",
                                // "resync" means the log was trimmed past this cursor; the next pull fetches a snapshot.
                                retryable = message.code != "unauthorized",
                            )
                            else -> Unit
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TransportException) {
                throw e
            } catch (e: Exception) {
                throw TransportException("Live connection failed: ${e.message ?: e::class.simpleName}", retryable = true, cause = e)
            }
        }
    }

    /** Closes the underlying HTTP client. */
    override fun close() {
        client.close()
    }

    private suspend fun <T> exchange(deserializer: DeserializationStrategy<T>, call: suspend () -> HttpResponse): T {
        val response = try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TransportException("Cannot reach the server: ${e.message ?: e::class.simpleName}", retryable = true, cause = e)
        }
        val body = try {
            response.bodyAsBytes()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TransportException("Connection lost while reading the reply: ${e.message}", retryable = true, cause = e)
        }
        if (!response.status.isSuccess()) {
            val detail = runCatching { WeftCodec.decode(ErrorResponse.serializer(), body, WireFormat.Json) }.getOrNull()
            // Server errors and rate limits may pass; every other 4xx will fail the same way again.
            val status = response.status.value
            val retryable = status >= 500 || status == 408 || status == 429
            throw TransportException("Server answered $status${detail?.let { ": ${it.code}: ${it.message}" }.orEmpty()}", retryable, status = status)
        }
        return try {
            WeftCodec.decode(deserializer, body, format)
        } catch (e: WeftFormatException) {
            throw TransportException("Unreadable reply from the server: ${e.message}", retryable = false, cause = e)
        }
    }

    public companion object {
        /** A client with the plugins this transport needs and conservative timeouts. */
        public fun defaultClient(): HttpClient = HttpClient {
            install(WebSockets)
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000
                requestTimeoutMillis = 30_000
            }
        }
    }
}
