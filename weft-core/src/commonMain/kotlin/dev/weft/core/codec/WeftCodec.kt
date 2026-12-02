package dev.weft.core.codec

import dev.weft.core.EntityState
import dev.weft.core.Op
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json

/** A wire or storage encoding. */
public enum class WireFormat(
    /** The HTTP content type for this format. */
    public val contentType: String,
) {
    /** Human-readable, larger. Good for debugging and for browsers. */
    Json("application/json"),

    /** Compact binary (RFC 8949). */
    Cbor("application/cbor"),
}

/** Thrown when bytes cannot be decoded, or were written by a newer, incompatible format version. */
public class WeftFormatException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Encodes and decodes Weft's data model.
 *
 * Batches of ops are wrapped in a small envelope carrying [FORMAT_VERSION], so a future change to
 * the encoding can be detected instead of being misread. Unknown fields are ignored on decode,
 * which lets older clients read data from newer ones as long as the version is unchanged.
 */
@OptIn(ExperimentalSerializationApi::class)
public object WeftCodec {
    /** Version of the op batch envelope written by this library. */
    public const val FORMAT_VERSION: Int = 1

    /** The JSON configuration used for every Weft payload. */
    public val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
        classDiscriminator = "k"
    }

    /** The CBOR configuration used for every Weft payload. */
    public val cbor: Cbor = Cbor {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    @Serializable
    private class OpBatch(
        @SerialName("v") val version: Int,
        @SerialName("o") val ops: List<Op>,
    )

    /** Encodes [ops] in a versioned envelope. */
    public fun encodeOps(ops: List<Op>, format: WireFormat = WireFormat.Cbor): ByteArray =
        encode(OpBatch.serializer(), OpBatch(FORMAT_VERSION, ops), format)

    /**
     * Decodes a batch written by [encodeOps].
     * @throws WeftFormatException if the bytes are malformed or from an unsupported version.
     */
    public fun decodeOps(bytes: ByteArray, format: WireFormat = WireFormat.Cbor): List<Op> {
        val batch = decode(OpBatch.serializer(), bytes, format)
        if (batch.version != FORMAT_VERSION) {
            throw WeftFormatException("Unsupported op batch version ${batch.version}; this library reads version $FORMAT_VERSION")
        }
        return batch.ops
    }

    /** Encodes one op without an envelope, for storing it as a database row. */
    public fun encodeOp(op: Op, format: WireFormat = WireFormat.Cbor): ByteArray = encode(Op.serializer(), op, format)

    /** Decodes an op written by [encodeOp]. */
    public fun decodeOp(bytes: ByteArray, format: WireFormat = WireFormat.Cbor): Op = decode(Op.serializer(), bytes, format)

    /** Encodes an entity's full CRDT state, for storing it as a database row. */
    public fun encodeState(state: EntityState, format: WireFormat = WireFormat.Cbor): ByteArray =
        encode(EntityState.serializer(), state, format)

    /** Decodes a state written by [encodeState]. */
    public fun decodeState(bytes: ByteArray, format: WireFormat = WireFormat.Cbor): EntityState =
        decode(EntityState.serializer(), bytes, format)

    /** Encodes any serializable protocol message. */
    public fun <T> encode(serializer: SerializationStrategy<T>, value: T, format: WireFormat): ByteArray = when (format) {
        WireFormat.Json -> json.encodeToString(serializer, value).encodeToByteArray()
        WireFormat.Cbor -> cbor.encodeToByteArray(serializer, value)
    }

    /**
     * Decodes any serializable protocol message.
     * @throws WeftFormatException if the bytes are malformed.
     */
    public fun <T> decode(deserializer: DeserializationStrategy<T>, bytes: ByteArray, format: WireFormat): T = try {
        when (format) {
            WireFormat.Json -> json.decodeFromString(deserializer, bytes.decodeToString())
            WireFormat.Cbor -> cbor.decodeFromByteArray(deserializer, bytes)
        }
    } catch (e: SerializationException) {
        throw WeftFormatException("Malformed ${format.name} payload: ${e.message}", e)
    } catch (e: IllegalArgumentException) {
        throw WeftFormatException("Malformed ${format.name} payload: ${e.message}", e)
    }
}
