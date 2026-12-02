package dev.weft.core

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** Source of physical time for an [HlcClock]. Replace it in tests to control time. */
public fun interface WallClock {
    /** Current time in milliseconds since the Unix epoch. */
    public fun nowMillis(): Long

    public companion object {
        /** The device's system clock. */
        @OptIn(ExperimentalTime::class)
        public val System: WallClock = WallClock { Clock.System.now().toEpochMilliseconds() }
    }
}

/**
 * Thrown by [HlcClock.observe] when a remote timestamp is further ahead of local physical time
 * than the configured tolerance. Accepting it would drag this replica's clock into the future
 * and let one misconfigured device win every last-writer-wins merge.
 */
public class ClockDriftException(
    /** The offending remote timestamp. */
    public val remote: Hlc,
    /** Local physical time when it was observed. */
    public val localWallMillis: Long,
    /** The tolerance that was exceeded. */
    public val maxDriftMillis: Long,
) : IllegalStateException(
    "Remote HLC $remote is ${remote.wallMillis - localWallMillis} ms ahead of local time, more than the allowed $maxDriftMillis ms",
)

/**
 * Issues [Hlc] timestamps for one replica. Thread-safe and lock-free.
 *
 * Use [now] to stamp every local write and [observe] for every timestamp received from elsewhere.
 * Together they guarantee that timestamps issued here are strictly increasing and are greater
 * than every timestamp this replica has already seen.
 *
 * @param node this replica's stable id.
 * @param wallClock physical time source.
 * @param maxDriftMillis how far ahead of local physical time a remote timestamp may be before
 *   [observe] rejects it. Defaults to one minute.
 * @param initial the last timestamp known from a previous run, if any. Passing it keeps the clock
 *   monotonic across restarts even if the wall clock was set back while the app was closed.
 */
@OptIn(ExperimentalAtomicApi::class)
public class HlcClock(
    public val node: NodeId,
    private val wallClock: WallClock = WallClock.System,
    public val maxDriftMillis: Long = DEFAULT_MAX_DRIFT_MILLIS,
    initial: Hlc? = null,
) {
    init {
        require(maxDriftMillis >= 0) { "maxDriftMillis must not be negative" }
    }

    private class State(val wall: Long, val counter: Int)

    private val state = AtomicReference(State(initial?.wallMillis ?: 0L, initial?.counter ?: 0))

    /** The most recent timestamp issued or observed, expressed with this clock's [node]. */
    public val last: Hlc
        get() = state.load().let { Hlc(it.wall, it.counter, node) }

    /** Issues a timestamp for a local event. Each call returns a strictly greater value. */
    public fun now(): Hlc {
        while (true) {
            val current = state.load()
            val physical = wallClock.nowMillis().coerceIn(0, Hlc.MAX_WALL_MILLIS)
            val next = if (physical > current.wall) State(physical, 0) else increment(current.wall, current.counter)
            if (state.compareAndSet(current, next)) return Hlc(next.wall, next.counter, node)
        }
    }

    /**
     * Folds a timestamp received from another replica into this clock, so that later calls to
     * [now] return something greater than [remote].
     *
     * @throws ClockDriftException if [remote] is more than [maxDriftMillis] ahead of local
     *   physical time. The clock is left unchanged in that case.
     */
    public fun observe(remote: Hlc) {
        while (true) {
            val current = state.load()
            val physical = wallClock.nowMillis().coerceIn(0, Hlc.MAX_WALL_MILLIS)
            if (remote.wallMillis - physical > maxDriftMillis) throw ClockDriftException(remote, physical, maxDriftMillis)
            val next = when {
                physical > current.wall && physical > remote.wallMillis -> State(physical, 0)
                remote.wallMillis > current.wall -> State(remote.wallMillis, remote.counter)
                remote.wallMillis == current.wall && remote.counter > current.counter -> State(current.wall, remote.counter)
                else -> return
            }
            if (state.compareAndSet(current, next)) return
        }
    }

    /** Returns true if [observe] would accept [remote] right now. */
    public fun accepts(remote: Hlc): Boolean =
        remote.wallMillis - wallClock.nowMillis().coerceIn(0, Hlc.MAX_WALL_MILLIS) <= maxDriftMillis

    private fun increment(wall: Long, counter: Int): State =
        // If the counter is exhausted within one millisecond, borrow from the next millisecond.
        // The clock runs marginally ahead of physical time until the wall clock catches up.
        if (counter < Hlc.MAX_COUNTER) State(wall, counter + 1) else State(wall + 1, 0)

    public companion object {
        /** Default tolerance for remote timestamps ahead of local time: one minute. */
        public const val DEFAULT_MAX_DRIFT_MILLIS: Long = 60_000L
    }
}
