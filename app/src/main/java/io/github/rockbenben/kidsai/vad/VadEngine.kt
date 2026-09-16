package io.github.rockbenben.kidsai.vad

/**
 * 语音活动检测抽象（方案 §14 / §15）。
 *
 * 第一版推荐 Silero VAD 或其它 ONNX Runtime Mobile 兼容模型：
 * 本地运行、CPU 占用低、延迟低、不依赖网络、可连续运行。
 *
 * **不要**把具体模型写死在 ConversationEngine 里——引擎只认这个接口（方案 §15 结尾）。
 */
interface VadEngine {

    /** 实现名，仅用于日志与调试面板，不得用于业务分支。 */
    val name: String

    /**
     * 处理一帧 PCM。
     *
     * @param audio PCM 16-bit 小端、mono、16kHz，长度必须正好是
     *   [VadConfig.frameBytes]（Silero @16kHz 为 1024 字节 / 512 采样）。
     */
    fun process(audio: ByteArray): VadResult

    /** 重置内部状态（例如一次 utterance 结束、或 AI 开始说话时）。 */
    fun reset()
}
