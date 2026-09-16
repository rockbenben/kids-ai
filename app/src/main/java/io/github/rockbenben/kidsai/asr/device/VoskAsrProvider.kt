package io.github.rockbenben.kidsai.asr.device

import io.github.rockbenben.kidsai.asr.AsrProvider
import io.github.rockbenben.kidsai.asr.AsrResult
import io.github.rockbenben.kidsai.asr.AsrState
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * **端侧**语音识别（Vosk，完全离线）。
 *
 * ## 为什么是 Vosk 而不是 Android 原生的 `SpeechRecognizer`
 *
 * 原生那个**没有任何接受音频数据的公开方法** —— 它只有 `startListening(Intent)`，
 * 自己开麦克风。用它就得把麦克风交出去，放弃本项目的 VAD 与 TurnDetector
 * （方案 §2.1 判断孩子说完没有），而那恰恰是这个产品唯一的核心。
 *
 * Vosk 提供 `acceptWaveForm(byte[], int)`：**我们喂 PCM，它返回文字**。
 * 于是音频管道仍然完全在我们手里，识别只是其中一个可替换的环节。
 *
 * ## 为什么把断句设成 VERY_LONG
 *
 * Vosk 自带断句（它认为一句话结束时内部状态会重置）。而孩子的说话节奏是
 * 「说一半 → 停一下 → 接着说」，默认的断句会把中间那段切掉。
 *
 * 设成 `VERY_LONG` 是让它**尽量别自己断** —— 真正的断句由我们的
 * TurnDetector 决定（方案 §2.1）。这仍然是「把判断留在客户端」那条原则。
 *
 * ## 音频路径上**不起协程**，也不加锁
 *
 * 这是刻意的，而且是踩过的坑。
 *
 * 早先的写法是 `sendAudio` / `endUtterance` 各自 `scope.launch { 加锁 → 原生调用 }`。
 * 音频每 20ms 来一块，于是每秒起 50 个协程，靠一把 `Mutex` 串起来。问题是
 * **`launch` 的顺序不等于拿到锁的顺序** —— 它们被派发到线程池的不同线程上，
 * 谁先抢到锁取决于线程调度。于是 `endUtterance` 完全可能排在最后几块音频之前：
 *
 * ```text
 * sendAudio(第 N-1 块) ─┐
 * sendAudio(第 N 块)   ─┼─ 抢锁顺序不定 ─→ 最后几块可能在 finalResult 之后才被处理
 * endUtterance()       ─┘
 * ```
 *
 * `finalResult()` 会把解码器状态冲掉，之后才喂进去的音频就丢了 ——
 * 表现是**每句话的最后一个字经常没有**，而且时有时无。
 *
 * 现在改成：所有原生调用都在**调用方线程上同步执行**。
 * `sendAudio` / `endUtterance` 由 `ConversationEngineImpl` 的音频管道协程
 * （单一协程，`audioFlow()` 顺序收集）调用，所以顺序天然是对的，
 * 也不需要锁 —— 只有一条线程会碰原生对象。
 *
 * ## 识别器在 `open()` 时建一次，不是每句一次
 *
 * `Recognizer` 的构造要加载解码图，几百毫秒。放在 `beginUtterance()` 里做的话，
 * 这几百毫秒会堵住音频管道，**每句话开头的第一个字都会被丢掉** ——
 * 而「第一个字没了」和「整句没识别出来」在界面上看起来是一样的。
 *
 * 所以放到 `open()`（会话开始，还没有音频）建一次，每句话用 `reset()` 复位。
 * `reset()` 正是 Vosk 给「自己控制断句」这个用法准备的接口 ——
 * 我们关掉了它自带的断句（`VERY_LONG`），边界由我们给，就该由我们复位。
 */
class VoskAsrProvider(
    /**
     * 准备一个可用的识别器。
     *
     * **懒加载**：模型有几十 MB，加载要一两秒 —— 放在 App 启动时做会拖慢启动，
     * 而用户可能根本不说话。
     *
     * @return 识别器；本机识别不可用（模型没装上 / 加载失败 / 原生库不可用）
     *   返回 null，此时应当回落到云端识别
     */
    private val prepareEngine: suspend () -> VoskEngine?,
) : AsrProvider {

    override val name: String = NAME

    private val _state = MutableStateFlow<AsrState>(AsrState.Idle)
    override val state: StateFlow<AsrState> = _state.asStateFlow()

    private val _results = MutableSharedFlow<AsrResult>(
        replay = 0,
        extraBufferCapacity = RESULT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * 整场会话（其实是整个进程）复用的识别器。
     *
     * 刻意**不**在 `close()` 里释放：构造它要几百毫秒（加载解码图），
     * 而会话结束不等于「不用了」—— 用户随时会再点一次「开始」，
     * 本机识别又是默认那条路。所以它的生命周期跟着进程走。
     */
    private var engine: VoskEngine? = null

    /** 上一次发出去的 partial，用来避免重复推送同样的文字。 */
    private var lastPartial: String = ""

    /** 上一次推送 partial 的时刻，用于限流。 */
    private var lastPartialAtMs: Long = 0

    /** 这一段是否还「属于」当前这句话 —— 用来丢弃回来得太晚的结果。 */
    private var utteranceSeq = 0

    // -----------------------------------------------------------------------
    // 生命周期
    // -----------------------------------------------------------------------

    override suspend fun open(sessionId: String) {
        if (engine == null) {
            _state.value = AsrState.Connecting
            engine = prepareEngine()
        }

        if (engine == null) {
            // ⚠️ 这里是 `Failed` 而**不是** `NotConfigured`。
            //
            // 本机识别这条路没有任何「配置」可言 —— 拿不到识别器就是坏了。
            // 报成 `NotConfigured` 的后果是真机上踩过的：界面一声不响，
            // 孩子说什么都一个字都不出来，而用户完全不知道发生了什么
            // （`NotConfigured` 不会触发对话页的横幅）。
            //
            // 消息本身要**可照做**：只说「失败」的话，用户唯一的出路是卸载重装。
            _state.value = AsrState.Failed(
                "本机识别模型加载失败 —— 可以在「设置 → 语音识别」里换一家云端供应商",
            )
            return
        }

        _state.value = AsrState.Ready
    }

    override suspend fun close() {
        // 刻意**不**释放原生识别器 —— 见 [engine] 的说明。
        // 复位一下即可：下一次 `beginUtterance` 也会复位，这里只是让状态干净。
        runCatching { engine?.reset() }
        _state.value = AsrState.Idle
    }

    override fun beginUtterance() {
        utteranceSeq++
        lastPartial = ""
        lastPartialAtMs = 0

        val current = engine ?: return
        // 复位到「一句的开始」。上一句的收尾在 `endUtterance` 里已经取走了，
        // 这里再复位一次是兜底：barge-in 那条路径上 `endUtterance` 可能没被调到。
        runCatching { current.reset() }
            .onFailure { Logger.w(TAG, it) { "复位识别器失败，本句可能混入上一句" } }
    }

    override fun sendAudio(audio: ByteArray) {
        if (audio.isEmpty()) return
        val current = engine ?: return

        // 返回值表示「Vosk 认为一句话结束了」—— **我们忽略它**：
        // 断句由 TurnDetector 决定（方案 §2.1）。
        runCatching { current.acceptWaveForm(audio, audio.size) }
            .onFailure { Logger.w(TAG, it) { "喂音频失败" } }

        emitPartialIfWorthIt(runCatching { current.partialResult() }.getOrNull() ?: return)
    }

    /**
     * 取最终结果。
     *
     * **非挂起**（与 [AsrProvider] 接口一致）：它跑在音频管道的收尾路径上，
     * 那里不能等。原生调用同步做完 —— 见类注释「音频路径上不起协程」。
     */
    override fun endUtterance() {
        val current = engine ?: return
        val seq = utteranceSeq

        val json = runCatching { current.finalResult() }
            .onFailure { Logger.w(TAG, it) { "取最终结果失败" } }
            .getOrNull()
            ?: return

        // 结果是在本线程上同步取到的，理论上不会过期；
        // 留这个判断是为了将来有人把这里改回异步时不至于静默出错。
        if (seq != utteranceSeq) {
            Logger.d(TAG) { "端侧识别结果回来时已经过期，丢弃" }
            return
        }

        val text = VoskResultParser.text(json, "text")?.takeIf { it.isNotBlank() } ?: return

        _results.tryEmit(
            AsrResult(
                text = text,
                isFinal = true,
                // Vosk 的最终结果里带逐词 conf —— 用它算平均，而不是写死一个数。
                // 拿不到就是 null（未知），**不要**退回默认值。
                confidence = VoskResultParser.averageConfidence(json),
                startTimeMs = 0,
                endTimeMs = 0,
            ),
        )
    }

    override fun results(): Flow<AsrResult> = _results.asSharedFlow()

    // -----------------------------------------------------------------------

    /**
     * 推送中间结果。
     *
     * 两道过滤，缺一不可：
     * 1. **文字变了才推**。音频每 20ms 来一块，每次都推会让上游每秒处理 50 次
     *    状态迁移 —— 而其中 49 次内容完全一样。
     * 2. **限流**。即使文字一直在变，也不该比 [PARTIAL_INTERVAL_MS] 更频繁 ——
     *    UI 根本画不了那么快，而每一次推送都会走一遍状态机。
     */
    private fun emitPartialIfWorthIt(partialJson: String) {
        val text = VoskResultParser.text(partialJson, "partial").orEmpty()
        if (text.isBlank() || text == lastPartial) return

        val now = System.currentTimeMillis()
        if (now - lastPartialAtMs < PARTIAL_INTERVAL_MS) return

        lastPartial = text
        lastPartialAtMs = now
        _results.tryEmit(
            AsrResult(
                text = text,
                isFinal = false,
                // Vosk 的中间结果里**没有**置信度字段 —— 填 null 表示「未知」。
                // 原来这里填的是 0.5，而那个数字会被调试面板当成测量结果显示出来。
                confidence = null,
                startTimeMs = 0,
                endTimeMs = 0,
            ),
        )
    }

    companion object {
        const val NAME = "vosk-on-device"

        private const val TAG = "VoskAsr"

        private const val RESULT_BUFFER = 64

        /**
         * 中间结果的最小推送间隔。
         *
         * 300ms 是权衡：再短 UI 也画不过来（而且状态机会被刷爆），
         * 再长孩子会觉得「我说的话怎么半天不出现」。
         */
        private const val PARTIAL_INTERVAL_MS = 300L

        // JSON 解析抽到了 VoskResultParser —— 它是纯函数，可以被 JVM 测试覆盖。
    }
}
