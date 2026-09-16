package io.github.rockbenben.kidsai.tts

import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.audio.AudioPlayer
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.Logger
import io.github.rockbenben.kidsai.util.Time
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * [TtsEngine] 的默认实现（方案 §33 / §67 / §100）。
 *
 * 职责：
 * ```text
 * 1. 按顺序尝试 Provider（远端优先，本地兜底）
 * 2. 把 PCM 流写进 AudioPlayer —— 播放控制权始终在本项目手里
 * 3. 汇报播放生命周期事件，供 ConversationEngine 推进状态机
 * ```
 *
 * 四个关键约束：
 *
 * - **[speak] / [append] 不等待播放结束**（方案 §100 要求 7）。
 *   否则 ConversationEngine 会被卡住，孩子在 AI 说话期间插话就没人处理。
 * - **[stop] 同步生效**（方案 §34 / §35 / §63）。
 *   `audioPlayer.stop()` 本身就是同步的，这里不再套任何挂起等待。
 * - **任何失败都降级、不抛异常**（方案 §67 / §100 要求 8 / 10）。
 *   远端挂了就用本地，本地也不行就安静地回到监听。
 * - **一轮回复可以分多次交进来**（[speak] 起头 + 若干 [append] + [endSpeech] 收尾）。
 *   这是为了让 TTS 的**第一句**合成与 LLM 的后续生成重叠 ——
 *   孩子感知到的首字延迟因此少掉一整个「等模型写完」的时间。
 *
 * ## 一轮是怎么被切开的
 *
 * ```text
 * speak("恐龙很大。")      → 建一个会话，把这一句放进队列
 * append("它们吃植物。")   → 再放进队列
 * endSpeech()             → 关上队列，播完就结束这一轮
 * ```
 *
 * 队列是 [Channel] 而不是 `List`：生产端（LLM 的文本回调）与消费端
 * （[runPlayback] 所在的协程）**不在同一个协程里**，
 * 自建后端那条路的增量来自 WebSocket 的收集协程。
 * 用普通 `MutableList` 就是本项目最忌讳的那种跨协程共享可变状态。
 */
class DefaultTtsEngine(
    private val providers: List<TtsProvider>,
    private val audioPlayer: AudioPlayer,
    private val scope: CoroutineScope,
    private val format: AudioFormat = AudioFormat.PCM_16K_MONO,
    config: TtsConfig = TtsConfig(),
) : TtsEngine {

    /** 当前生效的配置。设置改了之后要在下一次会话开始时生效（方案 §71）。 */
    @Volatile
    private var config: TtsConfig = config

    override fun configure(config: TtsConfig) {
        this.config = config
    }

    /**
     * 引擎名字 = 各 Provider 的名字拼起来。
     *
     * ⚠️ 刻意做成**计算属性**，而不是 `val name = ...`（构造时求值一次）。
     *
     * 直连厂商那家的名字里带着当前模型名（见
     * [DirectOpenAiTtsProvider.name]），也就是**要读用户设置**。
     * 而构造时求值意味着「装配这个引擎」会顺带触发一次设置读取 ——
     * 于是装配顺序突然变得要紧：设置提供者声明得晚一点，
     * App 一启动就 NPE（真机上是闪退，而且看不出和设置有什么关系）。
     *
     * 这不是假设：加 `DirectOpenAiTtsProvider` 时正是这样，
     * 一批 Robolectric 用例一起变红。
     *
     * 计算属性把这件事变成惰性的 —— 只有真的有人问「你叫什么」时才去读，
     * 而那时装配早就结束了。
     */
    override val name: String
        get() = if (providers.isEmpty()) DISABLED_NAME else providers.joinToString("+") { it.name }

    private val _state = MutableStateFlow<TtsState>(
        if (providers.isEmpty()) TtsState.Unavailable else TtsState.Idle,
    )

    override val state: StateFlow<TtsState> = _state.asStateFlow()

    private val events = MutableSharedFlow<TtsPlaybackEvent>(
        replay = 0,
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    @Volatile
    private var playJob: Job? = null

    /**
     * 当前这一轮的文本队列。
     *
     * 用 `AtomicReference` 而不是 `@Volatile var`：`append()` 要读它、
     * `speak()` 要「换掉旧的」、`stop()` 要「取走并关掉」——
     * 读改写三步分开写就会有一个窗口，让刚被 `stop()` 取消的那一轮
     * 又收下一句话（孩子刚打断，AI 又冒出一句）。
     */
    private val session = AtomicReference<SpeechSession?>(null)

    override fun playbackEvents(): Flow<TtsPlaybackEvent> = events.asSharedFlow()

    override fun speak(text: String) {
        if (text.isBlank()) return

        // 先收掉上一次（正常流程里不会发生，防御性处理）
        stop()

        val fresh = SpeechSession()
        session.set(fresh)
        fresh.segments.trySend(text)
        playJob = scope.launch { runPlayback(fresh) }
    }

    override fun append(text: String) {
        if (text.isBlank()) return
        session.get()?.offer(text)
    }

    override fun endSpeech() {
        session.get()?.close()
    }

    /**
     * 立即停止。刻意保持同步、无锁等待（方案 §63 要求 < 300ms）。
     */
    override fun stop() {
        val wasActive = playJob != null ||
            _state.value is TtsState.Speaking ||
            _state.value is TtsState.Synthesizing

        playJob?.cancel()
        playJob = null

        // 取走并关掉队列：还在等下一句的 runPlayback 会因此退出循环。
        // 不关的话，那一轮会一直挂在那儿等一个永远不会来的句子。
        session.getAndSet(null)?.close()

        // 这一行就是「让 AI 闭嘴」的全部关键动作，它是同步的。
        audioPlayer.stop()

        _state.value = if (providers.isEmpty()) TtsState.Unavailable else TtsState.Idle

        if (wasActive) {
            events.tryEmit(TtsPlaybackEvent.Stopped)
        }
    }

    override fun isSpeaking(): Boolean = when (_state.value) {
        is TtsState.Speaking, is TtsState.Synthesizing -> true
        else -> false
    }

    override fun setSessionId(sessionId: String?) {
        providers.forEach { it.setSessionId(sessionId) }
    }

    override fun release() {
        stop()
        providers.forEach { provider ->
            if (provider is AutoCloseable) {
                try {
                    provider.close()
                } catch (t: Throwable) {
                    Logger.w(TAG, t) { "关闭 ${provider.name} 失败" }
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    /**
     * 按用户设置筛选可用 Provider（方案 §71）。
     *
     * LOCAL_ONLY 是最强的隐私选项：语音完全不出设备。
     * 代价是本地合成要整段完成才出声，首字延迟更长。
     *
     * ⚠️ REMOTE_ONLY 放行的是「不是本机」的全部，而不是「等于自建后端」。
     * 自建后端与客户端直连**都算云端** —— 只放行自建后端的话，
     * 没搭后端、只填了密钥的用户选了「只用云端」会**完全不出声**：
     * 候选被筛空 → [TtsState.Unavailable]，而他会以为是自己密钥填错了。
     */
    private fun providersForCurrentMode(): List<TtsProvider> = when (config.mode) {
        TtsEngineMode.AUTO -> providers
        TtsEngineMode.REMOTE_ONLY -> providers.filter { it.kind != TtsProviderKind.LOCAL }
        TtsEngineMode.LOCAL_ONLY -> providers.filter { it.kind == TtsProviderKind.LOCAL }
    }

    /**
     * 一轮播放的共享状态。
     *
     * 抽出来是因为一轮里可能有好几句，而「播放器开没开」「第一块音频出现过没有」
     * 「前面哪些 Provider 试过并失败了」都是**整轮**的性质，不是某一句的。
     */
    private class TurnState(
        val candidates: List<TtsProvider>,
        val startedAt: Long,
    ) {
        /**
         * 前面那些候选**试过但失败**的原因。
         *
         * ⚠️ 刻意只记失败，不记「`isAvailable == false` 被跳过」——
         * 后者是「没配云端」这个正常状态（绝大多数用户），记进去会让
         * 每一个没配云端语音的人都看到一条降级横幅。
         */
        val failures = mutableListOf<String>()

        /**
         * 整轮里**真正送出去过**第一块音频没有。它管两件事：
         * ```text
         * ① `Started` 事件只发一次（那个事件驱动状态机进 Speaking）
         * ② 外层循环判断「整轮是不是一句都没说出来」→ 决定要不要整轮报 Failed
         * ```
         *
         * ⚠️ **只有真的写出了音频才置 true。**「首块太慢、换一家」那条路上
         * 一个字节都没送出去 —— 在那里置 true 的话，下一家的 `Started`
         * 就永远不会发（见 [playWith] 里那段说明）。
         */
        var firstChunkSeen = false

        /**
         * 播放器开着没有。
         *
         * 一轮里只 `start()` 一次 —— 每句都重开一次的话，
         * 第二句开始时会把**还在播的第一句**掐掉（`start()` 内部会重建 AudioTrack）。
         * 只有 Provider 失败重试那条路会关掉它。
         */
        var playerOpen = false
    }

    /** 一句的合成结果。 */
    private enum class SegmentResult {

        /** 至少产出了一块音频。 */
        Spoke,

        /** 所有候选 Provider 都没能产出音频。 */
        Failed,
    }

    private suspend fun runPlayback(session: SpeechSession) {
        val turn = TurnState(
            candidates = providersForCurrentMode(),
            startedAt = Time.monotonicMs(),
        )

        if (turn.candidates.isEmpty()) {
            // 设置把可用的都筛掉了（比如选了「只用云端」但没配后端）。
            // 必须发事件，否则状态机会永远停在 PreparingResponse。
            Logger.w(TAG) { "当前设置下没有可用的 TTS Provider（mode=${config.mode}）" }
            _state.value = TtsState.Unavailable
            events.emit(TtsPlaybackEvent.Failed("当前设置下没有可用的语音合成"))
            return
        }

        // ⚠️ 「一个候选都没有」和「候选试过但都失败」是**两种状态**，别合并：
        // ```text
        // Unavailable  配置层面就没有可用的（没配后端 / 没填密钥）→ 用户该去改设置
        // Failed       配置是好的，但这一次真的失败了             → 用户该看网络/额度
        // ```
        // 合并成 Failed 的话，一个只是「没配」的用户会以为自己的密钥错了。
        if (turn.candidates.none { it.isAvailable }) {
            Logger.w(TAG) { "没有可用的 TTS Provider（mode=${config.mode}）" }
            _state.value = TtsState.Unavailable
            events.emit(TtsPlaybackEvent.Failed("没有可用的语音合成"))
            return
        }

        /**
         * 会话级兜底。
         *
         * 正常路径是：调用方 [endSpeech] 关掉队列 → 这个循环自然退出。
         * 但**调用方忘了调 [endSpeech] 呢？** 循环会永远挂在「等下一句」上，
         * `Finished` 永远不发，状态机就永远停在 Speaking ——
         * 而表现是「AI 说完了，但之后再也不理我」，排查方向完全指不到
         * 「少调了一个方法」。所以这里套一层总超时当兜底。
         *
         * 这不是防「模型慢」，是防「我们自己的调用方漏了一步」。
         */
        val completed = withTimeoutOrNull(config.totalTimeoutMs) {
            for (segment in session.segments) {
                val spoke = playSegment(segment, turn)

                if (spoke == SegmentResult.Failed) {
                    if (!turn.firstChunkSeen) {
                        // 一句都还没说出去 → 整轮失败（和以前一样）。
                        fail(EngineException(EngineError.TtsFailed))
                        return@withTimeoutOrNull
                    }

                    // 已经说过几句了 → **不能**报 Failed：那会把还压在播放缓冲里、
                    // 孩子正在听的那半句一起丢掉。收尾就好 ——
                    // 孩子听到的是一段不完整的回复。
                    Logger.w(TAG) { "这一句没有可用的合成，提前收尾（前面的已经说出去了）" }
                    break
                }
            }
        }

        if (completed == null) {
            Logger.w(TAG) {
                "整轮合成超过 ${config.totalTimeoutMs}ms（或者调用方没调 endSpeech），收尾"
            }
        }

        if (_state.value is TtsState.Failed) return

        // 等缓冲里剩下的音频自然播完，再回到 Idle。
        audioPlayer.finish()
        _state.value = if (providers.isEmpty()) TtsState.Unavailable else TtsState.Idle
        events.emit(TtsPlaybackEvent.Finished)
        Logger.i(TAG) { "本轮播放结束，总耗时 ${Time.monotonicMs() - turn.startedAt}ms" }
    }

    /**
     * 把**一句**合成并写进播放器。
     *
     * 一句内部仍然按顺序尝试各个 Provider（远端优先、本地兜底）——
     * 与以前「整段一起试」的区别只在粒度：某一家的第二句失败了，
     * 不会把已经播出去的第一句重来一遍。
     */
    private suspend fun playSegment(segment: String, turn: TurnState): SegmentResult {
        for ((index, provider) in turn.candidates.withIndex()) {
            if (!provider.isAvailable) {
                Logger.d(TAG) { "${provider.name} 当前不可用，跳过" }
                continue
            }

            try {
                playWith(provider, segment, turn)
                return SegmentResult.Spoke
            } catch (cancellation: CancellationException) {
                // 被打断，属于正常路径，交给 stop() 处理。
                throw cancellation
            } catch (t: Throwable) {
                Logger.w(TAG, t) { "${provider.name} 合成或播放失败" }
                audioPlayer.stop()
                turn.playerOpen = false
                turn.failures += "${provider.name}：${describeFailure(t)}"
                if (index == turn.candidates.lastIndex) {
                    Logger.w(TAG) { "这一句所有候选 Provider 都失败了" }
                } else {
                    Logger.i(TAG) { "切换到下一个 TTS Provider" }
                }
            }
        }

        return SegmentResult.Failed
    }

    private suspend fun playWith(
        provider: TtsProvider,
        text: String,
        turn: TurnState,
    ) {
        if (!turn.playerOpen) {
            audioPlayer.start(format)
            turn.playerOpen = true
        }

        _state.value = TtsState.Synthesizing

        // ⚠️ 超时的起点是**这一次尝试**，不是「这一句」。
        //
        // 用「这一句的开始时刻」算的话，第一个 Provider 把 2 秒用掉之后，
        // **后面每一个 Provider 的第一块都必然已经超过 deadline** ——
        // 于是整句直接判失败，**孩子一句都听不到**（比不换还糟）。
        //
        // 而「首块音频超时」的本意是「**这一家**多久出声」，所以按家计时。
        // （原来那一版是按句计时的，只是被下面那个标志位的缺陷掩盖住了 ——
        //   见 `firstChunkSeen` 那段说明。）
        val attemptStartedAt = Time.monotonicMs()
        val firstAudioDeadline = attemptStartedAt + config.firstAudioTimeoutMs

        // ⚠️ 记账必须按**本句**来。
        //
        // 用「整轮有没有出过声」（`turn.firstChunkSeen`）判断的话，
        // 第二句起它已经是 true，于是「这一句产出了音频没有」永远答「没有」——
        // 表现是**第二句开始每一句都被判成失败**，然后落到兜底的本地语音上。
        // （第一版就是这么写的，被「追加的句子会接着播」那条用例抓出来。）
        var chunkCount = 0

        val completed = withTimeoutOrNull(config.totalTimeoutMs) {
            provider.synthesize(text, config.voiceId, config.speechRate).collect { chunk ->
                if (chunk.isEmpty()) return@collect
                chunkCount++

                if (!turn.firstChunkSeen) {
                    if (Time.monotonicMs() > firstAudioDeadline) {
                        // 首块太慢（方案 §57 要求 < 700ms），换 Provider 比让孩子干等更好。
                        //
                        // ⚠️ **抛之前绝对不能置 `turn.firstChunkSeen`。**
                        //
                        // 它同时是「整轮出过声没有」和「`Started` 只发一次」的判据，
                        // 而这里**一个字节都还没送出去**（`audioPlayer.write` 在下面）。
                        // 置了的话，换到下一家时 `if (!turn.firstChunkSeen)` 为假：
                        // ```text
                        // Started 永远不发 →
                        //   ① dispatch(AiSpeechStarted) 不发 → 状态机停在 PreparingResponse
                        //      → barge-in 失效（孩子插话停不下来）
                        //      → VAD 阈值不抬高（方案 §36）→ AI 被自己的声音触发
                        //   ② ttsFallbackIssue 不写 → 「已经改用本机语音」那条横幅不出现
                        //   ③ ttsProviderUsed 记的还是**没出声**的那一家
                        // ```
                        // 而这条路恰恰是「云端语音慢 / 挂了、要降级到本机」——
                        // 也就是最需要那条横幅的时候。
                        //
                        // 这是实测抓到的：孩子听得到声音，而引擎以为自己没在说话。
                        throw EngineException(EngineError.TtsFailed)
                    }
                    turn.firstChunkSeen = true
                    _state.value = TtsState.Speaking
                    events.emit(
                        TtsPlaybackEvent.Started(
                            providerName = provider.name,
                            fallbackReason = turn.failures
                                .takeIf { it.isNotEmpty() }
                                ?.joinToString("；"),
                        ),
                    )
                    Logger.i(TAG) {
                        "${provider.name} 首块音频 ${Time.monotonicMs() - attemptStartedAt}ms（目标 < 700ms）；" +
                            "孩子从这一轮开始算等了 ${Time.monotonicMs() - turn.startedAt}ms"
                    }
                }

                audioPlayer.write(chunk)
            }
        }

        if (completed == null) {
            Logger.w(TAG) { "${provider.name} 合成超时（${config.totalTimeoutMs}ms）" }
            throw EngineException(EngineError.TtsFailed)
        }

        // 不去读 `_state`：上一句留下的 `Speaking` 会让它看起来像成功了。
        if (chunkCount == 0) {
            Logger.w(TAG) { "${provider.name} 没有产出任何音频" }
            throw EngineException(EngineError.TtsFailed)
        }
    }

    private suspend fun fail(cause: Throwable) {
        val message = (cause as? EngineException)?.error?.toString() ?: cause.message.orEmpty()
        _state.value = TtsState.Failed(message)
        events.emit(TtsPlaybackEvent.Failed(message))
    }

    /**
     * 把失败压成一句**不含密钥**的短说明。
     *
     * 它会进降级横幅与诊断报告，所以：
     * - 已知的 [EngineError] 映射成**中文短句**（「密钥不对或没有权限」）——
     *   直接写类型名（`AuthFailed`）对家长没有意义，而这条横幅就是给他看的；
     * - 未知异常只取**类名**，不取 message（message 里可能带 URL、请求体，
     *   甚至被回显的密钥 —— 而诊断报告是让用户**贴出来**的）。
     */
    private fun describeFailure(t: Throwable): String =
        when (val error = (t as? EngineException)?.error) {
            EngineError.AuthFailed -> "密钥不对或没有权限"
            EngineError.QuotaExceeded -> "额度用完或请求太频繁"
            EngineError.NetworkUnavailable -> "网络不通"
            null -> t::class.simpleName.orEmpty().ifBlank { "未知错误" }
            else -> error::class.simpleName.orEmpty().ifBlank { "未知错误" }
        }

    /**
     * 一轮播放的文本队列。
     *
     * 容量用 `UNLIMITED`：句子的**生产**速率由 LLM 生成速度决定、
     * **消费**速率由合成速度决定，中间积压的是文本（几十字节），不是音频。
     * 给队列设上限的唯一效果，是把「模型一次吐了三句」变成「丢掉后面两句」。
     */
    private class SpeechSession {

        val segments = Channel<String>(Channel.UNLIMITED)

        /**
         * 再交一句进来。
         *
         * 队列已经关上（[endSpeech] 之后，或者这一轮已经被 [stop] 收掉）时
         * **什么都不做** —— 那说明这一轮已经结束了，再说出去就是
         * 「孩子刚把它打断，它又冒出一句」。
         */
        fun offer(text: String) {
            // ⚠️ 这里**不要**加 `if (isClosedForSend) return` 守卫。
            //
            // 两个理由：
            // 1. `isClosedForSend` 标了 `@DelicateCoroutinesApi` ——
            //    它只在**单生产者**时可靠，而 `offer` 有多个调用方
            //    （引擎的协程 + LLM 的文本回调）。
            // 2. 它本来就是多余的：`trySend` 在队列已关上时返回
            //    `ChannelResult.closed`，**不抛异常、不投递** ——
            //    正是守卫想做的事。而守卫反而多了一个「查完再投」的竞态窗口。
            segments.trySend(text)
        }

        fun close() {
            segments.close()
        }
    }

    private companion object {
        const val TAG = "TtsEngine"

        const val DISABLED_NAME = "disabled"

        private const val EVENT_BUFFER = 8
    }
}

/**
 * 没有任何可用 TTS 时的实现（方案 §67 / §84）。
 *
 * 它明确进入 [TtsState.Unavailable]，让调试面板一眼看出「不是没说话，是没法说话」。
 */
class DisabledTtsEngine : TtsEngine {

    override val name: String = "disabled"

    private val _state = MutableStateFlow<TtsState>(TtsState.Unavailable)

    override val state: StateFlow<TtsState> = _state.asStateFlow()

    override fun speak(text: String) {
        Logger.d(TAG) { "TTS 不可用，跳过播放（文本长度 ${text.length}）" }
    }

    /**
     * 显式空实现，**不给默认值**。
     *
     * 给默认空实现的话，一个漏了「追加」的引擎会在流式那条路上
     * 安静地只说第一句 —— 编译通过、测试全绿、孩子只听到半句话。
     * 接口上不给默认值，编译器就会把每个实现点都问一遍。
     */
    override fun append(text: String) {
        Logger.d(TAG) { "TTS 不可用，跳过追加（文本长度 ${text.length}）" }
    }

    override fun endSpeech() = Unit

    override fun stop() = Unit

    override fun isSpeaking(): Boolean = false

    override fun playbackEvents(): Flow<TtsPlaybackEvent> = kotlinx.coroutines.flow.emptyFlow()

    private companion object {
        const val TAG = "TtsEngine"
    }
}
