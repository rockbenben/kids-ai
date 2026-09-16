package io.github.rockbenben.kidsai.asr

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * ASR 的会话级编排（方案 §17）。
 *
 * 分工：
 * - [AsrProvider] 负责「怎么把音频送出去」；
 * - [AsrEngine] 负责「什么时候开一段、什么时候结束、pre-roll 怎么拼、失败怎么办」。
 *
 * ConversationEngine 只认这个接口，因此换传输方式（WebSocket / HTTP 分块 / 端上模型）
 * 不需要改引擎一行代码（方案 §82）。
 *
 * 必须支持 partial（方案 §18）：孩子说「我今天在学校……」时，
 * ASR 应该不断产生「我」「我今天」「我今天在」「我今天在学校」，
 * 让上层能提前判断语义是否完整，而不是干等 final。
 */
interface AsrEngine {

    /** 实现名，仅用于日志与调试面板，不得用于业务分支。 */
    val name: String

    /**
     * 当前会话 ID（方案 §41）。
     *
     * 暴露它是为了让 LLM 侧用**同一个** sessionId 请求后端 ——
     * 否则后端无法把一轮里的 ASR 与 LLM 调用串起来做日志和限流。
     * 未开始时为 `null`。
     */
    val sessionId: String?

    val state: StateFlow<AsrState>

    /** 开启一次识别会话。重复调用是安全的。 */
    suspend fun start()

    /** 结束会话并释放连接。 */
    suspend fun stop()

    /**
     * 标记一段语音开始。
     *
     * @param preRoll 本地缓存的「说话之前」的音频（方案 §89）。
     *   它会先被送出去，避免孩子开头的第一个字被 VAD 的判定延迟吃掉。
     */
    fun beginUtterance(preRoll: ByteArray = ByteArray(0))

    /** 送一块 PCM。不在语音段内时会被忽略。 */
    fun sendAudio(audio: ByteArray)

    /** 标记一段语音结束。注意这**不等于** turn 结束（方案 §2.1）。 */
    fun endUtterance()

    /** partial 与 final 结果统一从这里出来。 */
    fun results(): Flow<AsrResult>
}
