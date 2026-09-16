package io.github.rockbenben.kidsai.vad

import android.content.res.AssetManager
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.Logger

/**
 * 从 APK assets 加载 Silero VAD 模型（方案 §15）。
 *
 * 这一层只做「Android 侧的事」——读 assets、日志、异常包装；
 * 真正的推理在纯 JVM 的 [SileroVadModel] 里，因此那部分可以被单元测试真实验证。
 */
class SileroVadEngine private constructor(
    private val model: SileroVadModel,
) : VadEngine {

    override val name: String = NAME

    override fun process(audio: ByteArray): VadResult = model.process(audio)

    override fun reset() = model.reset()

    fun close() = model.close()

    companion object {
        const val NAME = "silero"

        /** 模型文件名。放在 `app/src/main/assets/` 下。 */
        const val ASSET_NAME = "silero_vad.onnx"

        private const val TAG = "SileroVad"

        /**
         * 从 assets 加载模型。
         *
         * 失败时抛 [EngineException]（可恢复），由 [VadEngineFactory] 决定是否降级。
         */
        fun fromAssets(
            assets: AssetManager,
            config: VadConfig = VadConfig(),
        ): SileroVadEngine {
            val bytes = try {
                assets.open(ASSET_NAME).use { it.readBytes() }
            } catch (t: Throwable) {
                throw EngineException(EngineError.Unknown("assets 中读不到 $ASSET_NAME"), t)
            }

            val model = SileroVadModel(bytes, config)
            Logger.i(TAG) {
                "Silero VAD 已加载：modelBytes=${bytes.size} frameBytes=${model.frameBytes}"
            }
            return SileroVadEngine(model)
        }
    }
}
