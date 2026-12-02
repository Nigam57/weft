package dev.weft.core.crdt

import dev.weft.core.Hlc
import dev.weft.core.Value
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Last-writer-wins register: a value together with the timestamp of the write that set it.
 *
 * Merging two registers keeps the one with the greater [stamp]. Timestamps of distinct writes
 * never tie (see [Hlc]), so in practice the stamp alone decides. If two registers do carry the
 * same stamp with different values, which only corrupted or hand-built input can produce, the
 * greater [value] wins so that the merge stays deterministic.
 */
@Serializable
public data class LwwRegister(
    @SerialName("v") public val value: Value,
    @SerialName("t") public val stamp: Hlc,
) {
    /** Returns whichever of this and [other] wins. Commutative, associative and idempotent. */
    public fun merge(other: LwwRegister): LwwRegister = if (other.wins(this)) other else this

    /** True if this register would replace [other] in a merge. */
    public fun wins(other: LwwRegister): Boolean {
        val byStamp = stamp.compareTo(other.stamp)
        return if (byStamp != 0) byStamp > 0 else value > other.value
    }
}
