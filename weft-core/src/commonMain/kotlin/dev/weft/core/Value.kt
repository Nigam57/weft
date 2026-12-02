package dev.weft.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double

/**
 * A scalar that can be stored in a synced field, set or counter.
 *
 * The set of types is deliberately the set SQLite can store natively. Enums travel as [Text] and
 * timestamps as [Int64], which keeps every platform's encoding identical.
 *
 * Values have a total order ([compareTo]) that is the same on every platform. Merges use it only
 * as a last-resort tie-break, so that the result never depends on the order values arrived in.
 */
@Serializable
public sealed interface Value : Comparable<Value> {

    /** The absence of a value (SQL `NULL`). */
    @Serializable
    @SerialName("n")
    public data object Null : Value

    /** A boolean. */
    @Serializable
    @SerialName("b")
    public data class Bool(public val value: Boolean) : Value

    /** A 64-bit integer. Also used for timestamps. */
    @Serializable
    @SerialName("i")
    public data class Int64(public val value: Long) : Value

    /** A 64-bit float. */
    @Serializable
    @SerialName("r")
    public data class Real(
        @Serializable(with = ExactDoubleSerializer::class) public val value: Double,
    ) : Value

    /** A string. Also used for enums. */
    @Serializable
    @SerialName("t")
    public data class Text(public val value: String) : Value

    /** A byte string. Compared and hashed by content. */
    @Serializable
    @SerialName("x")
    public class Bytes(private val bytes: ByteArray) : Value {
        /** Number of bytes. */
        public val size: Int get() = bytes.size

        /** Returns a copy of the content. */
        public fun toByteArray(): ByteArray = bytes.copyOf()

        internal fun compareContent(other: Bytes): Int {
            val shared = minOf(bytes.size, other.bytes.size)
            for (i in 0 until shared) {
                val diff = (bytes[i].toInt() and 0xFF) - (other.bytes[i].toInt() and 0xFF)
                if (diff != 0) return diff
            }
            return bytes.size - other.bytes.size
        }

        override fun equals(other: Any?): Boolean = other is Bytes && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Bytes(size=${bytes.size})"
    }

    override fun compareTo(other: Value): Int {
        val byType = rank().compareTo(other.rank())
        if (byType != 0) return byType
        return when (this) {
            Null -> 0
            is Bool -> value.compareTo((other as Bool).value)
            is Int64 -> value.compareTo((other as Int64).value)
            is Real -> value.compareTo((other as Real).value)
            is Text -> value.compareTo((other as Text).value)
            is Bytes -> compareContent(other as Bytes)
        }
    }

    public companion object {
        /** Wraps a nullable string. */
        public fun of(value: String?): Value = if (value == null) Null else Text(value)

        /** Wraps a nullable long. */
        public fun of(value: Long?): Value = if (value == null) Null else Int64(value)

        /** Wraps a nullable int. */
        public fun of(value: Int?): Value = if (value == null) Null else Int64(value.toLong())

        /** Wraps a nullable double. */
        public fun of(value: Double?): Value = if (value == null) Null else Real(value)

        /** Wraps a nullable boolean. */
        public fun of(value: Boolean?): Value = if (value == null) Null else Bool(value)

        /** Wraps a nullable byte array. The array is copied. */
        public fun of(value: ByteArray?): Value = if (value == null) Null else Bytes(value.copyOf())
    }
}

private fun Value.rank(): Int = when (this) {
    Value.Null -> 0
    is Value.Bool -> 1
    is Value.Int64 -> 2
    is Value.Real -> 3
    is Value.Text -> 4
    is Value.Bytes -> 5
}

/** The string content, or null if this is not a [Value.Text]. */
public val Value.textOrNull: String? get() = (this as? Value.Text)?.value

/** The integer content, or null if this is not a [Value.Int64]. */
public val Value.longOrNull: Long? get() = (this as? Value.Int64)?.value

/** The float content, or null if this is not a [Value.Real]. */
public val Value.doubleOrNull: Double? get() = (this as? Value.Real)?.value

/** The boolean content, or null if this is not a [Value.Bool]. */
public val Value.booleanOrNull: Boolean? get() = (this as? Value.Bool)?.value

/**
 * Serializes a double so that every platform reads back exactly the bits that were written.
 *
 * Binary formats already do. In JSON a double is decimal text, and not every platform converts
 * the extremes of the range to text and back without changing the last bit, which would let two
 * replicas hold different values for the same write. So in JSON the value travels as the 16 hex
 * digits of its IEEE 754 bits, in a string. A plain JSON number is still accepted when reading.
 */
internal object ExactDoubleSerializer : KSerializer<Double> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("dev.weft.core.ExactDouble", PrimitiveKind.DOUBLE)

    override fun serialize(encoder: Encoder, value: Double) {
        if (encoder is JsonEncoder) encoder.encodeString(value.toRawBits().toULong().toString(16).padStart(16, '0'))
        else encoder.encodeDouble(value)
    }

    override fun deserialize(decoder: Decoder): Double {
        if (decoder !is JsonDecoder) return decoder.decodeDouble()
        val element = decoder.decodeJsonElement()
        require(element is JsonPrimitive) { "Expected a number or a string of hex digits" }
        if (!element.isString) return element.double
        val bits = element.content.toULongOrNull(16)
        require(bits != null && element.content.length == 16) { "Malformed double bits: '${element.content}'" }
        return Double.fromBits(bits.toLong())
    }
}
