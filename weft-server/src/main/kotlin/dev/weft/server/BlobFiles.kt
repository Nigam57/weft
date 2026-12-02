package dev.weft.server

import dev.weft.core.Sha256
import dev.weft.core.protocol.BlobStatus
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The server's blob store: one file per blob in [directory], named by the SHA-256 of its content.
 *
 * An upload collects in `<hash>.part` until the client asks for it to be completed; only then,
 * and only if the bytes hash to the name, does it become `<hash>`. So a file under a blob's name
 * is always whole and always what its name says, whatever was interrupted on the way.
 *
 * @param maxBlobBytes the largest blob accepted.
 */
public class BlobFiles(private val directory: File, public val maxBlobBytes: Long = DEFAULT_MAX_BLOB_BYTES) {
    private val lock = Any()

    init {
        directory.mkdirs()
        require(directory.isDirectory) { "Cannot create blob directory $directory" }
    }

    /** The outcome of [append]. */
    public sealed interface Appended {
        /** The bytes were stored; [status] is what the server holds now. */
        public data class Stored(val status: BlobStatus) : Appended

        /** Nothing was stored: the server holds a different amount than the offset sent. */
        public data class WrongOffset(val status: BlobStatus) : Appended

        /** Nothing was stored: the blob would exceed [maxBlobBytes]. */
        public data object TooLarge : Appended
    }

    private fun file(hash: String, suffix: String = ""): File {
        require(Sha256.isHex(hash)) { "Not a blob hash" }
        return File(directory, hash + suffix)
    }

    /** How much of blob [hash] is here. */
    public fun status(hash: String): BlobStatus = synchronized(lock) {
        val whole = file(hash)
        if (whole.isFile) BlobStatus(whole.length(), complete = true)
        else BlobStatus(file(hash, ".part").let { if (it.isFile) it.length() else 0L }, complete = false)
    }

    /** Adds [bytes] to the upload of [hash] if it currently holds exactly [offset] bytes. */
    public fun append(hash: String, offset: Long, bytes: ByteArray): Appended = synchronized(lock) {
        val current = status(hash)
        when {
            // Sending part of a blob that is already here is a harmless repeat.
            current.complete -> Appended.Stored(current)
            current.received != offset -> Appended.WrongOffset(current)
            offset + bytes.size > maxBlobBytes -> Appended.TooLarge
            else -> {
                FileOutputStream(file(hash, ".part"), true).use { it.write(bytes) }
                Appended.Stored(BlobStatus(offset + bytes.size, complete = false))
            }
        }
    }

    /**
     * Verifies the uploaded bytes of [hash] and, if they match, makes the blob available.
     * Returns null, and discards the upload, if they do not hash to [hash].
     */
    public fun complete(hash: String): BlobStatus? = synchronized(lock) {
        val whole = file(hash)
        if (whole.isFile) return@synchronized BlobStatus(whole.length(), complete = true)
        val part = file(hash, ".part")
        val digest = Sha256()
        if (part.isFile) {
            part.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
        }
        if (digest.hex() != hash) {
            part.delete()
            return@synchronized null
        }
        // An empty blob has no part file; create it so that it can be moved into place.
        if (!part.isFile) part.createNewFile()
        Files.move(part.toPath(), whole.toPath(), StandardCopyOption.ATOMIC_MOVE)
        BlobStatus(whole.length(), complete = true)
    }

    /** Throws away an unfinished upload of [hash]. A complete blob is left alone. */
    public fun discard(hash: String): BlobStatus = synchronized(lock) {
        file(hash, ".part").delete()
        status(hash)
    }

    /** Reads up to [length] bytes of complete blob [hash] from [offset], or returns null if the blob is not here. */
    public fun read(hash: String, offset: Long, length: Int): ByteArray? = synchronized(lock) {
        val whole = file(hash)
        if (!whole.isFile) return@synchronized null
        RandomAccessFile(whole, "r").use { input ->
            val from = offset.coerceIn(0, input.length())
            val bytes = ByteArray(minOf(length.toLong().coerceAtLeast(0), input.length() - from).toInt())
            input.seek(from)
            input.readFully(bytes)
            bytes
        }
    }

    public companion object {
        /** 100 MB. */
        public const val DEFAULT_MAX_BLOB_BYTES: Long = 100L * 1024 * 1024
    }
}
