package io.github.rockbenben.kidsai.asr

import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.network.NetworkState
import io.github.rockbenben.kidsai.network.ServerErrorOwner
import io.github.rockbenben.kidsai.network.ownerOf
import io.github.rockbenben.kidsai.network.WebSocketClient
import io.github.rockbenben.kidsai.network.WsCodec
import io.github.rockbenben.kidsai.network.WsEnvelope
import io.github.rockbenben.kidsai.network.WsFrame
import io.github.rockbenben.kidsai.util.Logger
import io.github.rockbenben.kidsai.util.Time
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 通过自建 Backend 的 WebSocket 通道做远程识别（方案 §38 / §97）。
 *
 * 上行时序：
 * ```text
 * connect → session.start
 * beginUtterance → audio.start（带 sampleRate / channels / encoding）
 *               → 若干 Binary Frame（裸 PCM，方案 §40）
 * endUtterance  → audio.end
 * ```
 *
 * 下行：`speech.partial` / `speech.final` → [AsrResult]，`error` → [AsrState.Failed]。
 *
 * 红线（方案 §45）：这里**只有**自建 Backend 的地址，
 * 任何第三方 ASR 的 API Key 都不允许出现在客户端。
 */
class RemoteAsrProvider(
    private val client: WebSocketClient,
    private val scope: CoroutineScope,
    private val format: AudioFormat = AudioFormat.PCM_16K_MONO,
) : AsrProvider {

    override val name: String = NAME

    private val _state = MutableStateFlow<AsrState>(AsrState.Idle)

    override val state: StateFlow<AsrState> = _state.asStateFlow()

    private val _results = MutableSharedFlow<AsrResult>(
        replay = 0,
        extraBufferCapacity = RESULT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private var sessionId: String? = null
    private var sequence: Long = 0L

    private var utteranceOpen = false
    private var utteranceStartMs = 0L

    private var collectorsJob: Job? = null

    override fun results(): Flow<AsrResult> = _results.asSharedFlow()

    override suspend fun open(sessionId: String) {
        this.sessionId = sessionId
        sequence = 0L
        utteranceOpen = false
        _state.value = AsrState.Connecting

        startCollectors()
        client.connect(sessionId)
    }

    override fun beginUtterance() {
        if (utteranceOpen) return
        utteranceOpen = true
        utteranceStartMs = Time.monotonicMs()

        val id = sessionId ?: return
        client.send(WsCodec.audioStart(id, format, sequence++, Time.wallClockMs()))
    }

    override fun sendAudio(audio: ByteArray) {
        if (!utteranceOpen || audio.isEmpty()) return
        if (!client.sendAudio(audio)) {
            // 连接不可用时静默丢弃：音频是流式的，堆积起来只会更糟（方案 §84）。
            Logger.d(TAG) { "连接不可用，丢弃 ${audio.size} 字节音频" }
        }
    }

    override fun endUtterance() {
        if (!utteranceOpen) return
        utteranceOpen = false

        val id = sessionId ?: return
        client.send(WsCodec.audioEnd(id, sequence++, Time.wallClockMs()))
    }

    override suspend fun close() {
        endUtterance()
        collectorsJob?.cancel()
        collectorsJob = null
        client.close()
        sessionId = null
        _state.value = AsrState.Idle
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private fun startCollectors() {
        if (collectorsJob?.isActive == true) return
        collectorsJob = scope.launch {
            launch { observeConnection() }
            launch { collectFrames() }
        }
    }

    /**
     * 把底层连接状态映射成 ASR 状态，并在连上的那一刻发 session.start。
     *
     * ## ⚠️ 顺序：**先发 `session.start`，再置 `Ready`**
     *
     * 原来这里是反的（先置状态、后发消息），而 `AsrState.Ready` 的文档写着
     * 「连接可用，**可以送音频**」—— 也就是说观察者拿它当前置条件是**被允许的**。
     * 顺序反了之后那个前置条件保证不了任何东西：观察者可以在
     * `session.start` 还没发出去的时候就送 `audio.start`，
     * 而服务端会收到一个「没有会话的音频段」。
     *
     * 这不是理论问题 —— 它被一条**偶发失败的用例**报出来了：
     * ```text
     * expected:<[session.start, audio.start, audio.end]>
     *  but was:<[audio.start, audio.end, session.start]>
     * ```
     * 那条用例的断言本来就是对的方向，只是它偶发 —— 因为被测代码的顺序**真的是错的**。
     * 改成先发消息之后，那条用例变成确定性的。
     */
    private suspend fun observeConnection() {
        client.state.collect { network ->
            val previous = _state.value

            val justConnected = network == NetworkState.CONNECTED && previous !is AsrState.Ready
            if (justConnected) {
                sessionId?.let { id ->
                    client.send(WsCodec.sessionStart(id, Time.wallClockMs()))
                    Logger.i(TAG) { "ASR 会话已建立：$id" }
                }
            }

            // 状态放在**发完之后** —— 这样 `Ready` 才真的等于「会话已建立」。
            _state.value = network.toAsrState()
        }
    }

    private suspend fun collectFrames() {
        client.incoming().collect { frame ->
            when (frame) {
                is WsFrame.Text -> handleEnvelope(frame.envelope.type, frame.envelope)
                // 二进制下行是 Phase 6 的 TTS 音频，本层不处理。
                is WsFrame.Binary -> Unit
            }
        }
    }

    private suspend fun handleEnvelope(type: String, envelope: WsEnvelope) {
        val transcript = WsCodec.parseTranscript(envelope)
        if (transcript != null) {
            _results.emit(
                AsrResult(
                    text = transcript.text,
                    isFinal = transcript.isFinal,
                    confidence = transcript.confidence,
                    startTimeMs = transcript.startTimeMs,
                    endTimeMs = transcript.endTimeMs.takeIf { it > 0 } ?: elapsedSinceUtterance(),
                ),
            )
            Logger.d(TAG) {
                "识别结果 type=$type isFinal=${transcript.isFinal} 文本长度=${transcript.text.length}"
            }
            return
        }

        val error = WsCodec.parseError(envelope)
        if (error != null) {
            Logger.w(TAG) { "服务端报错：${error.code} / ${error.message}" }

            // ⚠️ 只有**属于识别**的报错才算识别失败。
            //
            // 三个 `Remote*Provider`（ASR / LLM / TTS）共用**同一条** WebSocket，
            // 每个都订阅了它的消息 —— 照单全收的话，后端发一句
            // `llm_unavailable`（用户的对话密钥填错了）会被显示成
            // 「孩子说的话识别不出来」，并把用户指去改「设置 → 语音识别」。
            // **归因和出路都指错了方向。** 见 [ServerErrorOwner]。
            if (ownerOf(error.code) == ServerErrorOwner.Asr) {
                _state.value = AsrState.Failed(error.message)
            } else {
                Logger.d(TAG) { "这条报错不属于识别（${error.code}），留给对应的那一路" }
            }
        }
    }

    private fun elapsedSinceUtterance(): Long =
        if (utteranceStartMs > 0) Time.monotonicMs() - utteranceStartMs else 0L

    private fun NetworkState.toAsrState(): AsrState = when (this) {
        NetworkState.CONNECTED -> AsrState.Ready
        NetworkState.CONNECTING, NetworkState.RECONNECTING -> AsrState.Connecting
        NetworkState.DISCONNECTED -> AsrState.Idle
        NetworkState.FAILED -> AsrState.Failed("无法连接语音服务")
        // 不能退化成 Idle：那会让「没配地址」看起来像「一切正常」。
        // 这条文案会一路走到界面上，用户照着做就能自己解决。
        // ⚠️ 用**界面上确切的那一栏名字**（「自建后端地址」），
        // 否则用户去设置里找一个叫「服务器地址」的输入框，找不到。
        // 顺带给替代路 —— 走本机识别不需要后端。
        NetworkState.NOT_CONFIGURED -> AsrState.Failed(
            "还没配置「自建后端地址」—— 去「设置」里填一个，或者改用本机识别",
        )
    }

    companion object {
        const val NAME = "remote"

        private const val TAG = "RemoteAsr"

        /** 结果缓冲：ASR 出结果的速度远慢于音频帧，64 足够。 */
        private const val RESULT_BUFFER = 64
    }
}
