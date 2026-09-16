package io.github.rockbenben.kidsai.vad

/**
 * VAD 配置。
 *
 * 关于 [frameSamples]：Silero VAD 在 16kHz 下**固定**要求 512 个采样一帧（32ms），
 * 而且输入还需要在帧前面拼接 [contextSamples]（64）个上一帧的尾部采样。
 * 这两件事是模型的硬约束，不是可调参数。
 *
 * 关于 [aiSpeakingSensitivityScale]：AI 自己播放声音时，麦克风仍可能收到扬声器声音
 * （方案 §36），此时必须**提高**判定阈值，否则 AI 会被自己触发。
 */
data class VadConfig(

    val sampleRateHz: Int = 16_000,

    /** 送进 VAD 模型的单帧采样数。Silero VAD @16kHz 固定为 512。 */
    val frameSamples: Int = 512,

    /** 帧前面需要拼接的上下文采样数。Silero VAD @16kHz 固定为 64。 */
    val contextSamples: Int = 64,

    /** 每个采样点的字节数（PCM 16-bit）。 */
    val bytesPerSample: Int = 2,

    /** 判定为「有人声」的概率阈值。 */
    val speechThreshold: Float = 0.5f,

    /** 判定「开始说话」所需的最短连续人声时长，用于滤掉瞬时爆音。 */
    val minSpeechMs: Long = 100,

    /**
     * **AI 正在说话（或正要说话）时**判定「开始说话」所需的最短连续人声时长。
     *
     * ## 为什么这里要比 [minSpeechMs] 严得多
     *
     * 因为两种误判的代价完全不对称：
     * ```text
     * 孩子还没开口时误判 → 多起一个 turn，识别出空白文本，代价小
     * AI 正在说话时误判  → **把 AI 的话打断**，孩子听到半句就没了，代价大
     * ```
     * 真机反馈（2026-09-18）：咳嗽、关门、电视声，甚至 AI 自己从扬声器漏回麦克风的声音，
     * 都会把 AI 打断 —— 「体验其实蛮差的」。
     *
     * ## 500ms 是怎么定下来的（**第二次调，方向是继续提高**）
     *
     * 第一次从 100 提到 200，真机复测后用户的要求更明确：
     * > 你被打断的阈值应该是很高的才对，就是你很难被打断，
     * > 你必须得接收到明确的一个命令，或者说是一个话进来
     *
     * 所以按「一段明确的话」而不是「一声响动」来定：
     * ```text
     * 咳嗽           200~400ms   ← 要挡住
     * 关门 / 碰撞    < 300ms     ← 要挡住
     * 一个词         400~700ms   ← 边界
     * 一句话         1~3s        ← 要放行
     * ```
     * 500ms 落在「一声响动」与「一个词」之间。
     *
     * ## ⚠️ 代价：**短于 500ms 的插话不会被识别成打断**
     *
     * 孩子说「不是」「等一下」这类两三个字的短句可能刚好落在 500ms 以下，
     * 那时 AI 不会停 —— 孩子多半会再说一次。
     *
     * 这是**刻意的取舍**，不是疏忽：只靠「连续人声时长」这一个信号，
     * **无法**把 400ms 的「不是」和 400ms 的咳嗽分开。要真正分开需要
     * 频谱特征或分类模型（方案 §16 的模型版，目前只有文本规则版，
     * 而它需要 ASR 文本 —— 打断发生在拿到文本之前）。
     * 在只有时长可用的情况下，用户明确选择了「宁可漏掉一次短插话，
     * 也不要被杂音打断」。
     *
     * ## 这个窗口会**直接加到感知到的打断延迟**上
     *
     * 「孩子开口 → AI 停」= 这个窗口 + `stop()` 的耗时 ≈ 520ms。
     * `ConversationConfig.interruptBudgetMs` 已相应从 300 提到 600 ——
     * 原来的 300ms 是方案 §63 的要求，而**真机反馈改变了优先级**：
     * 「被打断」比「停得慢一点」糟得多。两边的取舍都写在
     * `interruptBudgetMs` 的注释里。
     *
     * 打断延迟的指标已经改成从「孩子真正开口」算起（见
     * `VadEvent.SpeechStarted.speechDurationMs`）—— 不然窗口变长、
     * 指标却还是几毫秒，那就又成了一句假保证。
     *
     * ## 它仍然拦不住什么（别高估）
     *
     * 长于 500ms 的响动照样会打断：拖长的咳嗽、持续的门铃、
     * **电视里的人在说话**（那本身就是连续人声，靠时长分不开）。
     * 真正的答案是一个能看频谱的分类器，目前没有。
     */
    val aiSpeakingMinSpeechMs: Long = 500,

    /**
     * 判定「语音段结束」所需的最短静音时长（滞回）。
     *
     * **注意**：这只表示「音频层面这一段人声活动结束了」，
     * 不表示「孩子说完了这一轮」。后者是 TurnDetector 的职责（方案 §2.1）。
     *
     * ## 700 → 400（2026-09-18）
     *
     * 真机反馈：「不要总是等着……希望跟豆包对话一样快」。
     *
     * 这个值**在云端识别那条路上是直接进关键路径的**：
     * ```text
     * 最后一个字 →（这个窗口）→ SpeechEnded → endUtterance()
     *            → 云端那次网络往返 → 最终文本
     * ```
     * 700ms 等于每次都白等 0.7 秒才开始问云端。
     * 本机识别看不出差别（`finalResult()` 是本地同步调用），
     * 所以这个成本同样**只落在云端路径上**。
     *
     * ## ⚠️ 它同时决定了 `TurnConfig.shortSilenceMs` 有没有意义
     *
     * 回合等待是从「最后一个语音帧」算起的，而回合判定**只在 SpeechEnded
     * 之后才开始跑** —— 所以第一次拿到静音时长时，它已经 ≈ 这个值了。
     * ```text
     * 旧：minSilenceMs 700，shortSilenceMs 300 → 300 那一支**永远不生效**（死配置）
     * 新：minSilenceMs 400，shortSilenceMs 500 → 500 那一支真的在起作用
     * ```
     * `ConversationConfig` 里有一条校验钉住这个关系，免得以后又把它们调散。
     */
    val minSilenceMs: Long = 400,

    /**
     * AI 正在播放时的灵敏度缩放系数（> 1 表示更难被判成人声）。
     * 与系统 AEC 形成双保险（方案 §36）。
     */
    val aiSpeakingSensitivityScale: Float = 1.6f,
) {

    /** 单帧字节数。 */
    val frameBytes: Int get() = frameSamples * bytesPerSample

    /** 单帧时长（毫秒）。512 @16kHz = 32ms。 */
    val frameMs: Long get() = frameSamples * 1_000L / sampleRateHz

    /** 实际生效的判定阈值。 */
    fun effectiveThreshold(aiSpeaking: Boolean): Float =
        if (aiSpeaking) {
            (speechThreshold * aiSpeakingSensitivityScale).coerceAtMost(0.95f)
        } else {
            speechThreshold
        }

    /**
     * 实际生效的「最短连续人声」时长。
     *
     * AI 说话时要求更长 —— 见 [aiSpeakingMinSpeechMs] 的说明。
     */
    fun effectiveMinSpeechMs(aiSpeaking: Boolean): Long =
        if (aiSpeaking) aiSpeakingMinSpeechMs else minSpeechMs

    init {
        require(sampleRateHz > 0) { "sampleRateHz must be positive" }
        require(frameSamples > 0) { "frameSamples must be positive" }
        require(contextSamples >= 0) { "contextSamples must not be negative" }
        require(bytesPerSample > 0) { "bytesPerSample must be positive" }
        require(speechThreshold in 0f..1f) { "speechThreshold must be within 0..1" }
        require(aiSpeakingMinSpeechMs >= minSpeechMs) {
            "AI 说话时的门槛不能比平时**松** —— 那等于「AI 一开口就更容易被打断」，" +
                "与这个参数的用途正好相反（minSpeechMs=$minSpeechMs, " +
                "aiSpeakingMinSpeechMs=$aiSpeakingMinSpeechMs）"
        }
    }
}
