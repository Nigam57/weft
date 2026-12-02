package dev.weft.demo

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.room3.Room
import dev.weft.demo.ui.BoardApp
import java.io.File

/**
 * The Desktop demo. Each profile is a separate device with its own database, so
 * `run --args="alice"` and `run --args="bob"` give two clients to play with.
 *
 * Environment: `WEFT_SERVER_URL` (default `http://localhost:8080`), `WEFT_TOKEN` (default
 * `dev-token`), `WEFT_DEMO_DIR` (where the databases live, default `~/.weft-demo`).
 */
fun main(args: Array<String>) {
    val profile = args.firstOrNull() ?: System.getenv("WEFT_DEMO_PROFILE") ?: "desktop"
    val server = ServerSettings(
        url = System.getenv("WEFT_SERVER_URL") ?: "http://localhost:8080",
        token = System.getenv("WEFT_TOKEN") ?: "dev-token",
    )
    val directory = File(System.getenv("WEFT_DEMO_DIR") ?: (System.getProperty("user.home") + File.separator + ".weft-demo")).apply { mkdirs() }
    val database = Room.databaseBuilder<BoardDatabase>(File(directory, "$profile.db").absolutePath).buildBoardDatabase()
    val client = roomClient("Desktop: $profile", database, server)

    application {
        LaunchedEffect(Unit) { client.start(this) }
        Window(
            onCloseRequest = { database.close(); exitApplication() },
            title = "Weft Board ($profile)",
            state = rememberWindowState(width = 1180.dp, height = 780.dp),
        ) {
            BoardApp(client)
        }
    }
}
