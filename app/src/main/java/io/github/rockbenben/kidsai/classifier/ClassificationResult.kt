package io.github.rockbenben.kidsai.classifier

/**
 * 声音分类结果（方案 §16）。
 *
 * ## [canTriggerResponse] 为什么是**黑名单**而不是白名单
 *
 * 它原来是「只有 `CHILD_SPEECH` 可以」，注释里也写了那个坑：
 *
 * > 第一版的分类器**没有模型** —— 它只能靠 VAD + 置信度 + 文本规则去猜，
 * > 于是「拿不准」时最自然的返回值就是 `UNKNOWN`。把两者直接接起来，
 * > 结果就是：**孩子说话，AI 永远不回复。**
 *
 * 接的时候必须显式做这个决定，所以这里把决定写下来：
 * **`UNKNOWN` 放行。**
 *
 * 判据是方案 §2.1 那条不对称的取舍 —— 判错的代价不一样：
 * ```text
 * 把孩子的说话误判成噪音 → AI 一声不响，孩子对着一个哑巴说话（最坏的体验）
 * 把噪音误判成说话       → 多一次没必要的回复（顶多答非所问）
 * ```
 * 所以**只有「明确认出不是说话」的才拦**，拿不准一律放行。
 * 黑名单正好表达这件事：新增一个 `SpeechClass` 时默认是放行的，
 * 想拦它必须显式加进来 —— 而不是新增一个类型就悄悄把孩子的说话也拦掉。
 *
 * ⚠️ 注意「明确认出不是说话」这一组里**包含笑声**（方案 §62 明说笑声
 * 「不能直接调用 LLM」）—— 它不是靠这里判出来的「拿不准」，
 * 而是分类器**明确认出**了「这是笑声」。两者的区别见 [canTriggerResponse]。
 *
 * 这也解释了 [shouldTranscribe] 为什么反过来是白名单：多送一次转写只是
 * 花点时间，而**少送一次就是漏掉孩子说的话**，两个方向的代价不对等。
 */
data class ClassificationResult(
    val speechClass: SpeechClass,
    val confidence: Float,
    /**
     * 判定依据，给调试面板看。
     *
     * ## ⚠️ 不能带识别出来的原文，只能带长度
     *
     * 它经 `ConversationDebugState.speechClassReason` 一路走到调试面板底部的
     * **「复制诊断信息」**，而那份报告是要**贴出去**的（离开这台设备）。
     * 方案 §7 / §56：报告里只给长度、不给内容。
     *
     * 面板上的 `partial` / `final` 两行本来就显示原文（本机、临时，那是刻意的），
     * 所以「想对照着看」并不缺 —— 缺的只是别把它复制走。
     *
     * ⚠️ 这条曾经被破过：理由里写着「文本是咳嗽拟声：「$text」」，
     * 于是孩子说的前 20 个字会跟着报告一起被复制出去。
     * 现在由 `DiagnosticsPrivacyTest` 守着（它按 4-gram 检查整份报告）。
     */
    val reason: String,
) {
    /** 是否值得继续送进 ASR。 */
    val shouldTranscribe: Boolean
        get() = speechClass == SpeechClass.CHILD_SPEECH ||
            speechClass == SpeechClass.ADULT_SPEECH ||
            speechClass == SpeechClass.UNKNOWN

    /**
     * 是否允许触发 AI 回复。
     *
     * 咳嗽、噪声、笑声、音乐、电视一律不允许。其余（含 `UNKNOWN`）都放行 ——
     * 见类注释里那段取舍。
     *
     * ## 笑声为什么也拦掉
     *
     * 方案 §62 把输入输出写得很死：
     * ```text
     * 输入：笑声
     * 预期：NOISE / BACKCHANNEL
     * 不能直接：调用 LLM
     * ```
     * 也就是说笑声该走一条**固定的短反馈**（backchannel），而不是让模型自由发挥。
     * 而 backchannel 那一档**还没做**，现在放行的话，孩子笑一声会换来一段
     * 最多 80 字的正经回复 —— 那是 §62 明确不许的。
     *
     * 所以这里先拦掉，等 backchannel 落地再放开：
     * 那时的正确形态是「允许回复，但把回复限制在固定的短反馈里」，
     * 而不是现在这样简单地放行。
     */
    val canTriggerResponse: Boolean
        get() = speechClass !in NON_RESPONSE_CLASSES

    private companion object {
        /**
         * **明确不是「在跟 AI 说话」**的声音。
         *
         * 加成员时请连同 [SpeechClassifierRulesTest] 里那条集合相等的断言一起改 ——
         * 它会逼你想清楚「这一类到底该不该让 AI 开口」。
         */
        val NON_RESPONSE_CLASSES = setOf(
            SpeechClass.NOISE,
            SpeechClass.COUGH,
            SpeechClass.LAUGHTER,
            SpeechClass.MUSIC,
            SpeechClass.TV,
        )
    }
}
