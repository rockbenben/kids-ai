package io.github.rockbenben.kidsai.realtime

import io.github.rockbenben.kidsai.ai.ChatMessage
import io.github.rockbenben.kidsai.ai.Role
import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.audio.AudioPlayer
import io.github.rockbenben.kidsai.audio.AudioRecorder
import io.github.rockbenben.kidsai.audio.PcmResampler
import io.github.rockbenben.kidsai.conversation.ConversationDebugState
import io.github.rockbenben.kidsai.conversation.ConversationEngine
import io.github.rockbenben.kidsai.conversation.ConversationState
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.Logger
import io.github.rockbenben.kidsai.util.Time
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * **实时语音**模式的对话引擎（全双工）。
 *
 * ## 与批式引擎的根本区别
 *
 * ```text
 * 批式（ConversationEngineImpl）
 *   本地 VAD 切段 → 整段上传识别 → 等完整 JSON → 整段合成 → 播放
 *   每一轮都要等上一步「做完」，所以有一个由四段相加决定的下限

 * 实时（本类）
 *   音频流上去，音频流下来 —— 轮次边界由**服务端 VAD** 判断
 *   没有任何一步需要等上一步结束
 * ```
 *
 * 所以这个类**刻意不做**批式引擎做的大部分事：没有本地 VAD、没有分段器、
 * 没有轮次判定、没有 ASR/TTS 编排。那些都在服务端。这里的职责只有三条：
 * ```text
 * ① 把麦克风音频送上去（重采样到服务端要的采样率）
 * ② 把下来的音频播出来
 * ③ 把服务端事件翻译成 [ConversationState]，UI 一行都不用改
 * ```
 *
 * ## ⚠️ 全双工没有「一轮对话」的边界
 *
 * 现有状态机是按轮次建模的（听 → 说 → 想 → 说），而实时是**重叠**的：
 * 服务端可能在孩子还在说话时就开始生成，也可能被打断后立刻重来。
 * 本类的映射是**尽力而为**的近似 —— 它保证的是「界面不会卡在某个状态」，
 * 而不是「每个状态都精确对应一次轮次」。见 [onEvent]。
 */
class RealtimeConversationEngine(
    private val client: RealtimeVoiceClient,
    private val recorder: AudioRecorder,
    private val player: AudioPlayer,
    /**
     * 当前的实时配置。
     *
     * 每次 `start()` 读一次，而不是构造时快照 —— 用户会在设置页里改
     * 地址/模型/密钥，快照的话改完必须重启 App 才生效（而且不会有任何提示）。
     * 返回 `null` 表示「还没配好」。
     */
    private val configProvider: () -> RealtimeConnectionConfig?,
    private val scope: CoroutineScope,
    /** 服务端要的上行采样率。见 [RealtimeProtocol.SessionConfig.inputSampleRateHz]。 */
    private val uplinkSampleRateHz: Int = RealtimeProtocol.OUTPUT_SAMPLE_RATE_HZ,
) : ConversationEngine {

    private val _state = MutableStateFlow<ConversationState>(ConversationState.Idle)
    private val _debug = MutableStateFlow(ConversationDebugState())
    private val _transcript = MutableStateFlow<List<ChatMessage>>(emptyList())

    override fun observeState(): StateFlow<ConversationState> = _state.asStateFlow()
    override fun observeDebugState(): StateFlow<ConversationDebugState> = _debug.asStateFlow()
    override fun observeTranscript(): StateFlow<List<ChatMessage>> = _transcript.asStateFlow()

    /** 下行播放用的格式（服务端给什么就按什么播）。 */
    private val playbackFormat = AudioFormat(sampleRateHz = RealtimeProtocol.OUTPUT_SAMPLE_RATE_HZ)

    /**
     * 麦克风**意外中断**的原因；正常时为 null。
     *
     * 与批式引擎同一套做法：它进的是**降级横幅**，不是一个新字段 ——
     * 横幅是这个项目里唯一「把原因说出来」的渠道。
     */
    @Volatile
    private var micFailure: String? = null

    private var uplinkJob: Job? = null
    private var eventsJob: Job? = null
    private var micJob: Job? = null

    /**
     * 本轮回复的音频输出项 id。
     *
     * 打断时要用它发 `conversation.item.truncate` —— 没有它就没法告诉
     * 服务端「孩子只听到这里」。
     */
    @Volatile
    private var currentItemId: String? = null

    /** 本轮回复到目前为止的文本（`OutputTranscriptDelta` 拼起来）。 */
    @Volatile
    private var responseText: String = ""

    /** 播放是不是已经开始了（决定要不要 `player.start`）。 */
    @Volatile
    private var playbackStarted: Boolean = false

    override fun start() {
        if (_state.value is ConversationState.Listening || uplinkJob != null) {
            Logger.d(TAG) { "start() ignored, current=${_state.value}" }
            return
        }

        val config = configProvider()
        if (config == null) {
            // ⚠️ 必须**说出来**。「还没配好」这个状态下什么都不发生的话，
            // 用户看到的是「点了开始，界面没反应」。
            fail("实时语音还没配好 —— 去设置里选一家、填上密钥")
            return
        }

        _state.value = ConversationState.Starting
        resetSessionScopedState()
        _debug.update { it.copy(realtimeProvider = "realtime:${config.session.model}") }

        // ⚠️ 顺序：**先订阅事件流，再连接**。
        //
        // 反过来的话，连接建立到订阅生效之间到达的事件会被丢掉 ——
        // 而最早到达的正是 `session.created` 与第一批音频。
        // 这个坑这个项目已经踩过三次（录音开头丢帧、TTS 丢 Started）。
        //
        // `UNDISPATCHED` 是必须的：`launch` 默认是异步的，光调换顺序还不够。
        eventsJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.events().collect { onEvent(it) }
        }

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                client.connect(config)
                recorder.start()
            } catch (t: EngineException) {
                fail(t.error.userMessage())
                return@launch
            } catch (t: Throwable) {
                // ⚠️ 同样不能拼 `t.message` —— 它可能是 OkHttp 的
                // 「Failed to connect to /192.168.1.5:8080」之类：既不是中文，
                // 还可能带上内网地址，而这句话会显示在界面上并进诊断报告。
                // 原文留给日志（上面 `Logger.e(TAG, t)` 已经记了），这里只留类名。
                fail("启动失败（${t::class.java.simpleName}）—— 去「设置 → 实时语音」看看这一栏")
                return@launch
            }

            // ⚠️ **必须等真的连上，再开始送音频。**
            //
            // `OkHttpRealtimeVoiceClient.connect()` 里 `newWebSocket()` 是
            // **立刻返回**的（握手在后台做），所以它返回时 socket 还没打开。
            // 这时候就送音频的话：
            // ```text
            // ws.send(audio)   → OkHttp 把消息**排队**（连接还没开）
            // onOpen           → ws.send(session.update)  ← 排在那些音频**后面**
            // ```
            // 于是开头那几十毫秒的音频是在 `session.update` **之前**到的 ——
            // 服务端按**默认格式**解析它们。
            //
            // 对 OpenAI 影响小（默认输入就是 24kHz，正好是我们发的），
            // 但 Qwen-Omni 的默认输入是 **16kHz**，而我们是 24kHz ——
            // 开头那几个字会被解析成一段变调的噪声。
            if (!awaitConnected()) return@launch

            startUplink()
            watchMicrophone()
            _state.value = ConversationState.Listening
        }
    }

    /**
     * 等 WebSocket 真的打开（或明确失败）。见 [start] 里那段说明。
     *
     * @return true = 连上了；false = 失败（已经报过错了，调用方直接返回即可）
     */
    private suspend fun awaitConnected(): Boolean {
        val settled = kotlinx.coroutines.withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            client.state.first {
                it !is RealtimeConnectionState.Connecting && it !is RealtimeConnectionState.Idle
            }
        }
        return when (settled) {
            null -> {
                fail("连接超时（${CONNECT_TIMEOUT_MS / 1000} 秒没连上）—— 检查网络和地址")
                false
            }

            is RealtimeConnectionState.Failed -> {
                fail(settled.reason)
                false
            }

            else -> true
        }
    }

    /**
     * 把麦克风音频重采样后送上去。
     *
     * ⚠️ 必须 `UNDISPATCHED`。`audioFlow()` 是 `replay = 0` 的 SharedFlow ——
     * 普通 `launch` 是异步的，订阅还没建立时麦克风已经在出数据，
     * 那几帧会**直接丢掉**。表现就是项目记录过的那句：
     * 「孩子刚开口的第一个字没了」。
     *
     * 这个坑在这个项目里已经踩过**四次**（录音开头丢帧、TTS 丢 Started、
     * 事件流丢失败通知、这次）。
     */
    private fun startUplink() {
        uplinkJob?.cancel()
        uplinkJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val from = recorder.format.sampleRateHz
            recorder.audioFlow().collect { chunk ->
                val pcm = if (from == uplinkSampleRateHz) {
                    chunk
                } else {
                    // 逐块重采样：块只有 20~40ms，边界处的插值不连续听不出来，
                    // 而攒成大块会让上行延迟增加 —— 那正是要避免的。
                    PcmResampler.resample(chunk, from, uplinkSampleRateHz)
                }
                client.appendAudio(pcm)
            }
        }
    }

    /**
     * 盯着麦克风。
     *
     * ⚠️ 这一条补的是「麦克风中途死了，而整个 App 没有一处会知道」——
     * 采集器读循环挂掉之后不再产出任何音频，界面一切正常，
     * 而孩子说什么都没反应。批式引擎那边也有同样的守卫。
     */
    private fun watchMicrophone() {
        micJob?.cancel()
        micJob = scope.launch {
            recorder.failureReason.collect { reason ->
                if (reason != null) {
                    Logger.w(TAG) { "麦克风故障：$reason" }
                    micFailure = reason
                    _debug.update { it.copy(degradations = degradations()) }
                    // 实时模式下没法「降级到本机识别」（本机那条路在批式引擎里），
                    // 所以这里只能如实报错，让用户去切模式或检查权限。
                    fail("麦克风不可用了（$reason）")
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // 服务端事件 → 状态机
    // -----------------------------------------------------------------------

    private suspend fun onEvent(event: RealtimeProtocol.ServerEvent) {
        Logger.d(TAG) { "事件 ${RealtimeProtocol.describe(event)}" }

        when (event) {
            RealtimeProtocol.ServerEvent.SessionReady -> Unit

            // ★ 打断。服务端已经自己取消了回复，我们要做两件事：
            //   ① 立刻停播（本机的声音必须马上停）
            //   ② 告诉它「孩子只听到这里」
            RealtimeProtocol.ServerEvent.SpeechStarted -> onBargeIn()

            RealtimeProtocol.ServerEvent.SpeechStopped ->
                _state.value = ConversationState.Thinking(responseText)

            RealtimeProtocol.ServerEvent.ResponseStarted ->
                _state.value = ConversationState.Thinking(responseText)

            is RealtimeProtocol.ServerEvent.OutputItemStarted -> currentItemId = event.itemId

            is RealtimeProtocol.ServerEvent.AudioDelta -> onAudio(event.pcm)

            is RealtimeProtocol.ServerEvent.OutputTranscriptDelta -> {
                responseText += event.text
                // 界面跟着 AI 的话走（它说什么就显示什么），
                // 而不是等整句说完再一次性显示。
                if (playbackStarted) {
                    _state.value = ConversationState.Speaking(responseText)
                }
            }

            is RealtimeProtocol.ServerEvent.OutputTranscriptDone -> {
                // `done` 里带的是整句定稿；万一它是空的（服务端只出音频、
                // 或者回复被取消），就用中途累积的那份。
                val finalText = event.text.ifBlank { responseText }
                // ⚠️ 空文本**不能**记进去 —— 否则对话记录里会出现空白气泡。
                // 这条是被测试逼出来的：`done` 事件在「没有语音」时也会发，
                // 而无条件 append 会写一条空消息。
                if (finalText.isNotBlank()) appendTranscript(Role.AI, finalText)
                responseText = finalText
            }

            is RealtimeProtocol.ServerEvent.InputTranscriptDone ->
                if (event.text.isNotBlank()) appendTranscript(Role.CHILD, event.text)

            RealtimeProtocol.ServerEvent.ResponseDone -> finishResponse()

            RealtimeProtocol.ServerEvent.ResponseCancelled -> {
                // 被打断之后孩子正在说话，所以回到 ChildSpeaking；
                // 不是「回到监听」—— 那会让界面看起来像没在听。
                _state.value = ConversationState.ChildSpeaking()
            }

            is RealtimeProtocol.ServerEvent.Failure -> {
                // ⚠️ **原文只进日志，过线的那句要归类。**
                //
                // `event.message` 是**服务商原文**，而它会 1) 红字显示在会话界面上
                // 2) 经 `lastError` 进「复制诊断信息」（用户要贴出去的）。
                // 服务商的错误里经常回显密钥（OpenAI 的 401 就是
                // 「Incorrect API key provided: sk-proj-…」，还带一条 API keys 链接）。
                // 方案 §55 / §56：报告里只给长度与类型，不给内容。
                Logger.w(TAG) { "实时服务端报错：${event.message}" }
                fail(realtimeFailureText(event.message))
            }

            is RealtimeProtocol.ServerEvent.Unknown -> Unit
        }
    }

    private suspend fun onAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        try {
            if (!playbackStarted) {
                player.start(playbackFormat)
                playbackStarted = true
                _state.value = ConversationState.Speaking(responseText)
            }
            player.write(pcm)
        } catch (t: Throwable) {
            // 一块音频写失败不该让整场对话断掉 —— 停掉播放，等下一轮重新 start。
            Logger.w(TAG, t) { "播放失败，本轮剩余音频丢弃" }
            stopPlayback()
        }
    }

    /**
     * 孩子插话。
     *
     * ⚠️ **顺序是关键**：必须先读「已播多久」，再 `stop()`。
     *
     * `stop()` 会释放底层 `AudioTrack`，之后 `playedDurationMs()` 只能返回 0 ——
     * 于是发给服务端的 `audio_end_ms` 是 0，意思是「一个字都没听到」，
     * 而实际上孩子听了一半。服务端会把整句从历史里去掉，
     * 表现是「AI 突然不记得自己刚说过什么」。
     */
    private fun onBargeIn() {
        val playedMs = if (playbackStarted) player.playedDurationMs() else 0L
        val itemId = currentItemId

        stopPlayback()

        if (itemId != null && playedMs > 0) {
            client.truncate(itemId, playedMs)
            Logger.i(TAG) { "孩子插话：已播 ${playedMs}ms，已通知服务端截断" }
        }
        currentItemId = null
        responseText = ""

        _state.value = ConversationState.ChildSpeaking()
    }

    private suspend fun finishResponse() {
        if (playbackStarted) {
            try {
                // `finish()` 会等缓冲里的音频自然播完 —— 不等的话
                // 最后一个字会被切掉，而那是每句话都发生的事。
                player.finish()
            } catch (t: Throwable) {
                Logger.w(TAG, t) { "等待播放结束失败" }
            }
        }
        playbackStarted = false
        currentItemId = null
        responseText = ""
        _state.value = ConversationState.Listening
    }

    private fun stopPlayback() {
        playbackStarted = false
        try {
            player.stop()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "停止播放失败" }
        }
    }

    // -----------------------------------------------------------------------
    // 生命周期
    // -----------------------------------------------------------------------

    override fun interrupt() {
        // 打断是同步路径（方案 §34：< 300ms 内静音），所以先停播再走协程。
        stopPlayback()
        client.cancelResponse()
    }

    override fun stop() {
        scope.launch {
            stopInternal()
            _state.value = ConversationState.Idle
        }
    }

    private suspend fun stopInternal() {
        uplinkJob?.cancelAndJoin()
        uplinkJob = null
        micJob?.cancelAndJoin()
        micJob = null
        eventsJob?.cancelAndJoin()
        eventsJob = null

        stopPlayback()

        runCatching { recorder.stop() }
            .onFailure { Logger.w(TAG, it) { "停止采集失败" } }
        runCatching { client.close() }
            .onFailure { Logger.w(TAG, it) { "关闭连接失败" } }
    }

    override fun release() {
        scope.launch {
            stopInternal()
            runCatching { recorder.release() }
            runCatching { player.release() }
            _state.value = ConversationState.Idle
        }
    }

    // -----------------------------------------------------------------------
    // 内部
    // -----------------------------------------------------------------------

    private fun fail(message: String) {
        Logger.w(TAG) { "实时会话失败：$message" }
        _state.value = ConversationState.Error(message)
        _debug.update { it.copy(lastError = message, degradations = degradations()) }
    }

    /**
     * 这一场该让用户看到的降级项。
     *
     * 判据与批式引擎一致：**这个降级如果发生，用户能不能从界面上知道原因？**
     * 不能的话就要加一条 —— 只写日志等于没有。
     */
    private fun degradations(): List<String> = buildList {
        micFailure?.let { add("麦克风中断了（$it）—— 换一个模式或检查系统权限") }
        if (client.state.value is RealtimeConnectionState.Failed) {
            add("实时语音连接断了 —— 实时模式不会自动重连（会话上下文在连接里），请重新开始")
        }
    }

    private fun appendTranscript(role: Role, text: String) {
        _transcript.update {
            it + ChatMessage(role = role, text = text, timestamp = Time.wallClockMs())
        }
    }

    private fun resetSessionScopedState() {
        _transcript.value = emptyList()
        currentItemId = null
        responseText = ""
        playbackStarted = false
        micFailure = null
        _debug.value = ConversationDebugState(
            // 这两行是「这一场用的是哪条路」的唯一线索 —— 调试面板与诊断报告都读它。
            // 没有它们的话，用户报告「慢」时我看不出他跑的是批式还是实时。
            realtimeProvider = "realtime",
            audioMode = "REALTIME",
            // 实时模式下没有本地 VAD / ASR / 回合判定，把那几栏明确写成「不适用」，
            // 而不是留空 —— 留空看起来像「坏了」。
            vadProvider = "（实时模式：服务端 VAD）",
            asrProvider = "（实时模式：服务端识别）",
            ttsProvider = "（实时模式：服务端合成）",
        )
    }

    /**
     * 把 [EngineError] 翻成给人看的话。
     *
     * 不做这层翻译的话，界面上会出现 `PERMISSION_DENIED` 这种字符串 ——
     * 而那正是这个项目一直在清掉的东西（用户看不懂，也没法据此行动）。
     */
    private fun EngineError.userMessage(): String = when (this) {
        EngineError.MicrophonePermissionDenied -> "没有麦克风权限 —— 去系统设置里给它开一下"
        EngineError.AudioUnavailable -> "麦克风打不开（可能被别的应用占用了）"
        EngineError.NetworkUnavailable -> "网络不通 —— 实时模式必须联网"
        else -> "启动失败（$this）"
    }

    companion object {
        private const val TAG = "RealtimeEngine"

        /**
         * 等 WebSocket 打开的上限。
         *
         * 10 秒是**兜底**：正常握手是几百毫秒。没有上限的话，
         * 一个连不上的地址会让界面永远停在「正在启动」——
         * 而那正是这个项目一直在清掉的那类「什么都不发生」。
         */
        private const val CONNECT_TIMEOUT_MS = 10_000L
    }
}
