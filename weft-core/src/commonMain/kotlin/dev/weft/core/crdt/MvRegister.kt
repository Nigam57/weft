package dev.weft.core.crdt

import dev.weft.core.Hlc
import dev.weft.core.Value
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Multi-value register: a field that keeps both sides of a conflict instead of picking a winner.
 *
 * A write records its value under a unique tag (the timestamp of its op) and names the tags it
 * replaces: every value its replica could see at the time. A write made after seeing another one
 * therefore replaces it, as in any register. Two writes made without seeing each other replace
 * neither, so both values remain and the app can show them, merge them or ask the user. The next
 * write, made after seeing both, replaces both and ends the conflict.
 *
 * Replaced tags are remembered in [replaced] so that a late or duplicated write cannot bring an
 * old value back.
 *
 * @property entries the current values by tag. More than one means an unresolved conflict.
 * @property replaced tags of values that a later write replaced.
 */
@Serializable
public data class MvRegister(
    @SerialName("e") public val entries: Map<Hlc, Value> = emptyMap(),
    @SerialName("r") public val replaced: Set<Hlc> = emptySet(),
) {
    /** The current values, newest first. One value normally; several while a conflict is unresolved. */
    public val values: List<Value> get() = entries.entries.sortedByDescending { it.key }.map { it.value }.distinct()

    /** The newest current value, or null if nothing was ever written. This is what last-writer-wins would have kept. */
    public val latest: Value? get() = entries.maxByOrNull { it.key }?.value

    /** True while concurrent writes with different values are waiting to be resolved. */
    public val isConflicted: Boolean get() = entries.size > 1 && entries.values.toSet().size > 1

    /** The tags a new write must name to replace everything this replica currently sees. */
    public val tags: Set<Hlc> get() = entries.keys

    /** Returns the register after writing [value] under the fresh tag [tag], replacing what is visible now. */
    public fun assign(value: Value, tag: Hlc): MvRegister = merge(assignDelta(value, tag, entries.keys))

    /** Union of writes and of replaced tags, minus replaced writes. Commutative, associative and idempotent. */
    public fun merge(other: MvRegister): MvRegister {
        if (other === this || other.isEmpty()) return this
        if (isEmpty()) return other
        val allReplaced = if (other.replaced.isEmpty()) replaced else replaced + other.replaced
        val merged = HashMap<Hlc, Value>(entries.size + other.entries.size)
        for ((tag, value) in entries) if (tag !in allReplaced) merged[tag] = value
        for ((tag, value) in other.entries) {
            if (tag in allReplaced) continue
            val existing = merged[tag]
            // One tag always carries one value; the comparison only keeps hostile input deterministic.
            if (existing == null || value > existing) merged[tag] = value
        }
        return MvRegister(merged, allReplaced)
    }

    /** True if nothing was ever written. */
    public fun isEmpty(): Boolean = entries.isEmpty() && replaced.isEmpty()

    public companion object {
        /** A register nothing was written to. */
        public val Empty: MvRegister = MvRegister()

        /** The delta carried by a write op. A write never replaces itself. */
        public fun assignDelta(value: Value, tag: Hlc, replaces: Collection<Hlc>): MvRegister =
            MvRegister(entries = mapOf(tag to value), replaced = replaces.filterTo(HashSet()) { it != tag })
    }
}
