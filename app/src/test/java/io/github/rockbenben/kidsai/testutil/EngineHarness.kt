package io.github.rockbenben.kidsai.testutil

import io.github.rockbenben.kidsai.ai.ChatConfig
import io.github.rockbenben.kidsai.ai.ConversationMemory
import io.github.rockbenben.kidsai.ai.LlmProvider
import io.github.rockbenben.kidsai.ai.MockLlmProvider
import io.github.rockbenben.kidsai.ai.RemoteChatEngine
import io.github.rockbenben.kidsai.ai.RuleBasedSafetyFilter
import io.github.rockbenben.kidsai.asr.AsrEngine
import io.github.rockbenben.kidsai.asr.AsrResult
import io.github.rockbenben.kidsai.asr.AsrState
import io.github.rockbenben.kidsai.audio.AudioFocusManager
import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.audio.AudioRecorder
import io.github.rockbenben.kidsai.classifier.RuleBasedSpeechClassifier
import io.github.rockbenben.kidsai.classifier.SpeechClassifier
import io.github.rockbenben.kidsai.conversation.ConversationConfig
import io.github.rockbenben.kidsai.conversation.ConversationEngine
import io.github.rockbenben.kidsai.conversation.ConversationEngineImpl
import io.github.rockbenben.kidsai.conversation.ConversationState
import io.github.rockbenben.kidsai.conversation.SessionMetricsReport
import io.github.rockbenben.kidsai.data.conversation.InMemoryConversationHistoryRepository
import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.tts.DefaultTtsEngine
import io.github.rockbenben.kidsai.tts.TtsConfig
import io.github.rockbenben.kidsai.tts.TtsProvider
import io.github.rockbenben.kidsai.turn.DefaultTurnDetector
import io.github.rockbenben.kidsai.turn.TurnConfig
import io.github.rockbenben.kidsai.vad.VadConfig
import io.github.rockbenben.kidsai.vad.VadEngine
import io.github.rockbenben.kidsai.vad.VadResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 假音频源。
 *
 * 让整条链路（AudioRecorder → VAD → ASR → TurnDetector → LLM → TTS）
 * 可以在 JVM 上被完整驱动，不需要真机、不需要麦克风、不需要后端。
 */
internal class FakeAudioRecorder(
    override val format: AudioFormat = AudioFormat.PCM_16K_MONO,
    /**
     * 见 [AudioRecorder.chunkDurationMs]。
     *
     * 做成可注入是为了能钉住**那条线**：界面上「约 M 毫秒」的换算
     * 必须跟着**采集器**走，而不是跟着某个配置里的另一个 20。
     */
    override var chunkDurationMs: Int = EngineHarness.CHUNK_MS.toInt(),
) : AudioRecorder {

    private val chunks = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = CHUNK_BUFFER,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )

    private val _inputLevel = MutableStateFlow(0f)
    private val _droppedChunks = MutableStateFlow(0L)
    private val _failureReason = MutableStateFlow<String?>(null)

    override val inputLevel: StateFlow<Float> = _inputLevel.asStateFlow()
    override val droppedChunks: StateFlow<Long> = _droppedChunks.asStateFlow()
    override val failureReason: StateFlow<String?> = _failureReason.asStateFlow()

    @Volatile
    private var recording = false

    override val isRecording: Boolean get() = recording

    /**
     * 见 [AudioRecorder.audioSourceName] / [AudioRecorder.echoCancellationActive]
     * / [AudioRecorder.actualSampleRateHz]。
     *
     * 做成可注入是为了能钉住**那条线**：引擎有没有把它们送到调试状态上。
     * 只测「引擎读了它」是不够的 —— 真正会断的是中间那一行。
     */
    override var actualSampleRateHz: Int = 0
    override var audioSourceName: String = ""
    override var echoCancellationActive: Boolean = false

    /**
     * 模拟「麦克风在会话中途意外中断」。
     *
     * 真机上对应的是 `AudioRecord.read()` 抛异常或返回负值（来电、别的应用抢麦克风、
     * 音频服务重启）。真机上没法稳定复现，所以在这里制造。
     */
    fun failWith(reason: String = "读取音频返回错误码 -3") {
        recording = false
        _failureReason.value = reason
    }

    override suspend fun start() {
        _failureReason.value = null
        recording = true
    }

    /**
     * 停止时故意慢一点。
     *
     * 用来**确定性地**复现「停完立刻启」的竞态：`stopInternal` 还在跑的时候，
     * 紧接着的 `start()` 会看到状态仍是 Listening，从而被守卫丢掉 ——
     * 而真实的 `AudioRecord.stop()` 确实不是瞬时的。
     */
    var stopDelayMs: Long = 0

    override suspend fun stop() {
        if (stopDelayMs > 0) delay(stopDelayMs)
        recording = false
    }

    override fun audioFlow(): Flow<ByteArray> = chunks.asSharedFlow()

    override fun release() {
        recording = false
    }

    /** 推一块 20ms 的 PCM（16kHz / mono / 16-bit = 640 字节）。 */
    suspend fun emitChunk(bytes: ByteArray = ByteArray(CHUNK_BYTES)) {
        chunks.emit(bytes)
    }

    fun setInputLevel(level: Float) {
        _inputLevel.value = level
    }

    /**
     * 模拟「设备跟不上、音频在丢」。
     *
     * 真机上对应的是 `AudioChunkBus` 在消费者追不上时丢弃的块数。
     * 暴露成方法是为了能钉住**那条线**：计数器 → `_debug.droppedChunks` →
     * **刷新降级列表** → 界面上的横幅。少了中间那一步的话，
     * 纯函数测试照样全绿，而横幅永远不出现（实测就是这个缺口）。
     */
    fun simulateDroppedChunks(count: Long) {
        _droppedChunks.value = count
    }

    companion object {
        const val CHUNK_BYTES = 640

        private const val CHUNK_BUFFER = 4096
    }
}

/** 假的音频焦点管理。 */
internal class FakeAudioFocusManager : AudioFocusManager {

    @Volatile
    private var focused = false

    override val hasFocus: Boolean get() = focused

    override fun requestFocus(): Boolean {
        focused = true
        return true
    }

    override fun abandonFocus() {
        focused = false
    }
}

/**
 * 可脚本控制的 VAD。
 *
 * 测试里直接指定「接下来的音频算人声还是静音」，
 * 于是时序相关的用例不需要依赖真实音频。
 */
internal class ScriptedVadEngine : VadEngine {

    override val name: String = "scripted"

    @Volatile
    var speech: Boolean = false

    /** 每次调用都会 +1，用来断言音频确实流到了 VAD。 */
    @Volatile
    var processedFrames: Int = 0
        private set

    override fun process(audio: ByteArray): VadResult {
        processedFrames++
        return VadResult(speech = speech, confidence = if (speech) 0.9f else 0.02f)
    }

    override fun reset() = Unit
}

/** 假的 ASR：记录每一次 utterance，并允许测试注入识别结果。 */
internal class FakeAsrEngine : AsrEngine {

    override val name: String = "fake"

    @Volatile
    override var sessionId: String? = "session_test"

    private val _state = MutableStateFlow<AsrState>(AsrState.Ready)
    override val state: StateFlow<AsrState> = _state.asStateFlow()

    private val _results = MutableSharedFlow<AsrResult>(
        replay = 0,
        extraBufferCapacity = RESULT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    var startedCount: Int = 0
        private set

    var stoppedCount: Int = 0
        private set

    /** 每次 beginUtterance 收到的 pre-roll 字节数。 */
    val preRollSizes: MutableList<Int> = java.util.concurrent.CopyOnWriteArrayList()

    /** 送进来的音频总字节数。 */
    @Volatile
    var audioBytesSent: Long = 0
        private set

    var utteranceEnds: Int = 0
        private set

    /** 收到过多少条识别结果（partial + final）。 */
    @Volatile
    var resultCount: Int = 0
        private set

    override suspend fun start() {
        startedCount++
        _state.value = AsrState.Ready
    }

    override suspend fun stop() {
        stoppedCount++
        _state.value = AsrState.Idle
    }

    override fun beginUtterance(preRoll: ByteArray) {
        preRollSizes += preRoll.size
        audioBytesSent += preRoll.size
    }

    override fun sendAudio(audio: ByteArray) {
        audioBytesSent += audio.size
    }

    override fun endUtterance() {
        utteranceEnds++
    }

    override fun results(): Flow<AsrResult> = _results.asSharedFlow()

    /**
     * @param confidence `null` 表示**这条路给不出置信度** —— 直连云端不返回它，
     *   本机识别的中间结果也没有。⚠️ 它**不是**「置信度很低」，
     *   所以这个参数默认给了值、但允许显式传 `null`（见 `AsrResult.confidence`）。
     */
    suspend fun emitPartial(text: String, confidence: Float? = DEFAULT_PARTIAL_CONFIDENCE) {
        resultCount++
        _results.emit(AsrResult(text = text, isFinal = false, confidence = confidence, startTimeMs = 0, endTimeMs = 0))
    }

    /** 见 [emitPartial] 对 `confidence` 的说明。 */
    suspend fun emitFinal(text: String, confidence: Float? = DEFAULT_FINAL_CONFIDENCE) {
        resultCount++
        _results.emit(AsrResult(text = text, isFinal = true, confidence = confidence, startTimeMs = 0, endTimeMs = 0))
    }

    fun setState(state: AsrState) {
        _state.value = state
    }

    companion object {
        private const val RESULT_BUFFER = 64

        /** 假 ASR 默认给的置信度。**只在这里写一次** —— 见 [emitPartial] / [speak]。 */
        const val DEFAULT_PARTIAL_CONFIDENCE = 0.6f
        const val DEFAULT_FINAL_CONFIDENCE = 0.92f
    }
}

/**
 * 把整个 ConversationEngine 装起来的测试脚手架（方案 §101）。
 *
 * 时序全部调短，让「停顿 → 判断 → 结束」这条链路能在几百毫秒内跑完，
 * 否则每个用例都要等 1.8 秒以上。
 */
internal class EngineHarness(
    turnConfig: TurnConfig = FAST_TURN_CONFIG,
    vadConfig: VadConfig = FAST_VAD_CONFIG,
    llmProvider: LlmProvider = MockLlmProvider(),
    ttsProviders: List<TtsProvider>? = null,
    chatConfig: ChatConfig = ChatConfig(timeoutMs = 2_000),
    ttsConfig: TtsConfig = FAST_TTS_CONFIG,
    /**
     * 「本该正常工作、实际退而求其次」的地方（方案 §86）。
     *
     * 暴露成参数是为了能测住**降级真的会被送到界面上** ——
     * 这是用户遇到「我说话它不理我」时唯一的线索来源，
     * 断在这里的话，界面上什么都不会显示，看起来就像功能没做。
     */
    degradationProvider: () -> List<String> = { emptyList() },
    /**
     * 后端自述的问题（运行期才拿得到）。
     *
     * 暴露成参数是为了能测住「后端跑 mock ASR 时用户会被明确告知」——
     * 不说的话，屏幕上出现的固定台词只会被当成「识别坏了」。
     */
    backendIssues: Flow<List<String>> = emptyFlow(),
    /**
     * 声音分类（方案 §16）。
     *
     * 默认是**真的规则版** —— 它只看文本/置信度/时长，所以大多数用例
     * 不需要注入假实现（喂一句「咳咳」就能走到那条分支）。
     *
     * 需要受控实现的情况只有一种：要验「分类器说不能回复 → 引擎真的没调 LLM」，
     * 而这条链子不该依赖规则版的词表（词表会随真机反馈调整）。
     */
    speechClassifier: SpeechClassifier = RuleBasedSpeechClassifier(),
    /**
     * 采集器的块长（毫秒），见 [AudioRecorder.chunkDurationMs]。
     *
     * ⚠️ 必须在**引擎构造之前**定下来：`_debug.chunkMs` 在构造时写一次，
     * 因为真实采集器上块长就是一个构造参数、运行期不会变。
     * （与 `audioSourceName` / `actualSampleRateHz` 不同 —— 那几个只有
     * `start()` 之后才知道，所以是每次会话开始时读。）
     */
    chunkDurationMs: Int = CHUNK_MS.toInt(),
) : AutoCloseable {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val audioRecorder = FakeAudioRecorder(chunkDurationMs = chunkDurationMs)
    val audioPlayer = FakeAudioPlayer()
    val audioFocus = FakeAudioFocusManager()
    val vad = ScriptedVadEngine()
    val asr = FakeAsrEngine()
    val llm = llmProvider
    val history = InMemoryConversationHistoryRepository()

    /** 当前设置。测试可以直接改它，验证「改了设置真的会生效」（方案 §71）。 */
    @Volatile
    var settings: AppSettings = AppSettings()

    /** 记录收到的指标上报（方案 §58）。 */
    val metricsReports: MutableList<SessionMetricsReport> =
        java.util.concurrent.CopyOnWriteArrayList()

    /**
     * 默认的假 TTS。
     *
     * 暴露出来是为了让测试能调它的延迟参数：把 [FakeTtsProvider.delayBeforeFirstChunkMs]
     * 与 [FakeTtsProvider.delayBetweenChunksMs] 调大一点，
     * `PreparingResponse` 与 `Speaking` 这两个中间状态才不会被 StateFlow 合并掉。
     *
     * 默认给 3 块音频而不是 1 块 —— 只有 1 块的话播放会瞬间结束，
     * `Speaking` 存在的时间以微秒计，collector 永远看不到。
     */
    val fakeTts: FakeTtsProvider = FakeTtsProvider(
        chunks = listOf(ByteArray(320), ByteArray(320), ByteArray(320)),
    )

    val turnDetector = DefaultTurnDetector(turnConfig)
    val chatEngine = RemoteChatEngine(llm, RuleBasedSafetyFilter(), chatConfig)
    val ttsEngine = DefaultTtsEngine(
        providers = ttsProviders ?: listOf(fakeTts),
        audioPlayer = audioPlayer,
        scope = scope,
        format = audioRecorder.format,
        config = ttsConfig,
    )

    val engine: ConversationEngine = ConversationEngineImpl(
        audioRecorder = audioRecorder,
        audioPlayer = audioPlayer,
        audioFocusManager = audioFocus,
        vadEngine = vad,
        asrEngine = asr,
        turnDetector = turnDetector,
        chatEngine = chatEngine,
        ttsEngine = ttsEngine,
        memory = ConversationMemory(history),
        metricsReporter = { metricsReports += it },
        settingsProvider = { settings },
        degradationProvider = degradationProvider,
        backendIssues = backendIssues,
        // 声音分类（方案 §16）。默认用真的规则版 —— 这一层不需要假实现就能测
        // （「咳咳」这种文本喂进去就行）。要测「分类器说不该回复 → 引擎真的没调
        // LLM」时才换成受控的假实现，见 EngineHarness 的构造参数。
        speechClassifier = speechClassifier,
        config = ConversationConfig(vad = vadConfig, turn = turnConfig, chat = chatConfig, tts = ttsConfig),
        vadConfig = vadConfig,
        turnConfig = turnConfig,
    )

    val state: ConversationState get() = engine.observeState().value

    /**
     * 全程记录状态迁移。
     *
     * 失败时把它打出来，就能直接看到「状态在什么时候、被哪个事件带走了」，
     * 而不是只看到一个静止的终态。
     */
    private val stateHistory = java.util.concurrent.CopyOnWriteArrayList<ConversationState>()

    init {
        scope.launch { engine.observeState().collect { stateHistory += it } }
    }

    /** 状态迁移历史（已去掉连续重复）。 */
    fun stateTrail(): List<String> =
        stateHistory.mapNotNull { it::class.simpleName }.fold(mutableListOf()) { acc, name ->
            if (acc.lastOrNull() != name) acc.add(name)
            acc
        }

    /**
     * 等状态满足条件；超时时把整条链路的关键信息一起报出来。
     *
     * 集成测试里最怕的就是「等待条件超时」这种没有上下文的失败 ——
     * 到底是 VAD 没触发、turn 没结束、LLM 没回、还是 TTS 没出声，完全看不出来。
     */
    suspend fun awaitState(
        timeoutMs: Long = 6_000,
        description: String,
        predicate: (ConversationState) -> Boolean,
    ) {
        try {
            awaitUntil(timeoutMs) { predicate(state) }
        } catch (e: AssertionError) {
            val debug = engine.observeDebugState().value
            throw AssertionError(
                "$description 未满足：当前 $state；" +
                    "历史 ${stateTrail()}；" +
                    "TTS=${ttsEngine.state.value}；" +
                    "LLM 调用=${llmCallCount()} 次；" +
                    "VAD 帧=${vad.processedFrames}；" +
                    "播放写入=${audioPlayer.written.size} 块；" +
                    "turn=${debug.turnDecision}/${debug.turnReason}；" +
                    "分段：active=${debug.vadSegmentActive} speech=${debug.vadSpeech} " +
                    "silence=${debug.vadSilenceMs}ms；" +
                    "ASR：utterance=${asr.preRollSizes.size} end=${asr.utteranceEnds} " +
                    "结果=${asr.resultCount}",
                e,
            )
        }
    }

    private fun llmCallCount(): Int = (llm as? MockLlmProvider)?.requests?.size ?: -1

    // -----------------------------------------------------------------------
    // 驱动
    // -----------------------------------------------------------------------

    /**
     * 启动引擎并等到 Listening，同时确认音频管道真的开始收帧。
     *
     * ⚠️ **如果上一场还没停完，先等它停干净。**
     *
     * `start()` / `stop()` 都是异步的（非挂起，只把活儿丢给协程），
     * 所以「停完立刻启」时，`state is Listening` 会因为**旧会话**的状态立刻成立 ——
     * 于是这个方法在 start 真正执行之前就返回了，测试读到的是上一场的状态。
     *
     * （这个坑是写「新会话不会带着上一场的告警」那条用例时踩到的：
     *  断言一直红，而原因既不在被测代码也不在断言，在脚手架。）
     */
    fun startAndAwaitListening(timeoutMs: Long = 3_000) {
        if (state !is ConversationState.Idle) {
            awaitUntil(timeoutMs) { state is ConversationState.Idle }
        }
        engine.start()
        awaitUntil(timeoutMs) { state is ConversationState.Listening }
        warmUpPipeline(timeoutMs)
    }

    /**
     * 等音频管道真正开始收帧。
     *
     * 状态到 Listening 只说明引擎起来了，而音频管道的订阅是异步的。
     * 如果此时就推音频，会被 SharedFlow 直接丢掉（replay = 0），
     * 于是 VAD 永远收不到 SpeechStarted —— 测试会以 10% 左右的概率随机失败。
     *
     * 引擎内部已经用 `CoroutineStart.UNDISPATCHED` 让订阅同步完成，
     * 这里再确认一次：万一哪天那个细节被改掉了，会立刻在这里报出清楚的错误，
     * 而不是退化成一个难查的 flaky。
     */
    private fun warmUpPipeline(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (vad.processedFrames == 0 && System.currentTimeMillis() < deadline) {
            runBlocking { repeat(3) { audioRecorder.emitChunk() } }
            Thread.sleep(POLL_MS)
        }
        check(vad.processedFrames > 0) {
            "音频管道没有起来：推了音频但 VAD 一帧都没收到"
        }
    }

    /**
     * 等音频管道把**已经推入的块**全部处理完。
     *
     * ## ⚠️ 为什么需要它（实测踩过）
     *
     * `pushSpeech()` / `pushSilence()` 是**同步**把块塞进队列的，而引擎在
     * 另一个协程里消费。所以「推完」不等于「处理完」——
     * 紧接着断言「引擎做了什么」，很可能是在**还没处理到那些块**的时候断言的，
     * 于是「什么都没发生」被当成「引擎正确地什么都没做」，测试**看起来通过、
     * 其实什么都没验**。
     *
     * 实测：一条「短促响动不该打断 AI」的用例，加了这个变异
     * （把 AI 说话时的门槛调回和平时一样）之后**照样通过** ——
     * 因为它的等待条件被 `startAiSpeaking()` 残留的静音帧满足了。
     *
     * ## 判据是「安静了一段时间」，不是睡固定时长
     *
     * 帧数**一段时间内不再增长**才算排空。这样机器快慢都成立；
     * 睡固定时长则在满载机器上必错（而 CI 永远是满载的）。
     */
    suspend fun awaitAudioDrained(quietMs: Long = 120, timeoutMs: Long = 3_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = vad.processedFrames
        var quietSince = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS)
            val now = vad.processedFrames
            if (now != last) {
                last = now
                quietSince = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - quietSince >= quietMs) {
                return
            }
        }
    }

    /**
     * 推一段人声。
     *
     * 默认 240ms 而不是「刚好够」：VAD 分段器判 SpeechStarted 需要
     * minSpeechMs（64ms）+ 前后余量，推得刚好卡在阈值边缘会让测试随机失败。
     * 多推一点没有任何副作用 —— TurnDetector 看的是真实时钟，不是音频长度。
     *
     * ## ⚠️ 它是一个**标志**，不是「把这段音频标记成人声」
     *
     * `pushSpeech` / `pushSilence` 只是把 `vad.speech` 这个**布尔标志**改掉，
     * 而那个标志是在**引擎处理到那一帧时**才读的。所以：
     *
     * ```kotlin
     * harness.pushSpeech(160)
     * harness.pushSilence()      // ← 引擎还没处理到上面那 8 块
     * // 结果：这 24 块全部按「静音」处理，一次 SpeechStarted 都不会发生
     * ```
     *
     * 症状是**测试通过但什么都没验**（实测踩过：一条「短促响动不该打断 AI」
     * 的用例就是这么写的，加了变异之后照样绿）。
     *
     * 正确写法：两段之间用 [awaitAudioDrained] 排空。
     * 或者用 [speak] —— 它内部等到了 pre-roll 被记录，所以是安全的。
     */
    suspend fun pushSpeech(durationMs: Long = 240) {
        vad.speech = true
        push(durationMs)
    }

    /** 推一段静音。同样刻意多推，理由见 [pushSpeech]。 */
    suspend fun pushSilence(durationMs: Long = 320) {
        vad.speech = false
        push(durationMs)
    }

    /**
     * 说话，并等引擎**真的进入了这一段**（`ChildSpeaking`）。
     *
     * ## ⚠️ 为什么必须等到状态真的变了，而不只是「ASR 收到了」
     *
     * 等 pre-roll 数量增加**不足以**说明引擎已经进入这一段：
     * 引擎里 `beginUtterance(preRoll)` 就在 `dispatch(SpeechStarted)` 的
     * **前一行**，所以这个等待可能在那次状态迁移之前就满足。
     *
     * 于是 `speak()` 返回时状态可能还是 `Listening`，而调用方紧接着
     * `pushSilence()` —— 后果是 `SpeechStarted` 与 `SpeechEnded` 挤在一起，
     * 中间那个 `ChildSpeaking` 被 `StateFlow` 合并掉。实测到两种表现：
     *
     * ```text
     * 断言状态链的用例   → 链里少一个 ChildSpeaking（约 1/8 概率）
     * 多轮循环的用例     → 下一轮撞进还没结束的 turn，
     *                      speak() 等不到新的 SpeechStarted，
     *                      报成「VAD 没有判定出 SpeechStarted」（约 50% 概率）
     * ```
     *
     * 两者都是**同一个错位**，而且报错方向都指向「VAD 没收到」——
     * 一个和真相无关的地方。
     *
     * 等 `ChildSpeaking` 不会被过期的值满足：调用 `speak()` 之前，
     * 引擎处在 `Listening` / `Idle` / `Speaking`，都不是它。
     */
    suspend fun speak(
        text: String,
        isFinal: Boolean = true,
        /**
         * 这一份识别结果带的置信度。`null` = **这条路给不出**（不是「很低」）。
         * 默认沿用 [FakeAsrEngine] 那两个常量，**不在这里再写一遍**。
         */
        confidence: Float? = if (isFinal) {
            FakeAsrEngine.DEFAULT_FINAL_CONFIDENCE
        } else {
            FakeAsrEngine.DEFAULT_PARTIAL_CONFIDENCE
        },
    ) {
        // 等 pre-roll 数量「增加」而不是「非空」：
        // 多轮对话里第一次之后就永远非空了，那样会漏掉等待。
        val before = asr.preRollSizes.size
        pushSpeech()
        try {
            awaitUntil { asr.preRollSizes.size > before }
        } catch (e: AssertionError) {
            throw AssertionError(
                "VAD 没有判定出 SpeechStarted：当前 ${state}，" +
                    "VAD 收到 ${vad.processedFrames} 帧，speech=${vad.speech}",
                e,
            )
        }
        if (isFinal) asr.emitFinal(text, confidence) else asr.emitPartial(text, confidence)

        // 见上面的说明：等到状态真的变了才返回。
        awaitState(3_000, "引擎应当进入 ChildSpeaking（这一段真的开始了）") {
            it is ConversationState.ChildSpeaking
        }
    }

    /**
     * 开始记录状态迁移。
     *
     * 返回一个「取当前快照」的函数，用来断言整条状态链真的按顺序走过。
     */
    fun recordStates(): () -> List<ConversationState> {
        val seen = java.util.concurrent.CopyOnWriteArrayList<ConversationState>()
        scope.launch { engine.observeState().collect { seen += it } }
        // 等订阅建立，否则会漏掉最开始几次迁移
        Thread.sleep(80)
        return { seen.toList() }
    }

    private suspend fun push(durationMs: Long) {
        val chunkCount = (durationMs / CHUNK_MS).toInt().coerceAtLeast(1)
        repeat(chunkCount) { audioRecorder.emitChunk() }
    }

    fun stop() = engine.stop()

    override fun close() {
        engine.release()
        scope.cancel()
    }

    companion object {
        /** 20ms @ 16kHz/mono/16-bit。 */
        const val CHUNK_MS = 20L

        /** 轮询间隔。 */
        const val POLL_MS = 10L

        /**
         * 测试用的快时序。
         *
         * 比例与生产默认值一致（短静音 < 基础等待 < 兜底），只是整体缩短，
         * 这样「停顿多久才算说完」这条逻辑还是被真实地走了一遍。
         */
        val FAST_TURN_CONFIG = TurnConfig(
            // ⚠️ 必须**大于** FAST_VAD_CONFIG.minSilenceMs（96）——
            // `ConversationConfig` 的 init 会校验这一条，不满足就整条链路起不来。
            // 这个关系是真实的：回合判定只在 VAD 判出 SpeechEnded 之后才开始跑。
            shortSilenceMs = 150,
            baseSilenceTimeoutMs = 150,
            maxContinuationWaitMs = 600,
            minAdaptiveWaitMs = 150,
            // ⚠️ 「拿不准时额外等多久」也要一起缩小。
            //
            // 不缩的话会撞上 `base + extra <= max` 这条校验（那一支必须在兜底上限
            // 之前到达，否则等于没生效）—— 而这个配置是**每个场景**都用的，
            // 撞上就是 11 条场景测试一起挂。
            uncertainExtraWaitMs = 200,
            // ⚠️ 「等最终识别结果」的上限也要一起缩小 —— 默认 1500 大于这里的
            // `maxContinuationWaitMs = 600`，会撞上
            // `waitingFinalAsrMaxMs <= maxContinuationWaitMs` 那条校验。
            waitingFinalAsrMaxMs = 200,
        )

        /** VAD 也调短：64ms 人声即触发开始，96ms 静音即触发结束。 */
        val FAST_VAD_CONFIG = VadConfig(
            minSpeechMs = 64,
            minSilenceMs = 96,
        )

        val FAST_TTS_CONFIG = TtsConfig(
            firstAudioTimeoutMs = 500,
            totalTimeoutMs = 2_000,
        )
    }
}
