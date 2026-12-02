package dev.weft.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A Hybrid Logical Clock timestamp (Kulkarni et al., 2014).
 *
 * It combines physical time with a logical counter so that:
 *  - timestamps stay close to wall-clock time and are meaningful to humans;
 *  - a replica's timestamps are strictly increasing even if its wall clock stalls or steps back;
 *  - anything a replica writes after seeing a remote timestamp is ordered after it.
 *
 * Ordering is total: by [wallMillis], then [counter], then [node]. Because a node never issues
 * the same ([wallMillis], [counter]) pair twice, two distinct writes never compare equal, which
 * gives every merge a deterministic winner.
 *
 * @property wallMillis milliseconds since the Unix epoch, in `0..MAX_WALL_MILLIS`.
 * @property counter logical counter, in `0..MAX_COUNTER`.
 * @property node the replica that issued the timestamp.
 */
@Serializable(with = HlcSerializer::class)
public data class Hlc(
    public val wallMillis: Long,
    public val counter: Int,
    public val node: NodeId,
) : Comparable<Hlc> {
    init {
        require(wallMillis in 0..MAX_WALL_MILLIS) { "wallMillis out of range: $wallMillis" }
        require(counter in 0..MAX_COUNTER) { "counter out of range: $counter" }
    }

    override fun compareTo(other: Hlc): Int {
        val byWall = wallMillis.compareTo(other.wallMillis)
        if (byWall != 0) return byWall
        val byCounter = counter.compareTo(other.counter)
        if (byCounter != 0) return byCounter
        return node.compareTo(other.node)
    }

    /**
     * Packed text form: 12 hex digits of wall time, 4 hex digits of counter, then the node id,
     * separated by `-`. Fixed widths mean plain string comparison of two packed values with the
     * same node agrees with [compareTo], and that the form sorts by time in any database index.
     */
    override fun toString(): String = buildString(18 + node.value.length) {
        appendHex(wallMillis, WALL_HEX_DIGITS)
        append(SEPARATOR)
        appendHex(counter.toLong(), COUNTER_HEX_DIGITS)
        append(SEPARATOR)
        append(node.value)
    }

    public companion object {
        /** Largest wall time that fits the 48-bit packed form (year 10889). */
        public const val MAX_WALL_MILLIS: Long = 0xFFFF_FFFF_FFFFL

        /** Largest logical counter that fits the 16-bit packed form. */
        public const val MAX_COUNTER: Int = 0xFFFF

        private const val SEPARATOR = '-'
        private const val WALL_HEX_DIGITS = 12
        private const val COUNTER_HEX_DIGITS = 4
        private const val HEX = "0123456789abcdef"

        /** Parses the packed form produced by [toString]. Throws [IllegalArgumentException] if malformed. */
        public fun parse(text: String): Hlc = parseOrNull(text) ?: throw IllegalArgumentException("Malformed HLC: '$text'")

        /** Parses the packed form produced by [toString], or returns null if [text] is malformed. */
        public fun parseOrNull(text: String): Hlc? {
            val nodeStart = WALL_HEX_DIGITS + COUNTER_HEX_DIGITS + 2
            if (text.length <= nodeStart) return null
            if (text[WALL_HEX_DIGITS] != SEPARATOR || text[nodeStart - 1] != SEPARATOR) return null
            val wall = parseHex(text, 0, WALL_HEX_DIGITS) ?: return null
            val counter = parseHex(text, WALL_HEX_DIGITS + 1, nodeStart - 1) ?: return null
            val node = text.substring(nodeStart)
            if (!NodeId.isValid(node)) return null
            return Hlc(wall, counter.toInt(), NodeId(node))
        }

        private fun StringBuilder.appendHex(value: Long, digits: Int) {
            for (shift in (digits - 1) downTo 0) append(HEX[((value ushr (shift * 4)) and 0xF).toInt()])
        }

        private fun parseHex(text: String, from: Int, to: Int): Long? {
            var result = 0L
            for (i in from until to) {
                val digit = when (val c = text[i]) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    else -> return null
                }
                result = (result shl 4) or digit.toLong()
            }
            return result
        }
    }
}

/** Serializes an [Hlc] as its packed string, which is both compact and sortable. */
internal object HlcSerializer : KSerializer<Hlc> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("dev.weft.core.Hlc", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Hlc) = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): Hlc = Hlc.parse(decoder.decodeString())
}
