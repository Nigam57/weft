package dev.weft.core

import dev.weft.core.protocol.BlobRef
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Sha256Test {
    @Test
    fun matchesThePublishedTestVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Sha256.hex(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Sha256.hex("abc".encodeToByteArray()))
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            Sha256.hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
        // One million times "a", fed in uneven pieces.
        val digest = Sha256()
        val piece = ByteArray(977) { 'a'.code.toByte() }
        var left = 1_000_000
        while (left > 0) {
            val take = minOf(left, piece.size)
            digest.update(piece, 0, take)
            left -= take
        }
        assertEquals("cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0", digest.hex())
    }

    @Test
    fun feedingInPiecesGivesTheSameHashAsFeedingAtOnce() {
        val random = Random(5)
        repeat(200) {
            val bytes = random.nextBytes(random.nextInt(0, 400))
            val whole = Sha256.hex(bytes)
            val digest = Sha256()
            var at = 0
            while (at < bytes.size) {
                val take = random.nextInt(1, 130).coerceAtMost(bytes.size - at)
                digest.update(bytes, at, take)
                at += take
            }
            assertEquals(whole, digest.hex(), "length ${bytes.size}")
        }
        // Lengths around the block and padding boundaries are where implementations go wrong.
        for (length in listOf(55, 56, 57, 63, 64, 65, 119, 120, 128)) {
            val bytes = ByteArray(length) { it.toByte() }
            assertEquals(Sha256.hex(bytes), Sha256().update(bytes, 0, length / 2).update(bytes, length / 2).hex())
        }
        assertFailsWith<IllegalStateException> { Sha256().apply { digest() }.digest() }
    }

    @Test
    fun aBlobReferenceRoundTripsThroughAFieldValue() {
        val ref = BlobRef(Sha256.hex("photo".encodeToByteArray()), 5, "image/jpeg")
        assertEquals("weft-blob:${ref.hash}:5:image/jpeg", ref.toString())
        assertEquals(ref, BlobRef.parse(ref.toString()))
        assertEquals(ref, BlobRef.parse(ref.toValue()))
        assertEquals(BlobRef(ref.hash, 5), BlobRef.parse("weft-blob:${ref.hash}:5:application/octet-stream"))
        for (bad in listOf(null, "", "hello", "weft-blob:", "weft-blob:abc:5:image/png", "weft-blob:${ref.hash}:x:image/png", "weft-blob:${ref.hash}:-1:image/png", "weft-blob:${ref.hash.uppercase()}:5:image/png")) {
            assertNull(BlobRef.parse(bad), "$bad")
        }
        assertNull(BlobRef.parse(Value.Int64(3)))
        assertTrue(Sha256.isHex(ref.hash) && !Sha256.isHex("../etc/passwd"))
    }
}
