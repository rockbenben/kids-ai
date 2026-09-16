package io.github.rockbenben.kidsai.vad

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Silero VAD 的 ONNX 推理封装（方案 §15）。
 *
 * 这个类**刻意不依赖任何 Android API**：
 * 模型以 `ByteArray` 传入，因此它既能在 Android 上跑（由 [SileroVadEngine] 从 assets 读字节），
 * 也能在普通 JVM 单元测试里用桌面版 onnxruntime 真实验证推理结果。
 *
 * 官方调用约定（`src/silero_vad/utils_vad.py` 的 `OnnxWrapper.__call__`）：
 * ```text
 * state   = zeros(2, 1, 128)          # LSTM 状态
 * context = zeros(1, 64)              # 16kHz 下的上下文
 * 每一帧：
 *     x = concat([context, frame_512], dim=1)   # -> (1, 576)
 *     out, state = session.run(["input", "state", "sr"], {...})
 *     context = x[..., -64:]
 * ```
 *
 * **最容易踩的坑**：输入不是 512 而是 **576** 个采样，
 * 前 64 个必须是上一帧的尾部。少拼这 64 个采样，
 * 模型会对真实语音也输出接近 0 的概率（看起来「模型坏了」，其实是喂错了）。
 *
 * 实测（Silero 官方 60s 测试音频，16kHz）：
 * - 纯静音：max 0.0089
 * - 白噪声 -20dB：max 0.0298
 * - 真实语音：mean 0.778，median 0.9997，74.8% 的帧 > 0.9
 * 所以 0.5 是一个安全的分界。
 */
class SileroVadModel(
    modelBytes: ByteArray,
    val config: VadConfig = VadConfig(),
    intraOpThreads: Int = 1,
) : AutoCloseable {

    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val options: OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        // 端侧推理：单线程足够，多线程反而更容易被系统调度打断而增加抖动。
        setIntraOpNumThreads(intraOpThreads)
        setInterOpNumThreads(1)
    }
    private val session: OrtSession

    private val state = FloatArray(STATE_ELEMENTS)
    private val context = FloatArray(config.contextSamples)
    private val input = FloatArray(config.contextSamples + config.frameSamples)

    private val inputShape = longArrayOf(1, input.size.toLong())
    private val stateShape = longArrayOf(STATE_LAYERS.toLong(), 1, STATE_DIM.toLong())
    private val scalarShape = LongArray(0)

    /** 单帧需要的字节数。 */
    val frameBytes: Int = config.frameBytes

    init {
        if (modelBytes.isEmpty()) {
            throw EngineException(EngineError.Unknown("VAD 模型为空"))
        }
        session = try {
            environment.createSession(modelBytes, options)
        } catch (t: Throwable) {
            throw EngineException(EngineError.Unknown("VAD 模型加载失败"), t)
        }
    }

    /**
     * 处理一帧。
     *
     * @param frame PCM 16-bit 小端，长度必须正好是 [frameBytes]。
     */
    fun process(frame: ByteArray): VadResult {
        if (frame.size != frameBytes) {
            throw EngineException(
                EngineError.Unknown("VAD 需要 $frameBytes 字节一帧，实际 ${frame.size}"),
            )
        }

        // 1. 拼接输入：context(64) + 本帧(512)
        System.arraycopy(context, 0, input, 0, config.contextSamples)
        pcm16ToFloat(frame, input, config.contextSamples)

        // 2. 推理
        val probability = runInference()

        // 3. 更新 context：本次输入的尾部 64 个采样
        System.arraycopy(
            input,
            input.size - config.contextSamples,
            context,
            0,
            config.contextSamples,
        )

        return VadResult(
            speech = probability >= config.speechThreshold,
            confidence = probability,
        )
    }

    /** 清空 LSTM 状态与上下文。新的一段对话开始时调用。 */
    fun reset() {
        state.fill(0f)
        context.fill(0f)
    }

    override fun close() {
        try {
            session.close()
        } catch (_: Throwable) {
            // 关闭失败没有可恢复动作，忽略。
        }
        try {
            options.close()
        } catch (_: Throwable) {
            // 同上。
        }
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private fun runInference(): Float {
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), inputShape).use { inputTensor ->
            OnnxTensor.createTensor(environment, FloatBuffer.wrap(state), stateShape).use { stateTensor ->
                OnnxTensor.createTensor(
                    environment,
                    LongBuffer.wrap(longArrayOf(config.sampleRateHz.toLong())),
                    scalarShape,
                ).use { sampleRateTensor ->

                    val feeds = mapOf(
                        INPUT_NAME to inputTensor,
                        STATE_NAME to stateTensor,
                        SAMPLE_RATE_NAME to sampleRateTensor,
                    )

                    session.run(feeds).use { outputs ->
                        @Suppress("UNCHECKED_CAST")
                        val probability = (outputs[0].value as Array<FloatArray>)[0][0]

                        @Suppress("UNCHECKED_CAST")
                        val nextState = outputs[1].value as Array<Array<FloatArray>>
                        copyState(nextState)

                        return probability
                    }
                }
            }
        }
    }

    /** 把 (2, 1, 128) 的输出状态摊平成 (256)。 */
    private fun copyState(nextState: Array<Array<FloatArray>>) {
        var index = 0
        for (layer in nextState) {
            for (batch in layer) {
                if (index + batch.size > state.size) return
                System.arraycopy(batch, 0, state, index, batch.size)
                index += batch.size
            }
        }
    }

    /** PCM 16-bit 小端 → float，与官方实现一致地除以 32768。 */
    private fun pcm16ToFloat(pcm: ByteArray, out: FloatArray, outOffset: Int) {
        var byteIndex = 0
        var outIndex = outOffset
        while (byteIndex + 1 < pcm.size) {
            val low = pcm[byteIndex].toInt() and 0xFF
            val high = pcm[byteIndex + 1].toInt()
            val sample = ((high shl 8) or low).toShort()
            out[outIndex] = sample / 32_768f
            byteIndex += 2
            outIndex++
        }
    }

    private companion object {
        const val INPUT_NAME = "input"
        const val STATE_NAME = "state"
        const val SAMPLE_RATE_NAME = "sr"

        const val STATE_LAYERS = 2
        const val STATE_DIM = 128
        const val STATE_ELEMENTS = STATE_LAYERS * STATE_DIM
    }
}
