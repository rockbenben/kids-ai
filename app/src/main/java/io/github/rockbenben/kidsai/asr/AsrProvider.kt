package io.github.rockbenben.kidsai.asr

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * ASR 供应商抽象（方案 §43 / §82）——**传输层**。
 *
 * 它只负责「把音频送到某个地方，把识别结果取回来」。
 * 会话生命周期、pre-roll 拼接、失败恢复属于 [AsrEngine] 的职责。
 *
 * 分成两层的意义：换传输方式（WebSocket / HTTP 分块 / 端上模型）
 * 只需要新写一个 Provider，[AsrEngine] 与 ConversationEngine 都不用动。
 *
 * 关键红线（方案 §45）：
 * ```text
 * Android → 自己的 Backend → 第三方 ASR
 * ```
 * Android 客户端里**不允许**出现任何第三方 ASR 的 API Key，
 * 因为 APK 可以被反编译。
 */
interface AsrProvider {

    /** 供应商名，仅用于日志与调试，不得用于业务分支。 */
    val name: String

    val state: StateFlow<AsrState>

    /** 建立一个识别会话。 */
    suspend fun open(sessionId: String)

    /** 标记一段语音开始（对应协议里的 `audio.start`）。 */
    fun beginUtterance()

    /** 送一块 PCM（走 Binary Frame，方案 §40）。 */
    fun sendAudio(audio: ByteArray)

    /** 标记一段语音结束（对应协议里的 `audio.end`）。 */
    fun endUtterance()

    /** 关闭会话，释放底层连接。 */
    suspend fun close()

    /** partial 与 final 结果统一从这里出来（方案 §17 / §18）。 */
    fun results(): Flow<AsrResult>
}
