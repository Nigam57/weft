package dev.weft.engine

import dev.weft.core.Sha256
import dev.weft.core.protocol.BlobRef
import dev.weft.core.protocol.BlobStatus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The server does not have the blob. It was never uploaded, or its upload has not finished. */
public class BlobNotFoundException(public val hash: String) : Exception("Blob $hash is not on the server")

/** Bytes arrived that do not hash to the blob's name. They were discarded; nothing corrupt is ever stored. */
public class BlobCorruptException(public val hash: String, message: String) : Exception(message)

/**
 * Where a device keeps blobs: complete ones, downloads in progress, and the list of blobs it
 * still has to upload. Implementations: [MemoryBlobStorage] everywhere, and `FileBlobStorage` on
 * Android and the JVM.
 */
public interface BlobStorage {
    /** The size of complete blob [hash], or null if this device does not have it. */
    public suspend fun size(hash: String): Long?

    /** Reads up to [length] bytes of complete blob [hash] starting at [offset]. */
    public suspend fun read(hash: String, offset: Long, length: Int): ByteArray

    /** Stores [bytes] as complete blob [hash]. The caller vouches that the hash matches. */
    public suspend fun store(hash: String, bytes: ByteArray)

    /** Removes blob [hash], any partial download of it, and its upload mark. */
    public suspend fun delete(hash: String)

    /** How many bytes of blob [hash] have been downloaded so far. */
    public suspend fun partialSize(hash: String): Long

    /** Appends [bytes] to the partial download of blob [hash]. */
    public suspend fun appendPartial(hash: String, bytes: ByteArray)

    /**
     * Turns the partial download of [hash] into a complete blob if its content hashes to [hash].
     * Otherwise discards it and returns false.
     */
    public suspend fun commitPartial(hash: String): Boolean

    /** The blobs added on this device that the server has not confirmed yet, oldest first. */
    public suspend fun pendingUploads(): List<String>

    /** Marks blob [hash] as waiting ([pending] true) or no longer waiting to be uploaded. */
    public suspend fun setPendingUpload(hash: String, pending: Boolean)
}

/** A [BlobStorage] that lives in memory. For tests, small data and browsers. */
public class MemoryBlobStorage : BlobStorage {
    private val mutex = Mutex()
    private val complete = HashMap<String, ByteArray>()
    private val partial = HashMap<String, ByteArray>()
    private val uploads = LinkedHashSet<String>()

    override suspend fun size(hash: String): Long? = mutex.withLock { complete[hash]?.size?.toLong() }

    override suspend fun read(hash: String, offset: Long, length: Int): ByteArray = mutex.withLock {
        val bytes = complete[hash] ?: throw NoSuchElementException("No blob $hash")
        val from = offset.coerceIn(0, bytes.size.toLong()).toInt()
        bytes.copyOfRange(from, minOf(bytes.size.toLong(), from.toLong() + length.coerceAtLeast(0)).toInt())
    }

    override suspend fun store(hash: String, bytes: ByteArray): Unit = mutex.withLock { complete[hash] = bytes.copyOf() }

    override suspend fun delete(hash: String): Unit = mutex.withLock {
        complete.remove(hash); partial.remove(hash); uploads.remove(hash)
    }

    override suspend fun partialSize(hash: String): Long = mutex.withLock { partial[hash]?.size?.toLong() ?: 0L }

    override suspend fun appendPartial(hash: String, bytes: ByteArray): Unit = mutex.withLock {
        partial[hash] = (partial[hash] ?: ByteArray(0)) + bytes
    }

    override suspend fun commitPartial(hash: String): Boolean = mutex.withLock {
        val bytes = partial.remove(hash) ?: return@withLock false
        if (Sha256.hex(bytes) != hash) return@withLock false
        complete[hash] = bytes
        true
    }

    override suspend fun pendingUploads(): List<String> = mutex.withLock { uploads.toList() }

    override suspend fun setPendingUpload(hash: String, pending: Boolean): Unit = mutex.withLock {
        if (pending) uploads += hash else uploads -= hash
    }
}

/**
 * How blobs reach the server. Every method may throw [TransportException]; all of them are safe
 * to repeat, which is what makes an interrupted transfer resumable.
 */
public interface BlobTransport {
    /** How much of blob [hash] the server holds. */
    public suspend fun status(hash: String): BlobStatus

    /**
     * Sends [bytes] as the part of blob [hash] that starts at [offset], and returns what the
     * server holds afterwards. If the server holds a different amount than [offset], it stores
     * nothing and reports where it stands, so the sender can carry on from there.
     */
    public suspend fun upload(hash: String, offset: Long, bytes: ByteArray): BlobStatus

    /**
     * Asks the server to verify and keep the uploaded blob.
     * @throws BlobCorruptException if the bytes do not hash to [hash]; the server has discarded them.
     */
    public suspend fun complete(hash: String): BlobStatus

    /** Discards whatever the server holds of an unfinished upload of [hash]. */
    public suspend fun discard(hash: String)

    /**
     * Reads up to [length] bytes of blob [hash] starting at [offset].
     * @throws BlobNotFoundException if the server does not have the complete blob.
     */
    public suspend fun download(hash: String, offset: Long, length: Int): ByteArray
}

/**
 * Stores files next to synced data and moves their bytes to and from the server.
 *
 * ```
 * val photo = blobs.add(jpegBytes, "image/jpeg")       // stored locally, queued for upload
 * cards.setPhoto(cardId, photo.toString())             // the reference syncs like any column
 * ...
 * val ref = BlobRef.parse(card.photo)                  // on another device
 * val bytes = blobs.fetch(ref)                         // downloaded on first use, then local
 * ```
 *
 * Pass it to [SyncEngine] and every sync round uploads waiting blobs before it pushes ops, so a
 * reference never reaches another device before the server has the file. Downloads happen only
 * when something asks ([fetch]): a device does not need every attachment to show a list.
 *
 * Transfers go in pieces of [chunkBytes] and resume where they stopped: an upload first asks the
 * server how much it has, a download continues after the bytes already on the device. A finished
 * transfer is checked against the blob's hash on the receiving side before it counts.
 *
 * The whole content passes through memory in [add] and [fetch], so this suits photos and
 * documents rather than video. [BlobStorage.read] reads a stored blob piecewise.
 */
public class BlobSync(
    private val storage: BlobStorage,
    private val transport: BlobTransport,
    private val chunkBytes: Int = DEFAULT_CHUNK_BYTES,
) {
    private val uploading = Mutex()

    init {
        require(chunkBytes > 0) { "chunkBytes must be positive" }
    }

    /** Stores [bytes] on this device, queues them for upload, and returns the reference to write into your data. */
    public suspend fun add(bytes: ByteArray, mediaType: String = BlobRef.DEFAULT_MEDIA_TYPE): BlobRef {
        val ref = BlobRef(Sha256.hex(bytes), bytes.size.toLong(), mediaType)
        if (storage.size(ref.hash) == null) storage.store(ref.hash, bytes)
        storage.setPendingUpload(ref.hash, true)
        return ref
    }

    /** True if this device holds the content of [ref] and [fetch] will not need the network. */
    public suspend fun isLocal(ref: BlobRef): Boolean = storage.size(ref.hash) != null

    /** The blobs still waiting to be uploaded. */
    public suspend fun pendingUploads(): Int = storage.pendingUploads().size

    /**
     * Uploads every waiting blob and returns how many were confirmed. Stops at the first failure
     * by throwing; what was sent stays on the server, and the next call carries on from there.
     */
    public suspend fun uploadPending(): Int = uploading.withLock {
        var done = 0
        for (hash in storage.pendingUploads()) {
            val size = storage.size(hash)
            if (size != null) upload(hash, size)
            storage.setPendingUpload(hash, false)
            done++
        }
        done
    }

    /**
     * The content of [ref]: from this device if it is here, otherwise downloaded (continuing any
     * earlier attempt), verified, kept, and returned.
     *
     * @throws BlobNotFoundException if the server does not have it (yet).
     * @throws BlobCorruptException if what arrived does not match the reference.
     * @throws TransportException if the server could not be reached.
     */
    public suspend fun fetch(ref: BlobRef): ByteArray {
        download(ref)
        val size = storage.size(ref.hash) ?: throw BlobNotFoundException(ref.hash)
        require(size <= Int.MAX_VALUE) { "Blob ${ref.hash} is too large to return as one array; read it in pieces from the storage" }
        return storage.read(ref.hash, 0, size.toInt())
    }

    /** Makes sure the content of [ref] is on this device, downloading whatever is missing. */
    public suspend fun download(ref: BlobRef) {
        if (storage.size(ref.hash) != null) return
        while (true) {
            val have = storage.partialSize(ref.hash)
            if (have >= ref.size) break
            val wanted = minOf(chunkBytes.toLong(), ref.size - have).toInt()
            val bytes = transport.download(ref.hash, have, wanted)
            if (bytes.isEmpty()) throw BlobCorruptException(ref.hash, "The server's copy of blob ${ref.hash} is shorter than ${ref.size} bytes")
            storage.appendPartial(ref.hash, bytes)
        }
        if (!storage.commitPartial(ref.hash)) {
            // Covers an empty blob too: nothing was appended, so there is nothing to commit.
            if (ref.size == 0L && Sha256.hex(ByteArray(0)) == ref.hash) {
                storage.store(ref.hash, ByteArray(0))
                return
            }
            throw BlobCorruptException(ref.hash, "Downloaded bytes do not match blob ${ref.hash}; they were discarded")
        }
    }

    private suspend fun upload(hash: String, size: Long) {
        var attempts = 0
        var status = transport.status(hash)
        while (!status.complete) {
            status = when {
                status.received > size -> {
                    // The server holds more than the whole blob: leftovers of something else. Start over.
                    transport.discard(hash)
                    BlobStatus(0, false)
                }
                status.received == size -> try {
                    transport.complete(hash)
                } catch (e: BlobCorruptException) {
                    // What the server collected was wrong (an earlier, different upload under this
                    // name was mixed in). It has thrown it away; send everything once more.
                    if (++attempts > 1) throw e
                    BlobStatus(0, false)
                }
                else -> {
                    val chunk = storage.read(hash, status.received, minOf(chunkBytes.toLong(), size - status.received).toInt())
                    transport.upload(hash, status.received, chunk)
                }
            }
        }
    }

    public companion object {
        /** 256 KiB: small enough to lose little when a connection drops, large enough to be quick. */
        public const val DEFAULT_CHUNK_BYTES: Int = 256 * 1024
    }
}
