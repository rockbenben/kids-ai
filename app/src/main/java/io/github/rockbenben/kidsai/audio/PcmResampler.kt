package io.github.rockbenben.kidsai.audio

/**
 * 16-bit 单声道 PCM 的线性插值重采样。
 *
 * 为什么需要它：Android 系统 TTS 的 `synthesizeToFile` 通常输出 22.05kHz，
 * 而本项目的播放链路固定按 16kHz 配置。如果不重采样，声音会变调（快放）。
 *
 * 纯 Kotlin，不依赖 Android，可直接单元测试。
 *
 * 说明：线性插值对语音够用，而且延迟为零、无额外依赖。
 * 真要追求音质，应该在 Backend 侧就用目标采样率合成，而不是在客户端重采样。
 */
object PcmResampler {

    /**
     * @param pcm16Mono 16-bit 小端单声道 PCM
     * @return 重采样后的 PCM。采样率相同或输入为空时原样返回。
     */
    fun resample(pcm16Mono: ByteArray, fromRateHz: Int, toRateHz: Int): ByteArray {
        if (fromRateHz <= 0 || toRateHz <= 0) return pcm16Mono
        if (fromRateHz == toRateHz) return pcm16Mono

        val inSamples = pcm16Mono.size / BYTES_PER_SAMPLE
        if (inSamples <= 1) return pcm16Mono

        val ratio = fromRateHz.toDouble() / toRateHz.toDouble()
        val outSamples = (inSamples / ratio).toInt()
        if (outSamples <= 0) return ByteArray(0)

        val out = ByteArray(outSamples * BYTES_PER_SAMPLE)

        for (index in 0 until outSamples) {
            val sourcePos = index * ratio
            val lower = sourcePos.toInt().coerceIn(0, inSamples - 1)
            val upper = (lower + 1).coerceAtMost(inSamples - 1)
            val fraction = sourcePos - lower

            val lowerSample = readSample(pcm16Mono, lower)
            val upperSample = readSample(pcm16Mono, upper)
            val interpolated = lowerSample + (upperSample - lowerSample) * fraction

            writeSample(out, index, interpolated.toInt().coerceIn(MIN_SAMPLE, MAX_SAMPLE))
        }

        return out
    }

    private fun readSample(pcm: ByteArray, index: Int): Int {
        val offset = index * BYTES_PER_SAMPLE
        val low = pcm[offset].toInt() and 0xFF
        val high = pcm[offset + 1].toInt()
        return ((high shl 8) or low).toShort().toInt()
    }

    private fun writeSample(pcm: ByteArray, index: Int, value: Int) {
        val offset = index * BYTES_PER_SAMPLE
        pcm[offset] = (value and 0xFF).toByte()
        pcm[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private const val BYTES_PER_SAMPLE = 2
    private const val MIN_SAMPLE = -32_768
    private const val MAX_SAMPLE = 32_767
}
