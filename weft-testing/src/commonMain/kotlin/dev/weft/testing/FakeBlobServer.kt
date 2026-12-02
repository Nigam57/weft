package dev.weft.testing

import dev.weft.core.Sha256
import dev.weft.core.protocol.BlobStatus
import dev.weft.engine.BlobCorruptException
import dev.weft.engine.BlobNotFoundException
import dev.weft.engine.BlobTransport
import dev.weft.engine.TransportException

/** An in-memory blob server with the same observable behaviour as the one in `weft-server`. */
public class FakeBlobServer {
    private val complete = HashMap<String, ByteArray>()
    private val partial = HashMap<String, ByteArray>()

    /** Total bytes accepted by [upload], for checking that a resumed upload did not start again. */
    public var uploadedBytes: Long = 0
        private set

    /** Total bytes handed out by [download]. */
    public var downloadedBytes: Long = 0
        private set

    /** The hashes of the complete blobs. */
    public val blobs: Set<String> get() = complete.keys.toSet()

    public fun status(hash: String): BlobStatus =
        complete[hash]?.let { BlobStatus(it.size.toLong(), true) } ?: BlobStatus(partial[hash]?.size?.toLong() ?: 0L, false)

    public fun upload(hash: String, offset: Long, bytes: ByteArray): BlobStatus {
        val current = status(hash)
        if (current.complete || current.received != offset) return current
        partial[hash] = (partial[hash] ?: ByteArray(0)) + bytes
        uploadedBytes += bytes.size
        return status(hash)
    }

    public fun complete(hash: String): BlobStatus {
        complete[hash]?.let { return BlobStatus(it.size.toLong(), true) }
        val bytes = partial.remove(hash) ?: ByteArray(0)
        if (Sha256.hex(bytes) != hash) throw BlobCorruptException(hash, "The uploaded bytes do not match blob $hash")
        complete[hash] = bytes
        return BlobStatus(bytes.size.toLong(), true)
    }

    public fun discard(hash: String) {
        partial.remove(hash)
    }

    public fun download(hash: String, offset: Long, length: Int): ByteArray {
        val bytes = complete[hash] ?: throw BlobNotFoundException(hash)
        val from = offset.coerceIn(0, bytes.size.toLong()).toInt()
        return bytes.copyOfRange(from, minOf(bytes.size, from + length.coerceAtLeast(0))).also { downloadedBytes += it.size }
    }

    /** Puts [bytes] into the unfinished upload of [hash], as an interrupted or foreign upload would have. */
    public fun leavePartial(hash: String, bytes: ByteArray) {
        partial[hash] = bytes
    }

    /** Replaces the stored content of [hash], to imitate a server that returns the wrong bytes. */
    public fun corrupt(hash: String, bytes: ByteArray) {
        complete[hash] = bytes
    }
}

/**
 * A [BlobTransport] to a [FakeBlobServer] over a connection that can be told to break.
 *
 * @property failAfterCalls when not null, the transport lets this many more calls through and
 *   then fails every call until it is set again. Zero fails at once.
 */
public class FakeBlobTransport(private val server: FakeBlobServer, public var failAfterCalls: Int? = null) : BlobTransport {
    /** Calls that reached the server. */
    public var calls: Int = 0
        private set

    private fun <R> exchange(block: () -> R): R {
        failAfterCalls?.let { left ->
            if (left <= 0) throw TransportException("Connection lost", retryable = true)
            failAfterCalls = left - 1
        }
        calls++
        return block()
    }

    override suspend fun status(hash: String): BlobStatus = exchange { server.status(hash) }

    override suspend fun upload(hash: String, offset: Long, bytes: ByteArray): BlobStatus = exchange { server.upload(hash, offset, bytes) }

    override suspend fun complete(hash: String): BlobStatus = exchange { server.complete(hash) }

    override suspend fun discard(hash: String): Unit = exchange { server.discard(hash) }

    override suspend fun download(hash: String, offset: Long, length: Int): ByteArray = exchange { server.download(hash, offset, length) }
}
