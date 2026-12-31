package tech.xvanturing.freeproxy.vpn.share

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

enum class LanShareStatus {
    STOPPED,
    RUNNING,
    ERROR,
}

data class LanShareState(
    val status: LanShareStatus = LanShareStatus.STOPPED,
    val port: Int = 0,
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val errorMessage: String? = null,
) {
    val isRunning: Boolean get() = status == LanShareStatus.RUNNING
}

/**
 * 独立局域网共享服务与界面之间共享的运行时状态。
 */
object LanShareStateHolder {

    private val _state = MutableStateFlow(LanShareState())
    val state: StateFlow<LanShareState> = _state.asStateFlow()

    val uploadCounter = AtomicLong(0)
    val downloadCounter = AtomicLong(0)

    fun onStarted(port: Int) {
        uploadCounter.set(0)
        downloadCounter.set(0)
        _state.value = LanShareState(
            status = LanShareStatus.RUNNING,
            port = port,
        )
    }

    fun onPortChanged(port: Int) {
        _state.update {
            if (it.isRunning) it.copy(port = port, errorMessage = null) else it
        }
    }

    fun onError(message: String) {
        _state.value = LanShareState(
            status = LanShareStatus.ERROR,
            errorMessage = message,
        )
    }

    fun onStopped() {
        uploadCounter.set(0)
        downloadCounter.set(0)
        _state.value = LanShareState()
    }

    fun publishCounters() {
        val upload = uploadCounter.get()
        val download = downloadCounter.get()
        _state.update {
            if (!it.isRunning) it else it.copy(uploadBytes = upload, downloadBytes = download)
        }
    }
}
