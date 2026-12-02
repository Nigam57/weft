package dev.weft.server

import dev.weft.core.HlcClock
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import org.slf4j.LoggerFactory

/**
 * Starts a Weft server and returns it without blocking.
 *
 * @param port the port to listen on; 0 picks a free one (read it back from the engine).
 * @param host the interface to bind.
 */
public fun startWeftServer(
    log: OpLog,
    config: ServerConfig,
    port: Int = 8080,
    host: String = "0.0.0.0",
): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> =
    embeddedServer(Netty, port = port, host = host) { weftModule(log, config) }.start(wait = false)

/**
 * Runs the reference server, configured from environment variables:
 *
 * | Variable | Default | Meaning |
 * |---|---|---|
 * | `PORT` | `8080` | port to listen on |
 * | `WEFT_DB` | `weft-server.db` | SQLite file for the op log |
 * | `WEFT_TOKENS` | `dev-token` | comma-separated bearer tokens |
 * | `WEFT_MAX_DRIFT_MS` | `60000` | how far in the future an op's timestamp may be |
 * | `WEFT_LOG_RETENTION_HOURS` | `720` | how long ops stay in the log; `0` keeps them for ever |
 */
public fun main() {
    val logger = LoggerFactory.getLogger("dev.weft.server")
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val database = System.getenv("WEFT_DB") ?: "weft-server.db"
    val configuredTokens = System.getenv("WEFT_TOKENS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
    val tokens = configuredTokens.ifEmpty {
        logger.warn("WEFT_TOKENS is not set: using the well-known development token 'dev-token'. Do not expose this server.")
        setOf("dev-token")
    }
    val maxDrift = System.getenv("WEFT_MAX_DRIFT_MS")?.toLongOrNull() ?: HlcClock.DEFAULT_MAX_DRIFT_MILLIS

    val retentionHours = System.getenv("WEFT_LOG_RETENTION_HOURS")?.toLongOrNull()
    val retention = when {
        retentionHours == null -> ServerConfig.DEFAULT_LOG_RETENTION_MILLIS
        retentionHours <= 0 -> null
        else -> retentionHours * 60 * 60 * 1000
    }

    val log = OpLog(database)
    val server = startWeftServer(log, ServerConfig(tokens, maxDrift, logRetentionMillis = retention), port)
    logger.info(
        "Weft server listening on port {} with database '{}' ({} entities, {} ops in the log)", port, database, log.entityCount(), log.size(),
    )
    Runtime.getRuntime().addShutdownHook(Thread {
        server.stop(1_000, 5_000)
        log.close()
    })
    Thread.currentThread().join()
}
