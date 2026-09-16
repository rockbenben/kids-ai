package io.github.rockbenben.kidsai.testutil

import io.github.rockbenben.kidsai.asr.AsrProvider
import io.github.rockbenben.kidsai.asr.AsrResult
import io.github.rockbenben.kidsai.asr.AsrState
import io.github.rockbenben.kidsai.network.NetworkState
import io.github.rockbenben.kidsai.network.WebSocketClient
import io.github.rockbenben.kidsai.network.WsEnvelope
import io.github.rockbenben.kidsai.network.WsFrame
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.fail
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 轮询等待条件成立。
 *
 * 为什么不用 `runTest` 的虚拟时间：这里测的是「真实协程 + 真实回调顺序」，
 * 虚拟时间会把 `delay` 直接跳过，反而掩盖了时序问题。
 */
internal fun awaitUntil(
    timeoutMs: Long = 3_000,
    message: String = "等待条件超时",
    condition: () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(5)
    }
    if (!condition()) fail(message)
}

/**
 * 记录调用的假 [AsrProvider]。
 *
 * [calls] 是一个**有序**轨迹，用来断言「pre-roll 必须先于正式音频送出」这类顺序要求。
 */
internal class FakeAsrProvider(
    override val name: String = "fake",
) : AsrProvider {

    private val _state = MutableStateFlow<AsrState>(AsrState.Idle)
    override val state: StateFlow<AsrState> = _state.asStateFlow()

    // replay 保证「先推结果、后订阅」的测试也能拿到数据，避免用例偶发失败。
    private val _results = MutableSharedFlow<AsrResult>(
        replay = 64,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val calls = mutableListOf<String>()
    val audioChunks = mutableListOf<ByteArray>()
    val openedSessions = mutableListOf<String>()

    /** 设置后，[open] 会抛出它，用于验证异常不会冒泡。 */
    var openFailure: Throwable? = null

    /** 设置后，[close] 会抛出它。 */
    var closeFailure: Throwable? = null

    override suspend fun open(sessionId: String) {
        openFailure?.let { throw it }
        openedSessions += sessionId
        calls += "open"
        _state.value = AsrState.Ready
    }

    override fun beginUtterance() {
        calls += "begin"
    }

    override fun sendAudio(audio: ByteArray) {
        calls += "audio:${audio.size}"
        audioChunks += audio
    }

    override fun endUtterance() {
        calls += "end"
    }

    override suspend fun close() {
        calls += "close"
        closeFailure?.let { throw it }
        _state.value = AsrState.Idle
    }

    override fun results(): Flow<AsrResult> = _results.asSharedFlow()

    suspend fun emit(result: AsrResult) {
        _results.emit(result)
    }

    fun setState(state: AsrState) {
        _state.value = state
    }
}

/**
 * 记录调用的假 [WebSocketClient]。
 */
internal class FakeWebSocketClient(
    initialNetworkState: NetworkState = NetworkState.DISCONNECTED,
    private val autoConnect: Boolean = true,
) : WebSocketClient {

    private val _state = MutableStateFlow(initialNetworkState)
    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    private val _frames = MutableSharedFlow<WsFrame>(
        replay = 64,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * 发出去的信封。
     *
     * ⚠️ **必须是线程安全的，而且必须是「迭代器即快照」的那一种**。
     * 写入来自被测代码的协程，而读取几乎总是
     * `awaitUntil { sentEnvelopes.any { ... } }` —— 在**另一条协程**里
     * 一边遍历一边被追加。
     *
     * ```text
     * mutableListOf              遍历中被改 → 偶发 ConcurrentModificationException
     * Collections.synchronizedList 单个操作原子了，但**遍历照样会抛** ——
     *                            要安全得让调用方自己 synchronized，而那是全项目的事
     * CopyOnWriteArrayList       ✓ 迭代器拿到的是快照
     * ```
     * 用普通 list 时，报错位置在测试替身内部，看起来与被测代码毫无关系 ——
     * 实测就是这么发生了一次（`RemoteTtsProviderTest > 被打断时会补发 tts_stop`）。
     */
    val sentEnvelopes: MutableList<WsEnvelope> = CopyOnWriteArrayList()

    val sentAudio: MutableList<ByteArray> = CopyOnWriteArrayList()

    val connectedSessions: MutableList<String> = CopyOnWriteArrayList()
    var closeCount = 0
        private set

    /** 设置后 [send] / [sendAudio] 返回 false，模拟连接已断。 */
    var sendSucceeds: Boolean = true

    override suspend fun connect(sessionId: String) {
        connectedSessions += sessionId
        if (autoConnect) _state.value = NetworkState.CONNECTED
    }

    override fun send(envelope: WsEnvelope): Boolean {
        if (!sendSucceeds) return false
        sentEnvelopes += envelope
        return true
    }

    override fun sendAudio(pcm: ByteArray): Boolean {
        if (!sendSucceeds) return false
        sentAudio += pcm
        return true
    }

    override suspend fun close() {
        closeCount++
        _state.value = NetworkState.DISCONNECTED
    }

    override fun incoming(): Flow<WsFrame> = _frames.asSharedFlow()

    suspend fun pushText(json: String) {
        val envelope = io.github.rockbenben.kidsai.network.WsCodec.decode(json)
            ?: error("测试用的 JSON 无法解析：$json")
        _frames.emit(WsFrame.Text(envelope))
    }

    suspend fun pushFrame(frame: WsFrame) {
        _frames.emit(frame)
    }

    fun setNetworkState(state: NetworkState) {
        _state.value = state
    }
}
