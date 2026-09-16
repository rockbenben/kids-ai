package io.github.rockbenben.kidsai.util

/**
 * 统一错误模型（方案 §84）。
 *
 * 硬性约定：底层模块（Audio / VAD / ASR / LLM / TTS）不允许直接抛出裸的
 * `RuntimeException` 让整个会话崩掉。所有可预期的失败都必须表达为 [EngineError]，
 * 由 ConversationEngine 决定如何降级、提示与恢复。
 */
sealed interface EngineError {

    data object MicrophonePermissionDenied : EngineError

    data object AudioUnavailable : EngineError

    data object NetworkUnavailable : EngineError

    data object AsrFailed : EngineError

    data object LlmTimeout : EngineError

    /**
     * 供应商拒绝了这次调用：密钥不对、或账号没有权限（HTTP 401 / 403）。
     *
     * 单独一个类型是因为它是**用户最可能犯的错**：BYO-key 的 App 里，
     * 密钥抄错一位、复制时带上空格、或者用的是没有该模型权限的密钥 ——
     * 都会走到这里。而它和「超时」「网络」的排查方向完全不同。
     *
     * ⚠️ 名字里**没有** `Llm` 前缀（原来是 `LlmAuthFailed`）。
     * 语音合成直连厂商之后，同一个语义也会出现在那条路上 ——
     * 一个带 `Llm` 的名字会让「TTS 报 LlmAuthFailed」读起来像接错了线。
     * 和 `LlmModelOption → ProviderOption` 是同一条理由。
     */
    data object AuthFailed : EngineError

    /** 额度用完或请求太频繁（HTTP 429）。理由同 [AuthFailed]。 */
    data object QuotaExceeded : EngineError

    data object TtsFailed : EngineError

    data class Unknown(val message: String) : EngineError
}

/** 携带 [EngineError] 的可恢复异常。 */
class EngineException(
    val error: EngineError,
    cause: Throwable? = null,
) : Exception(error.toString(), cause)

/**
 * 供 UI / 日志使用的自然语言描述。
 *
 * 刻意写成纯 Kotlin 常量而不是 `strings.xml`：
 * [io.github.rockbenben.kidsai.conversation.ConversationReducer] 必须是纯函数，
 * 否则无法在 JVM 单元测试里直接验证状态迁移。
 * 等真正需要多语言时，再把文案抽到资源层。
 */
fun EngineError.toUserMessage(): String = when (this) {
    EngineError.MicrophonePermissionDenied -> "无法使用麦克风，请检查权限"
    EngineError.AudioUnavailable -> "麦克风暂时不可用"
    EngineError.NetworkUnavailable -> "网络连接出现问题"
    EngineError.AsrFailed -> "我刚才没有听清，你再说一次好吗？"
    EngineError.LlmTimeout -> "嗯，我想听你继续说。"
    EngineError.AuthFailed -> "API Key 不对，或者这个账号没有调用权限"
    EngineError.QuotaExceeded -> "额度用完或请求太频繁"
    EngineError.TtsFailed -> "声音暂时放不出来"
    is EngineError.Unknown -> "出了一点小问题"
}
