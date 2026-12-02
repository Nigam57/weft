package dev.weft.transport.ktor

import dev.weft.core.codec.WeftCodec
import dev.weft.core.protocol.BlobStatus
import dev.weft.core.protocol.ErrorResponse
import dev.weft.engine.BlobCorruptException
import dev.weft.engine.BlobNotFoundException
import dev.weft.engine.BlobTransport
import dev.weft.engine.TransportException
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException

/**
 * Moves blobs to and from a Weft server over HTTP. Works on Android, Desktop and in browsers.
 *
 * @param baseUrl the server's address, such as `https://sync.example.com`.
 * @param token the bearer token.
 * @param client the HTTP client to use; share one with [KtorTransport] if you like.
 */
public class KtorBlobTransport(
    baseUrl: String,
    private val token: String,
    private val client: HttpClient = KtorTransport.defaultClient(),
) : BlobTransport, AutoCloseable {

    private val base = baseUrl.trimEnd('/')

    override suspend fun status(hash: String): BlobStatus = decode(call { client.get("$base/v1/blobs/$hash/status") { auth() } })

    override suspend fun upload(hash: String, offset: Long, bytes: ByteArray): BlobStatus {
        val response = call(accept = setOf(409)) {
            client.put("$base/v1/blobs/$hash") {
                auth()
                parameter("offset", offset)
                contentType(ContentType.Application.OctetStream)
                setBody(bytes)
            }
        }
        // 409 means "I hold a different amount"; its body says how much, which is all the caller needs.
        return decode(response)
    }

    override suspend fun complete(hash: String): BlobStatus {
        val response = call(accept = setOf(422)) { client.post("$base/v1/blobs/$hash/complete") { auth() } }
        if (response.first == 422) throw BlobCorruptException(hash, "The server received bytes that do not match blob $hash and discarded them")
        return decode(response)
    }

    override suspend fun discard(hash: String) {
        call { client.delete("$base/v1/blobs/$hash/partial") { auth() } }
    }

    override suspend fun download(hash: String, offset: Long, length: Int): ByteArray {
        val response = call(accept = setOf(404)) {
            client.get("$base/v1/blobs/$hash") {
                auth()
                parameter("offset", offset)
                parameter("length", length)
            }
        }
        if (response.first == 404) throw BlobNotFoundException(hash)
        return response.second
    }

    /** Closes the underlying HTTP client. */
    override fun close() {
        client.close()
    }

    private fun io.ktor.client.request.HttpRequestBuilder.auth() {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

    private fun decode(response: Pair<Int, ByteArray>): BlobStatus = try {
        WeftCodec.json.decodeFromString(BlobStatus.serializer(), response.second.decodeToString())
    } catch (e: Exception) {
        throw TransportException("Unreadable reply from the server: ${e.message}", retryable = false, cause = e)
    }

    /** Performs a request and returns its status and body. Statuses outside 2xx and [accept] become exceptions. */
    private suspend fun call(accept: Set<Int> = emptySet(), request: suspend () -> HttpResponse): Pair<Int, ByteArray> {
        val response = try {
            request()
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
        val status = response.status.value
        if (!response.status.isSuccess() && status !in accept) {
            val detail = runCatching { WeftCodec.json.decodeFromString(ErrorResponse.serializer(), body.decodeToString()) }.getOrNull()
            val retryable = status >= 500 || status == 408 || status == 429
            throw TransportException("Server answered $status${detail?.let { ": ${it.code}: ${it.message}" }.orEmpty()}", retryable, status = status)
        }
        return status to body
    }
}
