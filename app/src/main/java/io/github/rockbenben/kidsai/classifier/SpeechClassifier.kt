package io.github.rockbenben.kidsai.classifier

/**
 * 声音分类抽象（方案 §16）。
 *
 * 第一版**不要**训练复杂音频分类模型，先用便宜的组合拳：
 * ```text
 * VAD + ASR confidence + 文本规则
 * ```
 * 例如：
 * ```text
 * 没有 ASR 文本 + 短促声音 + 低 confidence = noise
 * ```
 * 之后再替换成专门的音频分类模型，接口不变。
 *
 * ## 参数为什么是这三样，而不是「一段音频」
 *
 * 它原来声明成 `classify(audio: ByteArray, transcript, asrConfidence)` ——
 * 而 `audio` 是一个**规则版实现根本用不到**的参数：判断「咳咳」是不是咳嗽
 * 只需要文本。留着它的后果有两个：每个实现都得先解释一遍「我为什么不用它」，
 * 而且接线的人会以为音频已经传进来了（其实链路里没有，引擎不攒整段音频）。
 *
 * 所以这里只声明第一版真的需要的东西 —— 恰好就是方案 §16 写的那三样：
 * ```text
 * transcript        ASR 文本（null 表示没识别出内容）
 * asrConfidence     ASR 置信度（null 表示这家不返回置信度）
 * speechDurationMs  这一段人声持续了多久（VAD 给的）
 * ```
 *
 * ⚠️ **将来接模型版时这个签名要改**（那时才真的需要音频）。
 * 那是一次刻意的改动，而不是「补上一个忘了传的参数」——
 * 音频在链路里是流式的，攒出整段是另一件事（内存 + 隐私）。
 */
interface SpeechClassifier {

    /**
     * @param transcript ASR 给出的文本；null 或空白表示没识别出内容
     * @param asrConfidence ASR 置信度。**null 表示这家不返回置信度**，
     *   不能当成「置信度很低」—— OpenAI 兼容的转写接口就不返回它。
     * @param speechDurationMs 这一段人声的时长（VAD 的 `SpeechEnded` 给的）
     */
    suspend fun classify(
        transcript: String?,
        asrConfidence: Float?,
        speechDurationMs: Long,
    ): ClassificationResult
}
