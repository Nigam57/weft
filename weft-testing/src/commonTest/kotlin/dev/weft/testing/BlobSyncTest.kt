package dev.weft.testing

import dev.weft.core.EntityKey
import dev.weft.core.Sha256
import dev.weft.core.protocol.BlobRef
import dev.weft.engine.BlobCorruptException
import dev.weft.engine.BlobNotFoundException
import dev.weft.engine.BlobSync
import dev.weft.engine.MemoryBlobStorage
import dev.weft.engine.MemoryStore
import dev.weft.engine.SyncEngine
import dev.weft.engine.TransportException
import dev.weft.core.NodeId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class BlobSyncTest {
    private val server = FakeBlobServer()
    private val photo = Random(1).nextBytes(10_000)

    private class Device(server: FakeBlobServer, chunk: Int = 1_000) {
        val storage = MemoryBlobStorage()
        val transport = FakeBlobTransport(server)
        val blobs = BlobSync(storage, transport, chunk)
    }

    @Test
    fun aFileAddedOnOneDeviceCanBeFetchedOnAnother() = runTest {
        val phone = Device(server)
        val laptop = Device(server)
        val ref = phone.blobs.add(photo, "image/jpeg")
        assertEquals(BlobRef(Sha256.hex(photo), 10_000, "image/jpeg"), ref)
        assertTrue(phone.blobs.isLocal(ref))
        assertEquals(1, phone.blobs.pendingUploads())
        assertFailsWith<BlobNotFoundException> { laptop.blobs.fetch(ref) }

        assertEquals(1, phone.blobs.uploadPending())
        assertEquals(0, phone.blobs.pendingUploads())
        assertEquals(setOf(ref.hash), server.blobs)

        assertTrue(!laptop.blobs.isLocal(ref))
        assertContentEquals(photo, laptop.blobs.fetch(ref))
        assertTrue(laptop.blobs.isLocal(ref))
        val downloaded = server.downloadedBytes
        assertContentEquals(photo, laptop.blobs.fetch(ref))
        assertEquals(downloaded, server.downloadedBytes, "the second fetch is served from the device")
    }

    @Test
    fun theSameContentIsUploadedOnce() = runTest {
        val phone = Device(server)
        val laptop = Device(server)
        phone.blobs.add(photo)
        phone.blobs.uploadPending()
        assertEquals(10_000L, server.uploadedBytes)
        // Another device adds the very same file: the server already has it.
        val again = laptop.blobs.add(photo, "image/png")
        assertEquals(Sha256.hex(photo), again.hash)
        laptop.blobs.uploadPending()
        assertEquals(10_000L, server.uploadedBytes, "not a byte more")
        assertEquals(0, laptop.blobs.pendingUploads())
    }

    @Test
    fun anInterruptedUploadCarriesOnWhereItStopped() = runTest {
        val phone = Device(server)
        val ref = phone.blobs.add(photo)
        // The status request and four pieces get through, then the connection drops.
        phone.transport.failAfterCalls = 5
        assertFailsWith<TransportException> { phone.blobs.uploadPending() }
        assertEquals(4_000L, server.uploadedBytes)
        assertEquals(1, phone.blobs.pendingUploads(), "still waiting")
        assertTrue(server.blobs.isEmpty(), "an unfinished upload is not offered to anyone")
        assertFailsWith<BlobNotFoundException> { Device(server).blobs.fetch(ref) }

        phone.transport.failAfterCalls = null
        assertEquals(1, phone.blobs.uploadPending())
        assertEquals(10_000L, server.uploadedBytes, "only the remaining six pieces were sent")
        assertContentEquals(photo, Device(server).blobs.fetch(ref))
    }

    @Test
    fun anInterruptedDownloadCarriesOnWhereItStopped() = runTest {
        val phone = Device(server)
        val ref = phone.blobs.add(photo)
        phone.blobs.uploadPending()

        val laptop = Device(server, chunk = 1_500)
        laptop.transport.failAfterCalls = 3
        assertFailsWith<TransportException> { laptop.blobs.fetch(ref) }
        assertEquals(4_500L, laptop.storage.partialSize(ref.hash))
        assertTrue(!laptop.blobs.isLocal(ref), "a partial download is never shown as the file")

        laptop.transport.failAfterCalls = null
        assertContentEquals(photo, laptop.blobs.fetch(ref))
        assertEquals(10_000L, server.downloadedBytes, "every byte was downloaded exactly once")
        assertEquals(0L, laptop.storage.partialSize(ref.hash))
    }

    @Test
    fun bytesThatDoNotMatchTheHashAreNeverKept() = runTest {
        val phone = Device(server)
        val ref = phone.blobs.add(photo)
        phone.blobs.uploadPending()
        server.corrupt(ref.hash, photo.copyOf().also { it[5_000] = (it[5_000] + 1).toByte() })

        val laptop = Device(server)
        assertFailsWith<BlobCorruptException> { laptop.blobs.fetch(ref) }
        assertTrue(!laptop.blobs.isLocal(ref))
        assertEquals(0L, laptop.storage.partialSize(ref.hash), "the bad download was thrown away")
        // A server copy that is too short is reported too, instead of looping for ever.
        server.corrupt(ref.hash, photo.copyOf(3_000))
        assertFailsWith<BlobCorruptException> { laptop.blobs.fetch(ref) }
    }

    @Test
    fun leftoversOnTheServerDoNotSpoilAnUpload() = runTest {
        val phone = Device(server)
        val ref = phone.blobs.add(photo)
        // Same length as the real file, wrong content: completing fails, the server discards it, and everything is sent again.
        server.leavePartial(ref.hash, ByteArray(10_000))
        assertEquals(1, phone.blobs.uploadPending())
        assertContentEquals(photo, Device(server).blobs.fetch(ref))

        // Longer than the real file: discarded up front.
        val other = phone.blobs.add(Random(2).nextBytes(500))
        server.leavePartial(other.hash, ByteArray(900))
        assertEquals(1, phone.blobs.uploadPending())
        assertEquals(500, Device(server).blobs.fetch(other).size)
    }

    @Test
    fun emptyAndTinyFilesWork() = runTest {
        val phone = Device(server)
        val empty = phone.blobs.add(ByteArray(0))
        val one = phone.blobs.add(byteArrayOf(7))
        assertEquals(2, phone.blobs.uploadPending())
        val laptop = Device(server)
        assertEquals(0, laptop.blobs.fetch(empty).size)
        assertContentEquals(byteArrayOf(7), laptop.blobs.fetch(one))
        laptop.storage.delete(one.hash)
        assertNull(laptop.storage.size(one.hash))
    }

    @Test
    fun aSyncRoundUploadsFilesBeforeTheOpsThatMentionThem() = runTest {
        val ops = FakeServer()
        val card = EntityKey("cards", "c1")
        val phone = Device(server)
        val phoneStore = MemoryStore(NodeId("phone"))
        val phoneEngine = SyncEngine(phoneStore, FakeTransport(ops), blobs = phone.blobs)
        val laptop = Device(server)
        val laptopStore = MemoryStore(NodeId("laptop"))
        val laptopEngine = SyncEngine(laptopStore, FakeTransport(ops), blobs = laptop.blobs)

        val ref = phone.blobs.add(photo, "image/jpeg")
        phoneStore.write { set(card, "photo", ref.toValue()) }

        // The file cannot be uploaded, so the round stops before pushing the reference.
        phone.transport.failAfterCalls = 2
        assertFailsWith<TransportException> { phoneEngine.syncOnce() }
        assertEquals(0L, ops.seq, "no op went up")
        assertEquals(1, phoneStore.pendingCount.first())
        laptopEngine.syncOnce()
        assertNull(laptopStore.get(card), "the other device has not heard of the card, so it cannot ask for a file that is not there")

        phone.transport.failAfterCalls = null
        phoneEngine.syncOnce()
        laptopEngine.syncOnce()
        val received = BlobRef.parse(laptopStore.get(card)?.get("photo"))
        assertEquals(ref, received)
        assertContentEquals(photo, laptop.blobs.fetch(received!!))
    }
}
