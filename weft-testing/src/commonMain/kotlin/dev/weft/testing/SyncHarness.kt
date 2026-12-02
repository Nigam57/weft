package dev.weft.testing

import dev.weft.core.EntityKey
import dev.weft.core.EntityState
import dev.weft.core.NodeId
import dev.weft.core.WallClock
import dev.weft.engine.MemoryStore
import dev.weft.engine.SyncConfig
import dev.weft.engine.SyncEngine
import dev.weft.engine.SyncStore
import dev.weft.engine.TransportException
import kotlin.random.Random
import kotlinx.coroutines.flow.first

/** One simulated device: its store, its network link and its sync engine. */
public class Replica<S : SyncStore>(
    /** The replica's node id. */
    public val node: NodeId,
    /** The replica's store. */
    public val store: S,
    /** The replica's connection to the server. Set faults and partitions here. */
    public val link: NetworkLink,
    /** The transport built on [link]. */
    public val transport: FakeTransport,
    /** The replica's sync engine. */
    public val engine: SyncEngine,
)

/**
 * A server and several replicas wired together on a simulated network, for tests that need to
 * show replicas converge under partitions, faults, reordering and clock skew.
 *
 * ```
 * val harness = SyncHarness.inMemory(replicas = 3)
 * harness[0].link.partitioned = true
 * harness[0].store.write { set(card, "title", "edited offline") }
 * harness[1].store.write { set(card, "title", "edited elsewhere") }
 * harness[0].link.partitioned = false
 * harness.settle()
 * harness.assertConverged()
 * ```
 *
 * @param S the store type under test.
 * @param snapshot reads a store's full CRDT state, used to compare replicas.
 */
public class SyncHarness<S : SyncStore>(
    /** The shared virtual clock. Replicas may see it skewed. */
    public val clock: VirtualClock,
    /** The in-memory server. */
    public val server: FakeServer,
    /** The simulated devices. */
    public val replicas: List<Replica<S>>,
    private val snapshot: suspend (S) -> Map<EntityKey, EntityState>,
) {
    /** The replica at [index]. */
    public operator fun get(index: Int): Replica<S> = replicas[index]

    /**
     * Runs sync rounds on every reachable replica until nobody has anything left to send or
     * receive. Failed rounds (dropped requests, lost replies) are simply retried, as the real
     * engine does. Partitioned replicas are skipped.
     *
     * @throws IllegalStateException if the reachable replicas have not settled after [maxRounds].
     */
    public suspend fun settle(maxRounds: Int = 200) {
        repeat(maxRounds) {
            var quiet = true
            for (replica in replicas) {
                if (replica.link.partitioned) continue
                try {
                    val result = replica.engine.syncOnce()
                    if (result.pushed + result.pulled + result.rejected > 0) quiet = false
                } catch (_: TransportException) {
                    quiet = false
                }
            }
            if (quiet && replicas.all { it.link.partitioned || (it.store.pendingCount.first() == 0 && it.store.cursor() == server.seq) }) return
        }
        error("Replicas did not settle within $maxRounds rounds")
    }

    /** Heals every partition and clears every fault, then [settle]s. */
    public suspend fun healAndSettle() {
        for (replica in replicas) {
            replica.link.partitioned = false
            replica.link.dropRate = 0.0
            replica.link.lostReplyRate = 0.0
            replica.link.duplicateRate = 0.0
        }
        settle()
    }

    /** The full state of every replica, in replica order. */
    public suspend fun snapshots(): List<Map<EntityKey, EntityState>> = replicas.map { snapshot(it.store) }

    /**
     * Fails unless every replica holds exactly the same state, and that state is what the
     * server's log produces.
     */
    public suspend fun assertConverged() {
        val expected = server.snapshot()
        replicas.forEachIndexed { index, replica ->
            val actual = snapshot(replica.store)
            if (actual != expected) {
                val differing = (actual.keys + expected.keys).filter { actual[it] != expected[it] }.sorted()
                throw AssertionError(
                    "Replica $index (${replica.node}) diverged from the server on ${differing.size} entities: " +
                        differing.take(5).joinToString { "$it local=${actual[it]} server=${expected[it]}" },
                )
            }
        }
    }

    public companion object {
        /**
         * Builds a harness around stores made by [storeFactory].
         *
         * @param replicas number of devices.
         * @param seed seeds every random fault, so a run can be reproduced.
         * @param skewMillis each device's clock offset from true time; missing entries mean zero.
         * @param config engine configuration for every replica.
         */
        public fun <S : SyncStore> create(
            replicas: Int,
            seed: Long = 0L,
            skewMillis: List<Long> = emptyList(),
            config: SyncConfig = SyncConfig(),
            liveEnabled: Boolean = true,
            snapshot: suspend (S) -> Map<EntityKey, EntityState>,
            storeFactory: (node: NodeId, clock: WallClock) -> S,
        ): SyncHarness<S> {
            require(replicas > 0) { "Need at least one replica" }
            val clock = VirtualClock()
            val server = FakeServer(clock)
            val random = Random(seed)
            val built = List(replicas) { index ->
                val node = NodeId("replica-$index")
                val deviceClock = clock.skewed(skewMillis.getOrElse(index) { 0L })
                val store = storeFactory(node, deviceClock)
                val link = NetworkLink(Random(random.nextLong()))
                val transport = FakeTransport(server, link, liveEnabled)
                Replica(node, store, link, transport, SyncEngine(store, transport, config, wallClock = deviceClock, random = Random(random.nextLong())))
            }
            return SyncHarness(clock, server, built, snapshot)
        }

        /** Builds a harness whose replicas use [MemoryStore]. */
        public fun inMemory(
            replicas: Int,
            seed: Long = 0L,
            skewMillis: List<Long> = emptyList(),
            config: SyncConfig = SyncConfig(),
            liveEnabled: Boolean = true,
        ): SyncHarness<MemoryStore> = create(
            replicas, seed, skewMillis, config, liveEnabled,
            snapshot = { it.snapshot() },
            storeFactory = { node, clock -> MemoryStore(node, clock) },
        )
    }
}
