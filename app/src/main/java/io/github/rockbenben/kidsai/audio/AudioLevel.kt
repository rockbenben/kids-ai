package io.github.rockbenben.kidsai.audio

/**
 * 16-bit 小端 PCM 的电平计算。
 *
 * 这是**调试指标**，不是 VAD（方案 §14 明确要求 VAD 与「是否说完」严格区分）。
 * 它只回答「这一小段音频有多响」，供 Debug 面板显示与录音链路自检使用。
 *
 * 不依赖 Android API，可直接单元测试。
 */
object AudioLevel {

    /** 归一化 RMS，范围 0f ~ 1f。 */
    fun rms(pcm16le: ByteArray, offset: Int = 0, length: Int = pcm16le.size - offset): Float {
        val sampleCount = sampleCount(length)
        if (sampleCount == 0) return 0f
        var sumOfSquares = 0.0
        var index = offset
        val end = offset + sampleCount * BYTES_PER_SAMPLE
        while (index < end) {
            val sample = readSample(pcm16le, index)
            sumOfSquares += sample.toDouble() * sample.toDouble()
            index += BYTES_PER_SAMPLE
        }
        val meanSquare = sumOfSquares / sampleCount
        return (kotlin.math.sqrt(meanSquare) / Short.MAX_VALUE.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    /** 归一化峰值绝对值，范围 0f ~ 1f。 */
    fun peak(pcm16le: ByteArray, offset: Int = 0, length: Int = pcm16le.size - offset): Float {
        val sampleCount = sampleCount(length)
        if (sampleCount == 0) return 0f
        var maxAbs = 0
        var index = offset
        val end = offset + sampleCount * BYTES_PER_SAMPLE
        while (index < end) {
            val abs = kotlin.math.abs(readSample(pcm16le, index).toInt())
            if (abs > maxAbs) maxAbs = abs
            index += BYTES_PER_SAMPLE
        }
        return (maxAbs.toFloat() / Short.MAX_VALUE.toFloat()).coerceIn(0f, 1f)
    }

    /** 把 0f ~ 1f 的归一化电平映射成 0 ~ 100 的整数，便于 UI 显示。 */
    fun toPercent(level: Float): Int = (level.coerceIn(0f, 1f) * 100f).toInt()

    private fun sampleCount(length: Int): Int = if (length <= 0) 0 else length / BYTES_PER_SAMPLE

    private fun readSample(bytes: ByteArray, index: Int): Short {
        val low = bytes[index].toInt() and 0xFF
        val high = bytes[index + 1].toInt()
        return ((high shl 8) or low).toShort()
    }

    private const val BYTES_PER_SAMPLE = 2
}
