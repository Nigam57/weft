package dev.weft.demo

import android.content.Context
import androidx.room3.Room

/**
 * The Android demo client. `10.0.2.2` is how an emulator reaches the computer it runs on, which
 * is where `scripts/run-server.ps1` starts the server.
 */
fun androidClient(context: Context, server: ServerSettings = ServerSettings("http://10.0.2.2:8080")): DemoClient {
    val app = context.applicationContext
    val database = Room.databaseBuilder<BoardDatabase>(app, app.getDatabasePath("board.db").absolutePath).buildBoardDatabase()
    return roomClient("Android", database, server)
}
