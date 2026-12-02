package com.example.corsproxyhost

import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

sealed interface ProxyState {
    data object Stopped : ProxyState
    data object Starting : ProxyState
    data object Running : ProxyState
    data object Restarting : ProxyState
    data class Error(val message: String) : ProxyState
}

/** Status of the optional forward proxy. Independent of [ProxyState]. */
sealed interface ForwardStatus {
    data object Off : ForwardStatus
    data object Starting : ForwardStatus
    data object Running : ForwardStatus
    data class Error(val message: String) : ForwardStatus
}

/**
 * Status of the optional Tailscale Funnel publishing. Independent of the other states.
 * [Running.forward] is true when the forward proxy is also published (port 8443).
 */
sealed interface TailscaleStatus {
    data object Off : TailscaleStatus
    data object Starting : TailscaleStatus
    data class NeedsLogin(val url: String) : TailscaleStatus
    data class Running(val host: String, val forward: Boolean) : TailscaleStatus
    data class Error(val message: String) : TailscaleStatus
}

data class BatteryInfo(val tempC: Float, val level: Int) {
    companion object {
        fun from(intent: Intent): BatteryInfo? {
            val rawTemp = intent.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (rawTemp == Int.MIN_VALUE) return null
            val rawLevel = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
            val level = if (rawLevel >= 0 && scale > 0) rawLevel * 100 / scale else -1
            return BatteryInfo(rawTemp / 10f, level)
        }
    }
}

/** Process-wide state shared between ProxyService and the UI (both live in the same process). */
object ProxyHub {
    private const val MAX_LOG_LINES = 300

    private val _state = MutableStateFlow<ProxyState>(ProxyState.Stopped)
    val state: StateFlow<ProxyState> = _state.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private val _forward = MutableStateFlow<ForwardStatus>(ForwardStatus.Off)
    val forward: StateFlow<ForwardStatus> = _forward.asStateFlow()

    fun setState(value: ProxyState) {
        _state.value = value
    }

    fun setForward(value: ForwardStatus) {
        _forward.value = value
    }

    private val _tailscale = MutableStateFlow<TailscaleStatus>(TailscaleStatus.Off)
    val tailscale: StateFlow<TailscaleStatus> = _tailscale.asStateFlow()

    fun setTailscale(value: TailscaleStatus) {
        _tailscale.value = value
    }

    fun appendLog(line: String) {
        _log.update { (it + line).takeLast(MAX_LOG_LINES) }
    }

    fun clearLog() {
        _log.value = emptyList()
    }
}
