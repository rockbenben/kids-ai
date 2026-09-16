package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.classifier.SpeechTextNormalizer

/**
 * 一次插话该怎么处理（伪双工）。
 *
 * 见 [BargeInJudge] —— 它回答的是「AI 该不该闭嘴」，而不是
 * [io.github.rockbenben.kidsai.classifier.SpeechClassifier] 回答的「这是什么声音」。
 * 两个问题不一样：一声**拖长到 800ms 的咳嗽**在分类器眼里是 `NOISE`，
 * 在打断判定里也一样要忽略；但「嗯——」这种**人声**在分类器眼里是
 * `CHILD_SPEECH`（有文本），却同样不该打断。
 */
internal enum class BargeInVerdict {

    /**
     * 有实质内容 —— **停下来**，并且直接用已经识别出的文本接着走。
     *
     * 「直接用已经识别出的文本」是伪双工的收益所在：文本已经在
     * `TurnDetector` 里累积了，不需要再等一次静音窗口和一次最终识别。
     */
    INTERRUPT,

    /**
     * 填充词 / 附和词 —— **彻底忽略**。
     *
     * AI 把这一句说完，这一小段**不构成一轮**、不回复、也不留在文本里。
     * 见 [BargeInJudge] 的类注释里那段取舍。
     */
    IGNORE,
}

/**
 * 「孩子插话时，AI 该不该停下来」——伪双工的核心判据。
 *
 * ## 它为什么存在
 *
 * 原来打断是一个**纯时长判据**：AI 说话期间，只要连续人声够
 * `VadConfig.aiSpeakingMinSpeechMs`（500ms）就无条件 `ttsEngine.stop()`。
 *
 * 真机反馈把它的毛病说得很清楚：
 *
 * > 你必须得接收到明确的一个命令，或者说是一个话进来。
 * > 我不用说是你一听啊，只要有声响你就被打断，这个是不对的。
 *
 * 「够长」不等于「是一句话」：拖长的咳嗽、电视里的人声、孩子附和的
 * 「嗯——」都会满足 500ms。而**唯一能回答「他到底说了什么」的信号是 ASR 文本**——
 * 它在 VAD 判定的那一刻还没有，要再等几十到几百毫秒。
 *
 * 所以伪双工把打断拆成两步：
 * ```text
 * 1. VAD 说「孩子开口了」      → 开始听（beginUtterance + pre-roll），但**先别停**
 * 2. ASR 给出文本              → 交给这个类判：是内容就停，是填充词就继续说完
 * ```
 *
 * ## 判据是**黑名单**，不是白名单
 *
 * 和 [io.github.rockbenben.kidsai.classifier.ClassificationResult.canTriggerResponse]
 * 同一个方向，理由也一样 —— 两种误判的代价不对称：
 * ```text
 * 该停而没停（把「不对！」当成填充词） → 孩子的话被吞掉，他得再说一遍
 * 该忽略而停了（把「嗯」当成一句话）   → 多停一次，AI 少说半句
 * ```
 * 前者更糟，所以**只有「明确认出是填充词」的才忽略**，拿不准一律当成内容。
 * 黑名单正好表达这件事：往 [DEFAULT_FILLER_WORDS] 里加词要显式动手，
 * 而不是新增一类东西就悄悄把孩子的话吞掉。
 *
 * ## ⚠️ 词表**刻意**很窄 —— 这些词为什么不在里面
 *
 * ```text
 * 对 / 好 / 是 / 行 / 要 / 不 / 别 / 停
 * ```
 * 它们**同时是附和词和回答**。「要不要听恐龙的故事？」→「好」是回答；
 * 「恐龙生活在……」→「嗯」是附和。规则版分不开这两种语境，
 * 而分不开时按上面那条不对称取舍就该**放行** —— 所以它们全部不在词表里。
 *
 * 留在词表里的只有**纯粹的感叹/语气词**：它们在任何语境下都不承载内容。
 *
 * ## 它拦不住什么（别高估）
 *
 * 「嗯，我觉得不是」这种**先附和再反驳**的句子，归一化后是「嗯我觉得不是」，
 * 整串不相等 → 判成 [BargeInVerdict.INTERRUPT]。这是对的。
 * 但它也意味着一个孩子如果习惯先「嗯——」很久再说正题，
 * 前面那声长的会被当成内容 —— 因为等到文本回来时已经是整句了。
 */
internal class BargeInJudge(
    /** 见类注释里「词表刻意很窄」那一节。 */
    private val fillerWords: Set<String> = DEFAULT_FILLER_WORDS,
    /** 重复出现的填充字（「嗯嗯嗯嗯」）。 */
    private val fillerChars: Set<Char> = DEFAULT_FILLER_CHARS,
) {

    /**
     * @param transcript 目前累积的识别文本（可能只是 partial）
     */
    fun judge(transcript: String): BargeInVerdict {
        val text = SpeechTextNormalizer.normalize(transcript)

        // 一个字都没有 —— 没有「内容」可言。调用方在拿到空文本时
        // 通常不会问到这里（「没识别出来」另有判据：那段人声有多长），
        // 但默认落在「忽略」这一侧是安全的：**空文本不可能是一句话**。
        if (text.isEmpty()) return BargeInVerdict.IGNORE

        if (text in fillerWords) return BargeInVerdict.IGNORE

        // 「嗯嗯嗯嗯」这类重复。只在**同一个填充字**重复时成立 ——
        // 「好好好」不在此列（「好」是回答，见类注释）。
        if (text.length >= MIN_REPEAT_LENGTH && text.all { it == text[0] } && text[0] in fillerChars) {
            return BargeInVerdict.IGNORE
        }

        return BargeInVerdict.INTERRUPT
    }

    /**
     * 给调试面板用的一句话依据。
     *
     * ## ⚠️ 刻意**不带被判定的文本**，只给长度
     *
     * 这条依据进 [ConversationDebugState.bargeInReason]，而那个字段会被
     * 调试面板底部的「复制诊断信息」**原样带出去**（离开这台设备、贴进聊天窗口）。
     * 方案 §7 / §56：报告里只给长度、不给内容。
     *
     * 被判定的原话并不缺 —— 它就在面板的 `partial` / `final` 两行上
     * （本机、临时、只在眼前，那是刻意的）。缺的只是「别把它复制走」。
     *
     * 判错了仍然要能看出是**哪一步**错了：长度对不上就是词表没收录，
     * 长度对得上却判成内容就是别的原因。只报一个 `INTERRUPT` 的话，
     * 「为什么它又被打断了」只能靠猜。
     */
    fun explain(transcript: String, verdict: BargeInVerdict): String {
        val text = SpeechTextNormalizer.normalize(transcript)
        return when {
            text.isEmpty() -> "没有识别出内容"
            verdict == BargeInVerdict.IGNORE ->
                "整串命中填充/附和词表（${text.length} 字）—— 忽略，让 AI 说完"
            else ->
                "不在填充/附和词表里（${text.length} 字）—— 停下来接这一轮"
        }
    }

    internal companion object {
        /** 至少重复这么多次才算「嗯嗯嗯」（「嗯」一个字也可能真的是在答应）。 */
        private const val MIN_REPEAT_LENGTH = 2

        /**
         * 纯粹的感叹 / 语气词。
         *
         * ⚠️ 只放**整串相等**能命中的写法。像「嗯呢」这种不在这里 ——
         * 它可能是「嗯」的口语变体，也可能是一个词的开始，
         * 拿不准就按内容放行。
         *
         * 也刻意**没有**放「对」「好」「是」「行」「要」「不」「别」「停」：
         * 它们同时是附和词和回答，见类注释。
         */
        internal val DEFAULT_FILLER_WORDS = setOf(
            "嗯", "嗯嗯", "嗯嗯嗯",
            "哦", "哦哦", "噢", "喔",
            "呃", "诶", "欸", "唉", "哎",
            "啊", "啊啊", "呀",
        )

        /** 上面那些词的单字形式，用来识别「嗯嗯嗯嗯」这种没收录的重复写法。 */
        internal val DEFAULT_FILLER_CHARS = setOf(
            '嗯', '哦', '噢', '喔', '呃', '诶', '欸', '唉', '哎', '啊', '呀',
        )
    }
}
