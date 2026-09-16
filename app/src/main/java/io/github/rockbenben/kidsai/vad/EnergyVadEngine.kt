package io.github.rockbenben.kidsai.vad

import io.github.rockbenben.kidsai.audio.AudioLevel
import java.util.Arrays
import kotlin.math.log10

/**
 * 零依赖的能量型 VAD，作为 Silero 模型不可用时的**降级方案**（方案 §84）。
 *
 * 为什么要有它：
 * - Silero 依赖 onnxruntime 原生库。如果某个 ABI 缺失、模型文件损坏、
 *   或者设备内存不足导致加载失败，聊天不应该直接不可用；
 * - 它同时也是单元测试里确定性最强的参照实现。
 *
 * 原理（经典的最小统计量噪声底估计）：
 * 1. 计算当前帧的 RMS 并转成 dB；
 * 2. 用最近约 1 秒内帧能量的**低分位数**估计噪声底——这样既不会被单个
 *    安静帧拖到底，也能在环境变化后 1 秒内跟上；
 * 3. 当前帧相对噪声底的信噪比超过 [snrThresholdDb] 才判为人声；
 * 4. 再加一个绝对能量下限 [minRms]，避免数字静音被算成「有信噪比」。
 *
 * 已知局限（诚实记录）：
 * - 对电视、音乐这类「非平稳但有语音特征」的干扰，区分能力弱于 Silero；
 *    这类场景留给方案 §16 的 SpeechClassifier 处理；
 * - 需要一个短暂的静音段来校准噪声底，所以刚启动的第一秒判定偏保守。
 */
class EnergyVadEngine(
    private val config: VadConfig = VadConfig(),
    private val snrThresholdDb: Float = DEFAULT_SNR_THRESHOLD_DB,
    private val minRms: Float = DEFAULT_MIN_RMS,
) : VadEngine {

    override val name: String = NAME

    private val historyFrames: Int = (1_000L / config.frameMs).toInt().coerceAtLeast(8)
    private val history = FloatArray(historyFrames)
    private val scratch = FloatArray(historyFrames)
    private var historyCount = 0
    private var historyCursor = 0

    /** 最近一次估计出的噪声底（dB）。仅用于调试面板。 */
    var noiseFloorDb: Float = INITIAL_FLOOR_DB
        private set

    override fun process(audio: ByteArray): VadResult {
        val rms = AudioLevel.rms(audio)
        val db = toDb(rms)

        // 先用「历史」估计噪声底，再把当前帧写进历史，
        // 否则这一帧自己的能量会立刻抬高噪声底，把 SNR 抹掉。
        noiseFloorDb = estimateFloor(db)
        pushHistory(db)

        val loudEnough = rms >= minRms
        if (!loudEnough) return VadResult.Silence

        val snr = db - noiseFloorDb
        val speech = snr >= snrThresholdDb
        val confidence = (snr / (snrThresholdDb * 2f)).coerceIn(0f, 1f)
        return VadResult(speech = speech, confidence = confidence)
    }

    override fun reset() {
        historyCount = 0
        historyCursor = 0
        noiseFloorDb = INITIAL_FLOOR_DB
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private fun estimateFloor(currentDb: Float): Float {
        if (historyCount == 0) return currentDb

        System.arraycopy(history, 0, scratch, 0, historyCount)
        Arrays.sort(scratch, 0, historyCount)
        val index = ((historyCount - 1) * FLOOR_PERCENTILE).toInt().coerceIn(0, historyCount - 1)
        return scratch[index]
    }

    private fun pushHistory(db: Float) {
        history[historyCursor] = db
        historyCursor = (historyCursor + 1) % historyFrames
        if (historyCount < historyFrames) historyCount++
    }

    private fun toDb(rms: Float): Float {
        val safe = rms.coerceAtLeast(MIN_LINEAR)
        return 20f * log10(safe)
    }

    companion object {
        const val NAME = "energy"

        /** 信噪比阈值：低于 9dB 认为是环境噪声而不是人声。 */
        const val DEFAULT_SNR_THRESHOLD_DB: Float = 9f

        /** 绝对能量下限：低于这个 RMS 直接当静音，不参与信噪比判断。 */
        const val DEFAULT_MIN_RMS: Float = 0.002f

        private const val INITIAL_FLOOR_DB = -70f
        private const val FLOOR_PERCENTILE = 0.2f
        private const val MIN_LINEAR = 1e-7f
    }
}
