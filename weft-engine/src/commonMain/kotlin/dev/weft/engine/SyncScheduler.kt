package dev.weft.engine

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Runs sync when the app is not in the foreground keeping a [SyncEngine] alive.
 *
 * On Android this is backed by WorkManager (`WorkManagerSyncScheduler`), which survives process
 * death and waits for a network. Elsewhere [CoroutineSyncScheduler] runs rounds on a timer for
 * as long as the process lives.
 */
public interface SyncScheduler {
    /** Runs a sync round about every [interval] until [cancel]. Platforms may enforce a minimum. */
    public fun schedulePeriodic(interval: Duration)

    /** Runs one sync round as soon as the platform allows, typically when a network is available. */
    public fun requestSync()

    /** Cancels everything this scheduler has scheduled. */
    public fun cancel()
}

/**
 * A [SyncScheduler] for Desktop, servers and browsers: a coroutine that calls
 * [SyncEngine.syncOnce] on a timer. Failed rounds are left to the next tick.
 */
public class CoroutineSyncScheduler(
    private val engine: SyncEngine,
    private val scope: CoroutineScope,
) : SyncScheduler {
    private var periodic: Job? = null

    override fun schedulePeriodic(interval: Duration) {
        require(interval.isPositive()) { "interval must be positive" }
        periodic?.cancel()
        periodic = scope.launch {
            while (isActive) {
                delay(interval)
                round()
            }
        }
    }

    override fun requestSync() {
        scope.launch { round() }
    }

    override fun cancel() {
        periodic?.cancel()
        periodic = null
    }

    private suspend fun round() {
        try {
            engine.syncOnce()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The next tick, or the running engine's own backoff, retries.
        }
    }
}
