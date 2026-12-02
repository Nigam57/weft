package dev.weft.core.crdt

import dev.weft.core.Hlc
import dev.weft.core.Value
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Observed-remove set with add-wins semantics.
 *
 * Every add is recorded under a unique tag (the timestamp of the op that made it). A remove
 * names the tags it has seen for an element and only those tags are removed. So if one device
 * removes "urgent" while another, without having seen the remove, adds "urgent" again, the new
 * add carries a tag the remove did not name and the element stays: the add wins.
 *
 * Removed tags are remembered in [removed] so that a late or duplicated add with an already
 * removed tag cannot bring the element back. An element is never listed in both maps.
 *
 * @property entries live add tags and the element each one added.
 * @property removed tags that have been removed.
 */
@Serializable
public data class OrSet(
    @SerialName("e") public val entries: Map<Hlc, Value> = emptyMap(),
    @SerialName("r") public val removed: Set<Hlc> = emptySet(),
) {
    /** The elements currently in the set. */
    public val elements: Set<Value> get() = entries.values.toSet()

    /** True if [element] is in the set. */
    public operator fun contains(element: Value): Boolean = entries.containsValue(element)

    /** The live tags under which [element] is present. A remove must name exactly these. */
    public fun tagsOf(element: Value): Set<Hlc> = entries.filterValues { it == element }.keys

    /** Returns the set after adding [element] under the fresh tag [tag]. */
    public fun add(element: Value, tag: Hlc): OrSet = merge(addDelta(element, tag))

    /** Returns the set after removing every currently observed instance of [element]. */
    public fun remove(element: Value): OrSet = merge(removeDelta(tagsOf(element)))

    /** Union of adds and of removes, minus removed adds. Commutative, associative and idempotent. */
    public fun merge(other: OrSet): OrSet {
        if (other === this || other.isEmpty()) return this
        if (isEmpty()) return other
        val allRemoved = if (other.removed.isEmpty()) removed else removed + other.removed
        val merged = HashMap<Hlc, Value>(entries.size + other.entries.size)
        for ((tag, element) in entries) if (tag !in allRemoved) merged[tag] = element
        for ((tag, element) in other.entries) {
            if (tag in allRemoved) continue
            val existing = merged[tag]
            // One tag always maps to one element; the comparison only keeps hostile input deterministic.
            if (existing == null || element > existing) merged[tag] = element
        }
        return OrSet(merged, allRemoved)
    }

    /** True if nothing was ever added or removed. */
    public fun isEmpty(): Boolean = entries.isEmpty() && removed.isEmpty()

    public companion object {
        /** A set with no history. */
        public val Empty: OrSet = OrSet()

        /** The delta carried by an add op. */
        public fun addDelta(element: Value, tag: Hlc): OrSet = OrSet(entries = mapOf(tag to element))

        /** The delta carried by a remove op. */
        public fun removeDelta(tags: Collection<Hlc>): OrSet = OrSet(removed = tags.toSet())
    }
}
