package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.ChatConfig
import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.tts.TtsConfig
import io.github.rockbenben.kidsai.turn.TurnConfig
import io.github.rockbenben.kidsai.vad.VadConfig

/**
 * 会话时序配置（方案 §21 / §57 / §89 / §90）。
 *
 * 这里所有的时间常量都直接决定「AI 会不会抢话」。
 *
 * ## ⚠️ 「刻意更耐心」这个取舍 2026-09-18 被推翻了
 *
 * 原来这里写着：
 * > 儿童场景的默认值刻意比普通语音助手**更耐心**：
 * > 普通助手常用 700~800ms 静音判定，本项目默认 1800ms。
 *
 * 而真机反馈是：
 * > 不要总是等着，就等个 n 秒之后才弄……希望跟豆包对话一样快。
 *
 * 所以基础等待改成了 800ms —— **和普通语音助手同一个量级**。
 * 防抢话的职责随之从「等得久」转给了
 * [io.github.rockbenben.kidsai.turn.DefaultTurnDetector] 的语义判定与自适应等待。
 * **定时器不该承担语义判断的职责。**
 *
 * 这些值后续应由 AppSettings（DataStore）覆盖，而不是散落在代码里。
 */
data class ConversationConfig(

    /** 采集格式。第一版固定 PCM / 16-bit / mono / 16 kHz。 */
    val audioFormat: AudioFormat = AudioFormat.PCM_16K_MONO,

    // ⚠️ 这里原来有 `audioChunkMs: Int = 20`（「音频块时长。方案 §13 要求 20~40ms」）。
    // **已经删掉** —— 它是一个**看起来像流水线参数、其实只影响显示**的字段：
    //
    //   它唯一的消费者是 `ConversationDebugState.chunkMs`（调试面板那一行
    //   「20ms/chunk」与丢块换算）。真正的块长在 `AudioRecordRecorder` 的构造参数里，
    //   而引擎的丢块横幅又自己写了一份 `AUDIO_CHUNK_MS = 20L` —— **三份表述**。
    //   构造 `AudioRecordRecorder(chunkDurationMs = 40)` 之后，界面仍然显示 20ms、
    //   横幅仍然按 20 算，而每一处都自洽、没有测试会红：用户看到的数字是假的。
    //
    //   现在唯一的来源是 `AudioRecorder.chunkDurationMs`（接口上的属性），
    //   显示与横幅都从采集器读 —— 与 `isRecording` / `actualSampleRateHz` 同一条规矩：
    //   **显示出来的值必须来自真实对象，不能来自「我们以为的默认值」。**

    /** VAD 配置（方案 §15）。帧长、阈值、滞回时长都在这里。 */
    val vad: VadConfig = VadConfig(),

    /**
     * Turn 判定配置（方案 §21）。
     *
     * 短静音阈值、儿童模式等待时间、兜底上限都在这里 ——
     * 它们是「AI 会不会抢话」的直接决定因素。
     */
    val turn: TurnConfig = TurnConfig(),

    /**
     * 对话决策配置（方案 §32 / §66）。
     *
     * 上下文轮数、LLM 超时、回复长度上限都在这里。
     */
    val chat: ChatConfig = ChatConfig(),

    /**
     * 语音合成配置（方案 §57 / §67）。
     *
     * 语速、音色、首块音频超时、是否允许降级到系统 TTS 都在这里。
     */
    val tts: TtsConfig = TtsConfig(),

    /**
     * Pre-roll：本地保留的最近音频，避免截掉孩子开头的第一个字
     * （方案 §89，以及 §102 要求 7「增加 300~500ms pre-roll」）。
     *
     * ## 规范给的是**区间**，两个方向都有实在的代价
     *
     * ```text
     * 太短  孩子开口的第一个字被吃掉 —— 那正是 §102 要求 6「不丢失儿童讲话开头」
     * 太长  每次都多带一段「孩子开口之前」的声音发给 ASR：
     *       本机识别要多解码一段，云端那条路上是**直接进往返**的（更慢）
     * ```
     * 400 落在区间中间，两边都留了余量。
     *
     * ⚠️ 这一段原来只写着「方案 §89」，**没写区间** —— 而区间才是那条要求的内容
     * （§89 和 §102 要求 7 给的都是 300~500ms，不是一个值）。
     * `ConversationConfigTest` 里有守卫钉着它。
     */
    val preRollMs: Long = 400,

    // ⚠️ 这里原来有 `postRollMs = 400`（方案 §90 的「孩子说完后再采集 300~500ms」）。
    // **已经删掉** —— 它是纯延迟、零收益：
    //
    //   音频管道的分支是 `if (segmenter.isSpeaking) sendAudio(frame)`，
    //   而 `SpeechEnded` 之后 `speaking` 已是 false，
    //   所以 post-roll 期间采到的音频**根本没有送进识别**。
    //   最后一个字的尾音其实已被 VAD 的滞回窗口（`VadConfig.minSilenceMs`）收下。
    //
    //   代价却实实在在：`endUtterance()` 是云端识别那次网络往返的起点，
    //   推后 400ms 就是净亏 400ms。本机识别是本地同步调用，看不出来 ——
    //   所以这个亏只落在云端路径上，正是「云端识别比本地还慢」的一部分。

    /**
     * 打断预算：从**孩子真正开口**到 TTS 停止的耗时上限。
     *
     * ## 从 300 改成 600：**方案 §63 的 300ms 被真机反馈推翻了**
     *
     * §63 写的是 < 300ms。而那个数字只有在「一检测到人声就停」时才成立 ——
     * 也就是把打断门槛压到 100ms。真机上的后果是：
     * ```text
     * 咳嗽 / 关门 / 电视声 / AI 自己漏回麦克风的回声
     *   → 全部被当成「孩子在插话」→ AI 每说半句就断
     * ```
     * 用户的原话：
     * > 你被打断的阈值应该是很高的才对……你必须得接收到明确的一个命令，
     * > 或者说是一个话进来。我不用说是你一听啊，只要有声响你就被打断，
     * > 这个是不对的。
     *
     * 所以优先级变了：**「被打断」比「停得慢一点」糟得多**。
     * 门槛提到 `VadConfig.aiSpeakingMinSpeechMs = 500`，
     * 预算相应放到 700 —— 500 的确认窗口 + 200 的停止与调度余量。
     *
     * ⚠️ 注意**指标口径**：打断延迟是从「孩子真正开口」算起的，
     * 所以实测值 ≈ 确认窗口本身。预算必须比窗口宽出一个明显的余量，
     * 否则每次测量都贴着上限，那条断言就变成了随机失败源。
     *
     * ⚠️ 指标口径是从「孩子真正开口」算起（见
     * `VadEvent.SpeechStarted.speechDurationMs`）—— 所以窗口一变长，
     * 这个数字就真的变大，指标会如实反映，不会说谎。
     *
     * ## 再改成 1200：**伪双工把它变长是刻意的**（2026-09-18 第二次）
     *
     * 伪双工（[BargeInJudge]）把打断拆成了两步：
     * ```text
     * VAD 判定「孩子开口了」  →  开始听，但**先不停**
     * ASR 给出文本            →  是内容才停
     * ```
     * 中间那一步是**新增的、刻意的等待**，而它必然落在同一个指标里 ——
     * 「孩子开口 → AI 停口」这个用户感知量确实变长了。推导：
     * ```text
     * VAD 确认窗口（aiSpeakingMinSpeechMs）           500ms
     * ASR 第一份可用文本（本地 ~50ms / 云端 ~400ms）   50~400ms
     * 停止与调度余量                                  300ms
     * ⇒ 850~1200ms
     * ```
     *
     * ⚠️ 这不是「放宽指标」，是**这个指标衡量的东西变了**：它现在包含一次
     * 「听清楚再决定」。拿它跟旧值直接比会得出「变慢了」的错觉 ——
     * 真正的对照是「被杂音打断的次数」变少了，那一条看调试面板的
     * `barge-in ignored`（[ConversationDebugState.ignoredBargeInCount]）。
     *
     * ⚠️ 也不要为了让它变好看而调高：它同时是
     * [ConversationMetrics.bargeInWithinBudget] 的判据，而那个 ✗
     * 是调试面板上唯一能看出「打断变慢了」的信号。
     *
     * ⚠️ 再往上调之前先想清楚：**每一毫秒都加在「孩子插话后 AI 还在说」上**。
     * 1200 已经是「一句话」的量级，再高就会变成「AI 根本停不下来」。
     */
    val interruptBudgetMs: Long = DEFAULT_INTERRUPT_BUDGET_MS,

    /**
     * 伪双工的**兜底**：孩子持续说了这么久、却一个字都没识别出来，
     * 就不再当成噪音，**照样把 AI 停掉**。
     *
     * ## 为什么必须有这条兜底
     *
     * 伪双工的判据是「等 ASR 文本」。而识别服务挂掉时（本机模型没就绪、
     * 云端密钥 401）**永远不会有文本** —— 只按文本判断的话，
     * AI 会变得**完全无法被打断**：
     * ```text
     * 孩子说什么 → 没有文本 → 判成噪音 → AI 继续说 → 孩子不再跟它说话
     * ```
     * 那比「多等一会儿」糟得多。所以留一条**只用时长**的出路。
     *
     * ## 取值
     *
     * 它是**这一段人声的总时长**（含 VAD 的确认窗口），所以：
     * ```text
     * 500ms   确认窗口 —— 低于这个值根本走不到伪双工
     * +500ms  给 ASR 出文本的机会（本地几十毫秒，云端几百毫秒）
     * ⇒ 1000ms
     * ```
     * 判据是「**说了一大段**却什么都没识别出来」：一声咳嗽、一次关门
     * 到不了 1000ms；而孩子真说了一句话一定有 1~3 秒。
     *
     * ⚠️ 调小它会让填充词来不及被识别就被当成内容（伪双工失效）；
     * 调大它会让识别挂掉时 AI 更难停下来。两个方向的代价都写在这里，
     * 别只看着一边调。
     *
     * ⚠️ 它必须**大于** [VadConfig.aiSpeakingMinSpeechMs] —— 否则每段人声
     * 一开口就满足它，伪双工等于没做（`init` 里钉住了这条关系）。
     */
    val bargeInUnknownSpeechMs: Long = DEFAULT_BARGE_IN_UNKNOWN_SPEECH_MS,

    /** 上下文策略：只保留最近 10~20 轮，其余交给摘要（方案 §32）。 */
) {

    init {
        // VAD 的滞回窗口与回合判定的「换气窗口」必须配套 —— 见下。
        //
        // ⚠️ 这两条值住在两个包里（`vad` / `turn`），各自的校验看不到对方。
        // 2026-09-18 就是这样踩的：`minSilenceMs = 700` 而
        // `shortSilenceMs = 300`，于是回合判定的「换气窗口」那一支
        // **永远不生效**（第一次拿到静音时长时它已经是 700 了）。
        // 死配置不会报错，只是那一支什么都不做。
        require(turn.shortSilenceMs > vad.minSilenceMs) {
            "回合判定的「换气窗口」（TurnConfig.shortSilenceMs = ${turn.shortSilenceMs}）" +
                "必须大于 VAD 的滞回窗口（VadConfig.minSilenceMs = ${vad.minSilenceMs}）——" +
                "回合判定只在 SpeechEnded 之后才开始跑，所以第一次拿到静音时长时它已经 ≈ " +
                "minSilenceMs 了。两者调散的话那一支永远不会生效。"
        }

        // 伪双工的兜底阈值必须**严格大于**打断门槛 —— 见
        // [bargeInUnknownSpeechMs] 的说明。
        //
        // ⚠️ 这一条同样是「两个包里的值互相看不见」的形状：
        // 门槛住在 `vad`、兜底住在 `conversation`。调散之后的症状不是报错，
        // 而是**伪双工静默失效** —— 每段人声一开口就满足兜底，
        // 于是又回到「够长就掐断」的老行为，而所有测试都还是绿的。
        require(bargeInUnknownSpeechMs > vad.aiSpeakingMinSpeechMs) {
            "伪双工的兜底阈值（bargeInUnknownSpeechMs = $bargeInUnknownSpeechMs）" +
                "必须大于 AI 说话时的打断门槛（VadConfig.aiSpeakingMinSpeechMs = " +
                "${vad.aiSpeakingMinSpeechMs}）—— 否则每一段人声在 VAD 判定「孩子开口」的" +
                "那一刻就已经满足兜底，内容判定永远轮不到，伪双工等于没做。"
        }
    }

    companion object {
        /**
         * 打断预算的**唯一定义**。
         *
         * `ConversationMetrics` 那边原来自己写着 `DEFAULT_BARGE_IN_BUDGET_MS = 300` ——
         * 同一个数字两份表述，而这里改成 700 之后**那边还停在 300**，
         * 变成一句假保证（谁读那个类都会以为预算是 300）。
         *
         * 现在两边都引这个常量，不可能再飘。
         *
         * 700 → 1200 的推导见 [ConversationConfig.interruptBudgetMs]。
         */
        const val DEFAULT_INTERRUPT_BUDGET_MS = 1_200L

        /**
         * 伪双工兜底阈值的**唯一定义**。
         *
         * 推导见 [ConversationConfig.bargeInUnknownSpeechMs]。
         */
        const val DEFAULT_BARGE_IN_UNKNOWN_SPEECH_MS = 1_000L
    }
}
