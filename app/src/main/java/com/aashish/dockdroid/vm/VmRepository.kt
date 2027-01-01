package com.aashish.dockdroid.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Single in-process source of truth for VM state.
 *
 * The foreground service owns the QEMU process and writes here; the
 * ViewModel/UI only reads. This avoids binder plumbing for a single-app,
 * single-VM design. If the process dies, state resets to STOPPED, which is
 * also what happened to the VM.
 */
object VmRepository {
    private val _state = MutableStateFlow(VmUiState())
    val state: StateFlow<VmUiState> = _state.asStateFlow()

    fun update(transform: (VmUiState) -> VmUiState) = _state.update(transform)

    fun setStatus(status: VmStatus, message: String) =
        update { it.copy(status = status, message = message) }

    /** Append a line to the Logs-tab tail (same cap as the service). */
    fun appendLog(line: String) = update { state ->
        state.copy(
            logTail = (state.logTail + line + "\n").takeLast(MAX_LOG_TAIL_CHARS)
        )
    }

    private const val MAX_LOG_TAIL_CHARS = 32_000
}
