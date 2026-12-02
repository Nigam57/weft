package dev.weft.core.protocol

import dev.weft.core.Sha256
import dev.weft.core.Value
import dev.weft.core.textOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A reference to a file ("blob") that is stored and transferred apart from the data that mentions
 * it. The reference is small and syncs like any other value; the bytes travel separately, in
 * resumable pieces, and only to the devices that ask for them.
 *
 * A blob is named by the SHA-256 of its content. So the same file is stored once however many
 * rows mention it, a transfer can be checked when it completes, and a blob never changes: to
 * replace a picture, store the new one and write its reference.
 *
 * @property hash SHA-256 of the content, as 64 lowercase hex digits.
 * @property size length of the content in bytes.
 * @property mediaType what the content is, for whoever displays it.
 */
public data class BlobRef(
    public val hash: String,
    public val size: Long,
    public val mediaType: String = DEFAULT_MEDIA_TYPE,
) {
    init {
        require(Sha256.isHex(hash)) { "hash must be 64 lowercase hex digits" }
        require(size >= 0) { "size must not be negative" }
        require(mediaType.isNotEmpty() && ' ' !in mediaType && ';' !in mediaType) { "mediaType must be a bare type such as image/png" }
    }

    /** The reference as text, for storing in a field or a Room column: `weft-blob:<hash>:<size>:<type>`. */
    override fun toString(): String = "$PREFIX$hash:$size:$mediaType"

    /** The reference as a field value. */
    public fun toValue(): Value = Value.Text(toString())

    public companion object {
        public const val DEFAULT_MEDIA_TYPE: String = "application/octet-stream"
        private const val PREFIX = "weft-blob:"

        /** Reads a reference written by [toString], or returns null if [text] is not one. */
        public fun parse(text: String?): BlobRef? {
            if (text == null || !text.startsWith(PREFIX)) return null
            val parts = text.substring(PREFIX.length).split(':', limit = 3)
            if (parts.size != 3) return null
            val size = parts[1].toLongOrNull() ?: return null
            return try { BlobRef(parts[0], size, parts[2]) } catch (_: IllegalArgumentException) { null }
        }

        /** Reads a reference from a field value, or returns null if the value is not one. */
        public fun parse(value: Value?): BlobRef? = parse(value?.textOrNull)
    }
}

/** How much of a blob the server holds. */
@Serializable
public data class BlobStatus(
    /** Bytes received so far. For a complete blob, its size. */
    @SerialName("r") public val received: Long,
    /** True once the whole blob has arrived and its hash has been verified. */
    @SerialName("c") public val complete: Boolean,
)
