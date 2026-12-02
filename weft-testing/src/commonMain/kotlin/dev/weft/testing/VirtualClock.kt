package dev.weft.testing

import dev.weft.core.WallClock

/**
 * A wall clock that only moves when told to. Share one between replicas to model devices whose
 * clocks agree, or give each replica a [skewed] view to model devices whose clocks do not.
 */
public class VirtualClock(startMillis: Long = 1_700_000_000_000L) : WallClock {
    private var now = startMillis

    override fun nowMillis(): Long = now

    /** Moves time forward by [millis]. */
    public fun advance(millis: Long) {
        require(millis >= 0) { "Use set() to move time backwards" }
        now += millis
    }

    /** Jumps to an absolute time, forwards or backwards. */
    public fun set(millis: Long) {
        now = millis
    }

    /** A clock that always reads [offsetMillis] ahead of (or, if negative, behind) this one. */
    public fun skewed(offsetMillis: Long): WallClock = WallClock { (now + offsetMillis).coerceAtLeast(0L) }
}
