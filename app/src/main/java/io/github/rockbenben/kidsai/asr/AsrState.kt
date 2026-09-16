package io.github.rockbenben.kidsai.asr

/**
 * ASR 的运行状态。
 *
 * 为什么需要它：方案 §65 要求「ASR 失败不能导致 App 崩溃」，
 * 而且失败必须能被 UI 与调试面板看见。把失败塞进 [AsrResult] 会污染
 * 「识别结果」这个语义，所以单独用一个状态流表达。
 */
sealed interface AsrState {

    /** 尚未开始。 */
    data object Idle : AsrState

    /** 正在建立连接 / 握手。 */
    data object Connecting : AsrState

    /** 连接可用，可以送音频。 */
    data object Ready : AsrState

    /**
     * 没有配置后端地址。
     *
     * 这是一种**正常**状态而不是错误：VAD、状态机、UI 都照常工作，
     * 只是没有识别结果。调试面板会明确显示它，而不是假装在连接。
     */
    data object NotConfigured : AsrState

    /** 连接失败、重试耗尽，或服务端明确报错。 */
    data class Failed(val message: String) : AsrState
}
