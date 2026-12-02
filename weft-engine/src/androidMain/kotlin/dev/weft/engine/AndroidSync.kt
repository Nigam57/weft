package dev.weft.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [Connectivity] backed by Android's `ConnectivityManager`. Requires the
 * `ACCESS_NETWORK_STATE` permission, which this library's manifest declares.
 *
 * Call [close] when the owner is destroyed, or keep one instance for the whole process.
 */
public class AndroidConnectivity(context: Context) : Connectivity, AutoCloseable {
    private val manager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val state = MutableStateFlow(currentlyOnline())

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { state.value = true }
        override fun onLost(network: Network) { state.value = currentlyOnline() }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { state.value = currentlyOnline() }
    }

    init {
        manager.registerDefaultNetworkCallback(callback)
    }

    override val online: StateFlow<Boolean> = state.asStateFlow()

    override fun close() {
        runCatching { manager.unregisterNetworkCallback(callback) }
    }

    private fun currentlyOnline(): Boolean {
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork ?: return false) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

/**
 * Tells background work how to obtain the app's [SyncEngine]. Set [engineProvider] once, in
 * `Application.onCreate`, so a worker started in a fresh process can build or find the engine.
 */
public object WeftWork {
    /** Supplies the engine to sync with. Null (the default) makes background work a no-op. */
    @Volatile
    public var engineProvider: (suspend (Context) -> SyncEngine)? = null

    internal const val ONE_SHOT = "weft-sync-once"
    internal const val PERIODIC = "weft-sync-periodic"
}

/**
 * A [SyncScheduler] backed by WorkManager. Work only runs while a network is connected and is
 * retried by WorkManager with exponential backoff.
 *
 * WorkManager's limits apply: periodic work runs at most every 15 minutes and at inexact times,
 * and nothing runs in Doze outside maintenance windows. Treat this as the safety net that
 * uploads edits made just before the app was closed, not as the way to get live updates.
 */
public class WorkManagerSyncScheduler(context: Context) : SyncScheduler {
    private val workManager = WorkManager.getInstance(context.applicationContext)
    private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    override fun schedulePeriodic(interval: Duration) {
        val effective = maxOf(interval, 15.minutes)
        val request = PeriodicWorkRequestBuilder<WeftSyncWorker>(effective.inWholeMinutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        workManager.enqueueUniquePeriodicWork(WeftWork.PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    override fun requestSync() {
        val request = OneTimeWorkRequestBuilder<WeftSyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        // KEEP: if a sync is already queued it will pick up the newer edits too.
        workManager.enqueueUniqueWork(WeftWork.ONE_SHOT, ExistingWorkPolicy.KEEP, request)
    }

    override fun cancel() {
        workManager.cancelUniqueWork(WeftWork.ONE_SHOT)
        workManager.cancelUniqueWork(WeftWork.PERIODIC)
    }
}

/** The worker behind [WorkManagerSyncScheduler]: one sync round per run. */
public class WeftSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val provider = WeftWork.engineProvider ?: return Result.success()
        return try {
            provider(applicationContext).syncOnce()
            Result.success()
        } catch (e: TransportException) {
            if (e.retryable && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 8
    }
}
