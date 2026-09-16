package io.github.rockbenben.kidsai.classifier

/**
 * 声音类型（方案 §16）。
 *
 * VAD 只知道「有声音」；[SpeechClassifier] 进一步回答「这是什么声音」——
 * 这一步最终决定「咳嗽 / 笑声 / 电视声要不要触发 AI 回复」。
 *
 * ## 哪些成员这一版真的会产生
 *
 * 实现是 [RuleBasedSpeechClassifier]（方案 §16 明确说第一版不要用模型）。
 * 它只看 ASR 文本、置信度和人声时长，所以：
 * ```text
 * 会产生    CHILD_SPEECH（所有有文本、又不是拟声词的）
 *           COUGH / LAUGHTER（文本是拟声词）
 *           NOISE（没有文本 + 短促 或 置信度很低）
 *           UNKNOWN（没有文本，也没有证据说是噪音）
 * 不会产生  ADULT_SPEECH  规则版分不出大人和孩子（文本一模一样）
 *           MUSIC / TV    需要频谱特征或模型
 * ```
 * 后三个是**给将来的模型版留的位置**，不是已经能用的能力 ——
 * 但它们已经在 [ClassificationResult] 的判定里了，
 * 所以将来换上模型时不需要再改那一层。
 */
enum class SpeechClass {

    /** 孩子本人说话。 */
    CHILD_SPEECH,

    /**
     * 大人说话。
     *
     * ⚠️ 规则版**不会返回它** —— 文本上看不出是大人还是孩子。
     * 保留在词汇表里是因为「把孩子的说话判成大人」的后果是 AI 不理他，
     * 所以宁可一律给 [CHILD_SPEECH]，等模型版再细分。
     */
    ADULT_SPEECH,

    /** 噪声：碰撞、摩擦、物体掉落。 */
    NOISE,

    /** 笑声。可能触发 backchannel，但**不能**触发长回复（方案 §62）。 */
    LAUGHTER,

    /** 咳嗽。绝对不能触发回复（方案 §62）。 */
    COUGH,

    /** 音乐。 */
    MUSIC,

    /** 电视 / 背景人声。 */
    TV,

    /**
     * 拿不准。
     *
     * ⚠️ **它会触发 AI 回复**（见 [ClassificationResult] 的类注释）——
     * 拿不准时放行是刻意的：把孩子的说话拦掉比多回一句糟得多。
     */
    UNKNOWN,
}
