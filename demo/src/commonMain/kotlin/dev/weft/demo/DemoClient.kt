package dev.weft.demo

import dev.weft.core.EntityKey
import dev.weft.core.NodeId
import dev.weft.engine.ManualConnectivity
import dev.weft.engine.MemoryStore
import dev.weft.engine.OpLogInspector
import dev.weft.engine.SnapshotPersistence
import dev.weft.engine.SyncEngine
import dev.weft.engine.SyncStore
import dev.weft.engine.Transport
import dev.weft.transport.ktor.KtorTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Where the demo finds its server. */
data class ServerSettings(val url: String, val token: String = "dev-token")

/**
 * One running demo client: its data, its sync engine and the switches the UI exposes.
 *
 * @param name shown in the title bar so two windows can be told apart.
 * @param store the sync store behind [repository].
 * @param inspector the store's debugging view.
 * @param connectivity the "work offline" switch.
 * @param background starts any store-specific background work (the Room store's change capture).
 */
class DemoClient(
    val name: String,
    val repository: BoardRepository,
    val store: SyncStore,
    val inspector: OpLogInspector,
    val engine: SyncEngine,
    val connectivity: ManualConnectivity,
    val server: ServerSettings,
    private val background: (CoroutineScope) -> Unit = {},
) {
    /** Seeds the starter board and starts syncing for as long as [scope] lives. */
    fun start(scope: CoroutineScope) {
        background(scope)
        scope.launch {
            // The starter board is a fixed set of ops that every client applies locally.
            store.applyRemote(Seed.ops, store.cursor())
            engine.start(scope)
        }
    }

    suspend fun node(): NodeId = store.node()

    suspend fun cursor(): Long = store.cursor()

    companion object {
        /** A client on the in-memory store, optionally persisted. Used by the browser and by tests. */
        fun inMemory(
            name: String,
            server: ServerSettings,
            persistence: SnapshotPersistence? = null,
            transport: Transport = KtorTransport(server.url, server.token),
            online: Boolean = true,
        ): DemoClient {
            val store = MemoryStore(persistence = persistence)
            val connectivity = ManualConnectivity(online)
            return DemoClient(name, MemoryBoardRepository(store), store, store, SyncEngine(store, transport, connectivity = connectivity), connectivity, server)
        }
    }
}

internal fun cardKey(id: String) = EntityKey(BoardNames.CARDS, id)
