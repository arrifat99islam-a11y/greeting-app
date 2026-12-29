package app.jannat.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class HostPhase {
    /** No hosting session. */
    Idle,

    /** Registering the code with the backend. */
    Pairing,

    /** Code registered, waiting for a viewer to enter it. */
    Waiting,

    /** Pairing could not be completed; the client keeps retrying with backoff. */
    Failed,

    /** A viewer paired: the locked permission-grant screen. */
    Locked,
}

/**
 * Host UI state. It deliberately contains NOTHING about the viewer (no media, no telemetry):
 * only the code, the link state and what this phone is itself publishing.
 */
data class HostUiState(
    val phase: HostPhase = HostPhase.Idle,
    val code: String = "",
    val message: String = "",
    val fatal: Boolean = false,
    val retryAttempt: Int = 0,
    val retryInMs: Long = 0,
    val reconnecting: Boolean = false,
    val screenGranted: Boolean = false,
    val screenLive: Boolean = false,
    val cameraLive: Boolean = false,
    val cameraFront: Boolean = true,
    val micLive: Boolean = false,
    val fgsLimited: Boolean = false,
    val lastError: String? = null,
)

object HostHub {
    private val _state = MutableStateFlow(HostUiState())
    val state: StateFlow<HostUiState> = _state.asStateFlow()

    fun update(block: (HostUiState) -> HostUiState) {
        _state.value = block(_state.value)
    }

    fun set(state: HostUiState) {
        _state.value = state
    }
}
