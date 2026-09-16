package io.github.rockbenben.kidsai.vad

import android.content.Context
import io.github.rockbenben.kidsai.util.Logger

/**
 * VAD 引擎的装配结果。
 *
 * [degradation] 非空表示「本该用 Silero，实际退到了能量型」——
 * 这件事必须能被看到：能量型 VAD 不会崩，只是判定质量下降，
 * 属于典型的**静默降级**，不主动报出来就没人会发现。
 */
data class VadEngineSelection(
    val engine: VadEngine,
    val degradation: String? = null,
)

object VadEngineFactory {

    private const val TAG = "VadEngineFactory"

    fun create(
        context: Context,
        config: VadConfig = VadConfig(),
    ): VadEngine = createWithReport(context, config).engine

    fun createWithReport(
        context: Context,
        config: VadConfig = VadConfig(),
    ): VadEngineSelection = try {
        val engine = SileroVadEngine.fromAssets(context.applicationContext.assets, config)
        Logger.i(TAG) { "VAD 实现 = ${engine.name}" }
        VadEngineSelection(engine)
    } catch (t: Throwable) {
        Logger.e(TAG, t) { "Silero VAD 不可用，降级为能量型 VAD（${EnergyVadEngine.NAME}）" }
        VadEngineSelection(
            engine = EnergyVadEngine(config),
            degradation = "Silero VAD 加载失败，已降级为能量型 —— " +
                "对「孩子说完了没有」的判定会变差（原因：${t.message ?: t::class.simpleName}）",
        )
    }
}
