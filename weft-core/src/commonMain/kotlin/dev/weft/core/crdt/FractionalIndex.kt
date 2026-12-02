package dev.weft.core.crdt

import kotlin.random.Random

/**
 * Fractional indexing: order keys for lists that many devices reorder at once.
 *
 * Each list item stores a string key and the list is the items sorted by key. To put an item
 * between two neighbours you generate a key between their keys, which touches only the moved
 * item. Stored in a last-writer-wins field, that makes "move" a single small write, and two
 * devices moving different items never conflict.
 *
 * Keys are base-62 strings compared as plain strings (code-unit order: digits, upper case, lower
 * case). They have a variable-length integer head followed by an optional fraction, the scheme
 * described by David Greenspan and used by Figma and Rocicorp, so appending or prepending
 * thousands of items grows keys logarithmically rather than by a character every few inserts.
 *
 * Two devices that insert at the same spot at the same time would compute the same key. Pass a
 * [Random] to [between] to append a few random characters, which makes that very unlikely, and
 * always sort with a tie-break on the item's id (see [ORDER]) so that equal keys still produce
 * the same order everywhere.
 */
public object FractionalIndex {
    private const val DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val BASE = 62
    private const val ZERO = '0'
    private const val LAST = 'z'
    private const val JITTER_CHARS = 3

    /** The smallest representable integer head. Keys below it use only the fraction. */
    private val SMALLEST_INTEGER = "A" + ZERO.toString().repeat(26)

    /** The key a list's first item gets. */
    public const val FIRST: String = "a0"

    /**
     * Orders `(key, id)` pairs by key, then by id. Use the same rule wherever a list is sorted,
     * including in SQL (`ORDER BY position, id`), so every replica shows the same order.
     */
    public val ORDER: Comparator<Pair<String, String>> = compareBy({ it.first }, { it.second })

    /**
     * Returns a key that sorts strictly between [before] and [after].
     *
     * @param before the key of the item that should come before, or null to insert at the start.
     * @param after the key of the item that should come after, or null to insert at the end.
     * @param jitter if given, random characters are appended so that two devices inserting at the
     *   same position at the same time get different keys.
     * @throws IllegalArgumentException if a key is malformed or [before] is not less than [after].
     */
    public fun between(before: String?, after: String?, jitter: Random? = null): String {
        if (before != null) validate(before)
        if (after != null) validate(after)
        require(before == null || after == null || before < after) { "Keys out of order: '$before' >= '$after'" }
        val key = generate(before, after)
        return if (jitter == null) key else withJitter(key, after, jitter)
    }

    /**
     * Returns [count] keys in ascending order, all strictly between [before] and [after].
     * Cheaper and shorter than calling [between] repeatedly when inserting many items at once.
     */
    public fun nBetween(before: String?, after: String?, count: Int): List<String> {
        require(count >= 0) { "count must not be negative" }
        if (count == 0) return emptyList()
        if (count == 1) return listOf(between(before, after))
        if (after == null) {
            var current = between(before, null)
            val result = ArrayList<String>(count)
            result += current
            repeat(count - 1) { current = between(current, null); result += current }
            return result
        }
        if (before == null) {
            var current = between(null, after)
            val result = ArrayList<String>(count)
            result += current
            repeat(count - 1) { current = between(null, current); result += current }
            result.reverse()
            return result
        }
        val middle = count / 2
        val pivot = between(before, after)
        return nBetween(before, pivot, middle) + pivot + nBetween(pivot, after, count - middle - 1)
    }

    /** True if [key] is a well-formed order key. */
    public fun isValid(key: String): Boolean = runCatching { validate(key) }.isSuccess

    private fun withJitter(key: String, after: String?, random: Random): String {
        // Appending characters only ever moves a key up, and never past the next key that differs
        // from it in an earlier position, so the result still lies between the neighbours.
        val suffix = buildString(JITTER_CHARS) {
            repeat(JITTER_CHARS - 1) { append(DIGITS[random.nextInt(BASE)]) }
            append(DIGITS[1 + random.nextInt(BASE - 1)]) // a key must not end in the zero digit
        }
        val jittered = key + suffix
        return if (after == null || jittered < after) jittered else key
    }

    private fun generate(a: String?, b: String?): String {
        if (a == null) {
            if (b == null) return FIRST
            val intB = integerPart(b)
            val fracB = b.substring(intB.length)
            if (intB == SMALLEST_INTEGER) return intB + midpoint("", fracB)
            if (intB < b) return intB
            return requireNotNull(decrementInteger(intB)) { "Cannot generate a key before '$b'" }
        }
        if (b == null) {
            val intA = integerPart(a)
            val fracA = a.substring(intA.length)
            return incrementInteger(intA) ?: (intA + midpoint(fracA, null))
        }
        val intA = integerPart(a)
        val fracA = a.substring(intA.length)
        val intB = integerPart(b)
        val fracB = b.substring(intB.length)
        if (intA == intB) return intA + midpoint(fracA, fracB)
        val next = requireNotNull(incrementInteger(intA)) { "Cannot generate a key after '$a'" }
        return if (next < b) next else intA + midpoint(fracA, null)
    }

    /** Midpoint of two fractions written without trailing zeros. [b] null means "one". */
    private fun midpoint(a: String, b: String?): String {
        if (b != null) {
            var shared = 0
            while (shared < b.length && (a.getOrNull(shared) ?: ZERO) == b[shared]) shared++
            if (shared > 0) return b.substring(0, shared) + midpoint(a.drop(shared), b.substring(shared))
        }
        val digitA = if (a.isEmpty()) 0 else DIGITS.indexOf(a[0])
        val digitB = if (b != null) DIGITS.indexOf(b[0]) else BASE
        if (digitB - digitA > 1) return DIGITS[(digitA + digitB + 1) / 2].toString()
        return if (b != null && b.length > 1) b.substring(0, 1) else DIGITS[digitA] + midpoint(a.drop(1), null)
    }

    private fun integerLength(head: Char): Int = when (head) {
        in 'a'..'z' -> head - 'a' + 2
        in 'A'..'Z' -> 'Z' - head + 2
        else -> throw IllegalArgumentException("Invalid order key head: '$head'")
    }

    private fun integerPart(key: String): String {
        val length = integerLength(key[0])
        require(length <= key.length) { "Invalid order key: '$key'" }
        return key.substring(0, length)
    }

    private fun validate(key: String) {
        require(key.isNotEmpty() && key != SMALLEST_INTEGER) { "Invalid order key: '$key'" }
        require(key.all { it in DIGITS }) { "Invalid order key: '$key'" }
        val integer = integerPart(key)
        require(!key.substring(integer.length).endsWith(ZERO)) { "Invalid order key: '$key'" }
    }

    private fun incrementInteger(integer: String): String? {
        val head = integer[0]
        val digits = integer.substring(1).toCharArray()
        var carry = true
        var i = digits.lastIndex
        while (carry && i >= 0) {
            val next = DIGITS.indexOf(digits[i]) + 1
            if (next == BASE) digits[i] = ZERO else { digits[i] = DIGITS[next]; carry = false }
            i--
        }
        if (!carry) return head + digits.concatToString()
        if (head == 'Z') return "a$ZERO"
        if (head == 'z') return null
        val nextHead = head + 1
        val body = digits.concatToString()
        return if (nextHead > 'a') nextHead + body + ZERO else nextHead + body.dropLast(1)
    }

    private fun decrementInteger(integer: String): String? {
        val head = integer[0]
        val digits = integer.substring(1).toCharArray()
        var borrow = true
        var i = digits.lastIndex
        while (borrow && i >= 0) {
            val previous = DIGITS.indexOf(digits[i]) - 1
            if (previous == -1) digits[i] = LAST else { digits[i] = DIGITS[previous]; borrow = false }
            i--
        }
        if (!borrow) return head + digits.concatToString()
        if (head == 'a') return "Z$LAST"
        if (head == 'A') return null
        val previousHead = head - 1
        val body = digits.concatToString()
        return if (previousHead < 'Z') previousHead + body + LAST else previousHead + body.dropLast(1)
    }
}
