package dev.weft.demo

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import dev.weft.demo.ui.BoardApp
import dev.weft.engine.SnapshotPersistence
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private fun storageGet(key: String): String? = js("globalThis.localStorage.getItem(key)")

private fun storageSet(key: String, value: String) {
    js("globalThis.localStorage.setItem(key, value)")
}

private fun queryParameter(name: String): String? = js("new URLSearchParams(globalThis.location.search).get(name)")

/** Keeps the store snapshot in the browser localStorage, so a reload keeps offline edits. */
@OptIn(ExperimentalEncodingApi::class)
private class BrowserPersistence(private val key: String) : SnapshotPersistence {
    override suspend fun load(): ByteArray? = storageGet(key)?.let { runCatching { Base64.decode(it) }.getOrNull() }

    override suspend fun save(bytes: ByteArray) = storageSet(key, Base64.encode(bytes))
}

/**
 * The browser demo (experimental). It uses the in-memory store with localStorage persistence
 * and syncs with the same server as the other clients. `?server=`, `?token=` and `?profile=`
 * in the page address override the defaults.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val profile = queryParameter("profile") ?: "browser"
    val server = ServerSettings(queryParameter("server") ?: "http://localhost:8080", queryParameter("token") ?: "dev-token")
    val client = DemoClient.inMemory("Browser: $profile", server, BrowserPersistence("weft-demo-$profile"))
    ComposeViewport {
        LaunchedEffect(Unit) { client.start(this) }
        BoardApp(client)
    }
}
