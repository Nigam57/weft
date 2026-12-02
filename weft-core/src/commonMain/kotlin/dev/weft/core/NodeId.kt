package dev.weft.core

import kotlin.jvm.JvmInline
import kotlin.random.Random
import kotlinx.serialization.Serializable

/**
 * Stable identity of one replica (one install of an app on one device).
 *
 * A node id is the last component of every [Hlc], so it is what makes timestamps globally unique
 * and what breaks ties between writes that happen in the same millisecond on different devices.
 * It must be generated once, persisted, and never shared between two installs.
 *
 * Ids are limited to 1..64 characters from `[A-Za-z0-9_-]` so they can be embedded in the packed
 * text form of an [Hlc] without escaping.
 */
@Serializable
@JvmInline
public value class NodeId(public val value: String) : Comparable<NodeId> {
    init {
        require(isValid(value)) { "NodeId must be 1..64 chars of [A-Za-z0-9_-], was '$value'" }
    }

    override fun compareTo(other: NodeId): Int = value.compareTo(other.value)

    override fun toString(): String = value

    public companion object {
        private const val ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz"
        private const val RANDOM_LENGTH = 16

        /** Returns true when [value] is acceptable as a node id. */
        public fun isValid(value: String): Boolean =
            value.length in 1..64 && value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }

        /**
         * Generates a fresh random id with about 82 bits of entropy.
         * Call this once per install and persist the result.
         */
        public fun random(random: Random = Random.Default): NodeId =
            NodeId(buildString(RANDOM_LENGTH) { repeat(RANDOM_LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } })
    }
}
