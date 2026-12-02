package dev.weft.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tells the engine whether trying to reach the server is worthwhile. While [online] is false the
 * engine waits instead of burning battery on retries, and resumes the moment it turns true.
 */
public interface Connectivity {
    /** True while the device believes it has a network. */
    public val online: StateFlow<Boolean>

    public companion object {
        /** A [Connectivity] that is always online. The engine then relies on retries alone. */
        public val AlwaysOnline: Connectivity = object : Connectivity {
            override val online: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
        }
    }
}

/**
 * A [Connectivity] you switch by hand. Useful for an in-app "work offline" toggle, and for
 * combining with a platform signal.
 */
public class ManualConnectivity(initiallyOnline: Boolean = true) : Connectivity {
    private val state = MutableStateFlow(initiallyOnline)

    override val online: StateFlow<Boolean> = state.asStateFlow()

    /** Sets whether the engine may use the network. */
    public fun setOnline(online: Boolean) {
        state.value = online
    }
}
