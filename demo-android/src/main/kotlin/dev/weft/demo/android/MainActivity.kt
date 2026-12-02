package dev.weft.demo.android

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import dev.weft.demo.DemoClient
import dev.weft.demo.androidClient
import dev.weft.demo.ui.BoardApp
import dev.weft.engine.WeftWork
import dev.weft.engine.WorkManagerSyncScheduler
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Owns the one demo client for the whole process, so sync outlives any single screen. */
class DemoApplication : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val client: DemoClient by lazy { androidClient(this) }

    override fun onCreate() {
        super.onCreate()
        client.start(scope)
        // Background safety net: upload edits made just before the app was closed.
        WeftWork.engineProvider = { client.engine }
        WorkManagerSyncScheduler(this).schedulePeriodic(15.minutes)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val client = (application as DemoApplication).client
        setContent {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) { BoardApp(client) }
        }
    }
}
