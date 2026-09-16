package io.github.rockbenben.kidsai.testutil

import io.github.rockbenben.kidsai.realtime.RealtimeConnectionConfig
import io.github.rockbenben.kidsai.realtime.RealtimeConnectionState
import io.github.rockbenben.kidsai.realtime.RealtimeProtocol
import io.github.rockbenben.kidsai.realtime.RealtimeVoiceClient
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 假的实时语音客户端。
 *
 * 引擎测的是「服务端事件 → 状态机」这段映射，而那正是最容易写错、
 * 也最难在真机上查的一段（真机上只能看到「它不说话」）。
 * 所以这里让测试**完全控制事件序列**。
 */
internal class FakeRealtimeClient : RealtimeVoiceClient {

    private val _state = MutableStateFlow<RealtimeConnectionState>(RealtimeConnectionState.Idle)
    override val state: StateFlow<RealtimeConnectionState> = _state.asStateFlow()

    /**
     * ⚠️ `replay = 0` —— 与真实实现一致。
     *
     * 于是「订阅必须用 UNDISPATCHED」这件事在测试里也会暴露，
     * 而不是被 replay 掩盖掉。
     */
    private val _events = MutableSharedFlow<RealtimeProtocol.ServerEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override fun events(): Flow<RealtimeProtocol.ServerEvent> = _events.asSharedFlow()

    /** 收到的上行音频块，按顺序。 */
    val appendedAudio: MutableList<ByteArray> = CopyOnWriteArrayList()

    /** 收到的截断请求（itemId to audioEndMs）。 */
    val truncations: MutableList<Pair<String, Long>> = CopyOnWriteArrayList()

    var cancelCount: Int = 0
        private set

    var closeCount: Int = 0
        private set

    /** 最近一次 connect 用的配置。 */
    var lastConfig: RealtimeConnectionConfig? = null
        private set

    /** 让 `connect` 抛异常，用来测「连不上」这条路径。 */
    var connectFailure: Throwable? = null

    /**
     * 连上之后**先停在 Connecting**，由测试手动放行。
     *
     * 用来复现真实的握手时序：`OkHttpRealtimeVoiceClient.connect()` 里
     * `newWebSocket()` 是**立刻返回**的，所以它返回时 socket 还没打开。
     */
    var holdInConnecting: Boolean = false

    /** 放行 [holdInConnecting] 挡住的连接。 */
    fun completeConnection() {
        _state.value = RealtimeConnectionState.Connected
    }

    override suspend fun connect(config: RealtimeConnectionConfig) {
        lastConfig = config
        connectFailure?.let { throw it }
        _state.value = if (holdInConnecting) {
            RealtimeConnectionState.Connecting
        } else {
            RealtimeConnectionState.Connected
        }
    }

    override fun appendAudio(pcm: ByteArray): Boolean {
        appendedAudio += pcm
        return true
    }

    override fun truncate(itemId: String, audioEndMs: Long): Boolean {
        truncations += itemId to audioEndMs
        return true
    }

    override fun cancelResponse(): Boolean {
        cancelCount++
        return true
    }

    override suspend fun close() {
        closeCount++
        _state.value = RealtimeConnectionState.Closed
    }

    /** 推一条服务端事件。 */
    suspend fun emit(event: RealtimeProtocol.ServerEvent) {
        _events.emit(event)
    }

    /** 把状态设成失败（用来测降级横幅）。 */
    fun failWith(reason: String) {
        _state.value = RealtimeConnectionState.Failed(reason)
    }
}
