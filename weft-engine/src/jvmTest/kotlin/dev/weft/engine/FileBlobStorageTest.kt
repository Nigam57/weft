package dev.weft.engine

import dev.weft.core.Sha256
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class FileBlobStorageTest {
    private val directory = Files.createTempDirectory("weft-blobs").toFile().also { it.deleteOnExit() }
    private val bytes = Random(3).nextBytes(70_000)
    private val hash = Sha256.hex(bytes)

    @Test
    fun ourSha256AgreesWithTheJdks() {
        val random = Random(9)
        repeat(300) {
            val data = random.nextBytes(random.nextInt(0, 3_000))
            val expected = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            assertEquals(expected, Sha256.hex(data))
        }
    }

    @Test
    fun blobsAndUnfinishedTransfersSurviveARestart(): Unit = runBlocking {
        val first = FileBlobStorage(directory)
        first.store(hash, bytes)
        first.setPendingUpload(hash, true)
        val other = Sha256.hex(byteArrayOf(1, 2, 3))
        first.appendPartial(other, byteArrayOf(1, 2))

        val second = FileBlobStorage(directory)
        assertEquals(70_000L, second.size(hash))
        assertContentEquals(bytes.copyOfRange(69_990, 70_000), second.read(hash, 69_990, 500), "a read past the end stops at the end")
        assertContentEquals(bytes.copyOfRange(10, 20), second.read(hash, 10, 10))
        assertEquals(listOf(hash), second.pendingUploads())
        assertEquals(2L, second.partialSize(other))
        assertNull(second.size(other), "a partial download is not a blob")

        second.appendPartial(other, byteArrayOf(3))
        assertTrue(second.commitPartial(other))
        assertContentEquals(byteArrayOf(1, 2, 3), second.read(other, 0, 10))
        assertEquals(0L, second.partialSize(other))

        second.setPendingUpload(hash, false)
        assertTrue(second.pendingUploads().isEmpty())
        second.delete(hash)
        assertNull(FileBlobStorage(directory).size(hash))
    }

    @Test
    fun aDownloadThatDoesNotMatchItsNameIsDiscarded(): Unit = runBlocking {
        val storage = FileBlobStorage(directory)
        storage.appendPartial(hash, bytes.copyOf(100))
        assertTrue(!storage.commitPartial(hash))
        assertEquals(0L, storage.partialSize(hash))
        assertNull(storage.size(hash))
        assertTrue(!storage.commitPartial(hash), "nothing to commit")
        assertFailsWith<IllegalArgumentException> { storage.size("../../etc/passwd") }
    }

    @Test
    fun aRealFileStoreWorksWithBlobSync(): Unit = runBlocking {
        // The same flow as the in-memory tests, but through files and a transport that only stores.
        val held = HashMap<String, ByteArray>()
        val transport = object : BlobTransport {
            override suspend fun status(hash: String) = dev.weft.core.protocol.BlobStatus(held[hash]?.size?.toLong() ?: 0, complete = false)
            override suspend fun upload(hash: String, offset: Long, bytes: ByteArray): dev.weft.core.protocol.BlobStatus {
                held[hash] = (held[hash] ?: ByteArray(0)) + bytes
                return status(hash)
            }
            override suspend fun complete(hash: String) = dev.weft.core.protocol.BlobStatus(held.getValue(hash).size.toLong(), complete = true)
            override suspend fun discard(hash: String) { held.remove(hash) }
            override suspend fun download(hash: String, offset: Long, length: Int): ByteArray =
                held.getValue(hash).let { it.copyOfRange(offset.toInt(), minOf(it.size, offset.toInt() + length)) }
        }
        val sender = BlobSync(FileBlobStorage(directory), transport, chunkBytes = 16_384)
        val ref = sender.add(bytes, "application/pdf")
        assertEquals(1, sender.uploadPending())
        val receiver = BlobSync(FileBlobStorage(Files.createTempDirectory("weft-blobs-2").toFile()), transport, chunkBytes = 9_000)
        assertContentEquals(bytes, receiver.fetch(ref))
    }
}
