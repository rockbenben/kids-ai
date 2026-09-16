package io.github.rockbenben.kidsai.classifier

/**
 * 规则版声音分类（方案 §16 的「第一版」）。
 *
 * 方案明确说了**不要第一版就训练复杂音频分类模型**，先用便宜的组合拳。
 * 这里实现的就是那一版：只看 ASR 文本、ASR 置信度、VAD 给的人声时长。
 *
 * ## 它真正解决的问题
 *
 * 真机反馈：「不是人声在发声，它依然直接就中断了」。
 * 而更深一层的表现是 —— 孩子咳嗽一声，AI 认真地回一句
 * 「嗯，我在听呀，你想说什么？」。这一版就是来堵这个的。
 *
 * ## 规则表
 *
 * ```text
 * 1. 文本是咳嗽拟声（咳、咳咳、咳了两下…）      → COUGH
 * 2. 文本是笑声拟声（哈哈、呵呵、嘿嘿…）        → LAUGHTER
 * 3. 文本非空，且不是上面两种                   → CHILD_SPEECH
 * 4. 没有文本 + 人声很短（< shortUtteranceMs）  → NOISE
 * 5. 没有文本 + 置信度明确很低                  → NOISE
 * 6. 其余（没有文本、也没法判断）               → UNKNOWN
 * ```
 *
 * ## 三条刻意的「不假装」
 *
 * 1. **不区分大人和孩子。** 规则版做不到这件事 —— 大人和孩子说
 *    「我要喝水」的文本一模一样。假装能分，只会在某一天把孩子的说话
 *    判成 `ADULT_SPEECH`，而那时 AI 就不理他了。所以第 3 条一律给
 *    `CHILD_SPEECH`（`ADULT_SPEECH` 留在词汇表里给将来的模型用）。
 *
 * 2. **不返回 `MUSIC` / `TV`。** 判断「这是电视声」需要频谱特征或模型，
 *    文本规则做不到。它们在 [SpeechClass] 里是给将来留的位置，
 *    但**这一版永远不会返回它们** —— 与其猜一个，不如给 `UNKNOWN`。
 *
 * 3. **拿不准时给 `UNKNOWN` 而不是 `NOISE`。** 两者都会送 ASR，
 *    但只有 `NOISE` 会被拦下不让 AI 回复。判错的代价是不对称的
 *    （见 [ClassificationResult] 的类注释），所以「拿不准」必须落在放行那一侧。
 *
 * ## 它拦不住什么
 *
 * 背景里的人声（电视里有人在说话）会被转写成正常句子，然后 AI 照常回复。
 * 这一版对此**无能为力**，要等模型版。README 里如实写了这一点。
 */
class RuleBasedSpeechClassifier(
    /**
     * 没有识别文本、且人声短于这个长度 → 当成噪音（方案 §16 的「短促声音」）。
     *
     * 取值依据：咳嗽 200~500ms，关门/碰撞 <300ms，
     * 而孩子即使只说一个词（「好」「不要」）一般也在 400ms 以上，
     * 说完整一句话是 1~3 秒。所以 600ms 落在「爆音」与「一个词」之间。
     *
     * ⚠️ 调大它会让更多噪音被当成 `UNKNOWN`（于是 AI 可能回一句莫名其妙的话），
     * 调小它会让更多「孩子说了但没识别出来」的短句被当成噪音
     * （于是「识别不出来」那条告警不再触发）。
     */
    private val shortUtteranceMs: Long = DEFAULT_SHORT_UTTERANCE_MS,
    /**
     * 没有识别文本、且 ASR 明确给出了一个很低的置信度 → 当成噪音。
     *
     * ⚠️ 只在置信度**非 null** 时才用这条。`null` 表示「这家不返回置信度」
     * （OpenAI 兼容的转写接口就是这样），那是**不知道**，不是「很低」。
     * 把 null 当成低置信度会让所有云端识别的结果都被判成噪音。
     */
    private val lowConfidenceThreshold: Float = DEFAULT_LOW_CONFIDENCE,
) : SpeechClassifier {

    override suspend fun classify(
        transcript: String?,
        asrConfidence: Float?,
        speechDurationMs: Long,
    ): ClassificationResult {
        val text = transcript.orEmpty().trim()

        if (text.isNotEmpty()) return classifyByText(text)

        // —— 没有识别文本 ——
        //
        // 两种原因在文本上看不出来，只能靠旁证：
        //   真的是噪音（咳嗽、碰撞、电视声）  → 不需要 AI 回应，也不该报警
        //   孩子说了话，只是没被识别出来      → 不需要 AI 回应，但**该**报警
        //
        // ⚠️ 条件里必须有 `> 0`：0 表示「引擎没记到时长」（VAD 没报过
        // SpeechEnded），那是**不知道**，不是「很短」。把 0 判成噪音
        // 会让这一轮静默消失，而且连「没识别出内容」的告警也不会触发。
        if (speechDurationMs > 0 && speechDurationMs < shortUtteranceMs) {
            return result(
                SpeechClass.NOISE,
                NOISE_SHORT_CONFIDENCE,
                "没有人声文本，且这一段只有 ${speechDurationMs}ms（< ${shortUtteranceMs}ms）—— 短促声音按噪音处理",
            )
        }

        if (asrConfidence != null && asrConfidence < lowConfidenceThreshold) {
            return result(
                SpeechClass.NOISE,
                NOISE_LOW_CONFIDENCE,
                "没有人声文本，且 ASR 置信度只有 $asrConfidence（< $lowConfidenceThreshold）",
            )
        }

        // 拿不准 —— 注意这里**不能**返回 NOISE，见类注释第 3 条。
        return result(
            SpeechClass.UNKNOWN,
            UNKNOWN_CONFIDENCE,
            "没有识别文本，但也没有证据说明它是噪音（时长 ${speechDurationMs}ms，" +
                "置信度 ${asrConfidence ?: "这家不返回"}）",
        )
    }

    /**
     * 有文本时的判定。
     *
     * 顺序要紧：**先看拟声词，再看长度**。反过来的话，
     * 「咳咳」只有两个字，会先落到「太短」那条上去。
     */
    private fun classifyByText(text: String): ClassificationResult {
        val normalized = normalize(text)

        if (isCough(normalized)) {
            return result(SpeechClass.COUGH, COUGH_CONFIDENCE, "整串命中咳嗽拟声词表（${normalized.length} 字）")
        }
        if (isLaughter(normalized)) {
            return result(SpeechClass.LAUGHTER, LAUGHTER_CONFIDENCE, "整串命中笑声拟声词表（${normalized.length} 字）")
        }

        // 规则版分不出大人和孩子，所以一律给 CHILD_SPEECH —— 见类注释第 1 条。
        return result(
            SpeechClass.CHILD_SPEECH,
            SPEECH_CONFIDENCE,
            "有识别文本（${normalized.length} 字），按「在跟 AI 说话」处理",
        )
    }

    private fun isCough(normalized: String): Boolean {
        if (normalized in COUGH_WORDS) return true
        // 「咳」重复若干次（咳、咳咳、咳咳咳…），以及带语气词的「咳咳咳」
        if (normalized.length >= MIN_REPEAT_LENGTH && normalized.all { it == '咳' }) return true
        return false
    }

    private fun isLaughter(normalized: String): Boolean {
        if (normalized in LAUGHTER_WORDS) return true
        // 「哈哈哈」「呵呵呵呵」这类重复字符
        val first = normalized.firstOrNull() ?: return false
        if (first !in LAUGHTER_CHARS) return false
        return normalized.length >= MIN_REPEAT_LENGTH && normalized.all { it == first }
    }

    /**
     * 归一化：去掉空白与常见标点，让「咳、咳」「咳 咳」和「咳咳」等价。
     *
     * ASR 经常把一次咳嗽切成「咳。咳。」—— 不归一化的话这些会落到
     * 「有文本 → CHILD_SPEECH」，AI 就会对着两声咳嗽认真回一句话。
     *
     * ⚠️ 实现搬到了 [SpeechTextNormalizer]：`BargeInJudge`（伪双工那边）
     * 需要**同一件事**，而两份词表一定会飘。这里保留一个同名的私有转发，
     * 只是为了让下面那些调用点读起来不变。
     */
    private fun normalize(text: String): String = SpeechTextNormalizer.normalize(text)

    private fun result(speechClass: SpeechClass, confidence: Float, reason: String) =
        ClassificationResult(speechClass = speechClass, confidence = confidence, reason = reason)

    companion object {
        /** 见构造参数 `shortUtteranceMs` 的说明。 */
        const val DEFAULT_SHORT_UTTERANCE_MS = 600L

        /** 见构造参数 `lowConfidenceThreshold` 的说明。 */
        const val DEFAULT_LOW_CONFIDENCE = 0.35f

        /** 至少重复这么多次才算拟声（「咳」一个字可能真的是在说话）。 */
        private const val MIN_REPEAT_LENGTH = 2

        private const val SPEECH_CONFIDENCE = 0.80f
        private const val COUGH_CONFIDENCE = 0.85f
        private const val LAUGHTER_CONFIDENCE = 0.80f
        private const val NOISE_SHORT_CONFIDENCE = 0.70f
        private const val NOISE_LOW_CONFIDENCE = 0.60f
        private const val UNKNOWN_CONFIDENCE = 0.30f

        /**
         * 咳嗽的常见写法。
         *
         * ⚠️ 只放**拟声词本身**。像「我咳嗽了」这种是在说话，
         * 不能被拦掉 —— 所以匹配的是归一化后的整串相等，不是 `contains`。
         *
         * 也刻意**没有**放「卡」：它在普通话里是「卡住了」的卡，
         * 孩子完全可能说这么一个字，而那样他就被当成咳嗽、AI 不理他了。
         * 同一条理由排除了「咳嗽」「咳嗽声」—— 那是**描述**咳嗽，不是咳嗽。
         */
        private val COUGH_WORDS = setOf(
            "咳", "咳咳", "咳咳咳", "咳咳咳咳",
            "喀", "喀喀",
        )

        /**
         * 笑声的常见写法。
         *
         * 同样只放拟声词本身：「哈哈」是笑，「哈哈镜」不是（所以用相等而不是 contains）。
         * 没有放「大笑」「笑声」—— 孩子可能真的说出这两个词。
         */
        private val LAUGHTER_WORDS = setOf(
            "哈", "哈哈", "哈哈哈", "哈哈哈哈", "哈哈哈哈哈",
            "呵", "呵呵", "呵呵呵", "嘿嘿", "嘿嘿嘿",
            "嘻嘻", "嘻嘻嘻", "噗嗤", "扑哧",
        )

        /** 笑声的重复字符。 */
        private val LAUGHTER_CHARS = setOf('哈', '呵', '嘿', '嘻')
    }
}
