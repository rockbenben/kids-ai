package io.github.rockbenben.kidsai.asr

/**
 * ASR 结果（方案 §17）。
 *
 * [isFinal] 的区别非常重要（方案 §18）：
 * - `false` 表示 partial，还会继续变化，系统用它提前判断「语义是否已经完整」；
 * - `true` 表示这一小段识别结束，**不代表孩子说完了**。
 */
data class AsrResult(
    val text: String,
    val isFinal: Boolean,
    /**
     * 置信度；**null 表示「这条路给不出置信度」**，不是「置信度很低」。
     *
     * ## 为什么是可空的，而不是用 0f 表示未知
     *
     * 原来这里是 `Float`，三条 ASR 路里有两条只能填一个**编出来的固定值**
     * （见 `DirectOpenAiAsrProvider` 与 `VoskAsrProvider`）。那个数字会被
     * 调试面板原样显示出来 —— 于是界面上出现一个「看起来是测量结果」的常数。
     *
     * 更要命的是它会被**判断逻辑**误用。方案 §20 要求 TurnDetector 考虑
     * ASR 置信度，而一条「置信度 < 0.5 就当噪声」的规则，在
     * 「未知填 0」的约定下会把**所有**拿不到置信度的结果判成噪声 ——
     * 那不是策略激进，那是拿假数据做决定。
     *
     * 所以这里把「未知」变成一个**能被表达的值**。要用它的地方必须先处理
     * null，而处理 null 的时候人自然会去想「那这种情况下该怎么办」。
     *
     * 各条路目前的情况：
     * ```text
     * 自建后端     服务端返回什么就是什么（可能为 null）
     * 直连云端     接口不返回置信度 → null
     * 本机识别     最终结果用 Vosk 的逐词 conf 取平均；中间结果 Vosk 不给 → null
     * ```
     */
    val confidence: Float?,
    val startTimeMs: Long,
    val endTimeMs: Long,
)
