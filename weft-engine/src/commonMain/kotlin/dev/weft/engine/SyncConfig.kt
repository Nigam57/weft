package dev.weft.engine

import dev.weft.core.protocol.WeftProtocol
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Exponential backoff with jitter.
 *
 * The delay before retry number `n` (counting from zero) is `initial * factor^n`, capped at
 * [max], then reduced by a random share of up to [jitter]. The jitter spreads out clients that
 * all lost the server at the same moment, so they do not all come back in the same instant.
 */
public data class Backoff(
    public val initial: Duration = 500.milliseconds,
    public val max: Duration = 30.seconds,
    public val factor: Double = 2.0,
    public val jitter: Double = 0.5,
) {
    init {
        require(initial.isPositive() && max >= initial) { "Need 0 < initial <= max" }
        require(factor >= 1.0) { "factor must be at least 1" }
        require(jitter in 0.0..1.0) { "jitter must be within 0..1" }
    }

    /** The delay before retry number [attempt] (zero-based). */
    public fun delayFor(attempt: Int, random: Random = Random.Default): Duration {
        val exponential = initial.inWholeMilliseconds * factor.pow(attempt.coerceIn(0, 62))
        val capped = min(exponential, max.inWholeMilliseconds.toDouble())
        return (capped * (1.0 - jitter * random.nextDouble())).toLong().coerceAtLeast(1L).milliseconds
    }
}

/** Tuning for a [SyncEngine]. The defaults suit an interactive app. */
public data class SyncConfig(
    /** Ops per push request. */
    public val pushBatchSize: Int = 500,
    /** Ops per pull request. */
    public val pullBatchSize: Int = 1000,
    /** Retry schedule after a failed exchange. */
    public val backoff: Backoff = Backoff(),
    /** How often to pull when the transport has no live channel. */
    public val pollInterval: Duration = 15.seconds,
    /** Whether to use the transport's live channel when it has one. */
    public val useLive: Boolean = true,
    /**
     * How long to collect local writes before pushing them, so a burst of edits goes up as one
     * request instead of one request per keystroke.
     */
    public val pushDebounce: Duration = 50.milliseconds,
    /**
     * Whether a replica that has never synced starts from the server's snapshot instead of
     * replaying its whole log. A replica whose cursor is older than the server's log always
     * uses the snapshot, whatever this says.
     */
    public val snapshotBootstrap: Boolean = true,
    /** Entities per snapshot request. */
    public val snapshotPageSize: Int = 500,
) {
    init {
        require(pushBatchSize in 1..WeftProtocol.MAX_BATCH) { "pushBatchSize must be within 1..${WeftProtocol.MAX_BATCH}" }
        require(pullBatchSize in 1..WeftProtocol.MAX_BATCH) { "pullBatchSize must be within 1..${WeftProtocol.MAX_BATCH}" }
        require(pollInterval.isPositive()) { "pollInterval must be positive" }
        require(snapshotPageSize >= 1) { "snapshotPageSize must be at least 1" }
    }
}

/** What a [SyncEngine] is doing right now. */
public enum class SyncStatus {
    /** Not running. Local writes still work and queue up. */
    Stopped,

    /** Running, but the device has no network. */
    Offline,

    /** Exchanging ops with the server. */
    Syncing,

    /** Up to date. Remote changes arrive live or at the next poll. */
    Idle,

    /** The last exchange failed; waiting to retry. */
    Retrying,

    /** A failure that retrying will not fix, such as a rejected token. */
    Failed,
}

/** A snapshot of sync progress, suitable for driving UI. */
public data class SyncState(
    public val status: SyncStatus = SyncStatus.Stopped,
    /** Local ops waiting to be uploaded. */
    public val pending: Int = 0,
    /** Ops the server refused. */
    public val rejected: Int = 0,
    /** Wall-clock time of the last completed exchange, in epoch milliseconds. */
    public val lastSyncedAt: Long? = null,
    /** Description of the last failure, cleared by the next success. */
    public val lastError: String? = null,
    /** How many attempts in a row have failed. */
    public val failedAttempts: Int = 0,
    /** True while a live channel to the server is open. */
    public val live: Boolean = false,
) {
    /** True if everything written locally has reached the server. */
    public val isFullySynced: Boolean get() = pending == 0 && (status == SyncStatus.Idle)
}

/** What one round of [SyncEngine.syncOnce] did. */
public data class SyncResult(
    /** Ops uploaded and acknowledged. */
    public val pushed: Int,
    /** Ops the server refused. */
    public val rejected: Int,
    /** Ops downloaded and merged. */
    public val pulled: Int,
)
