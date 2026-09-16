package io.github.rockbenben.kidsai.audio

/**
 * 采样位深。第一版只支持 16-bit（方案 §12）。
 *
 * 本文件刻意不依赖任何 Android API，因此可以直接在 JVM 单元测试里验证。
 */
enum class PcmEncoding(val bitDepth: Int) {
    PCM_16BIT(16),
}

/**
 * 全局统一的音频格式（方案 §12）。
 *
 * ```text
 * PCM / 16-bit / mono / 16 kHz
 * ```
 *
 * 所有 ASR Provider 都尽量接受这一种格式，避免在不同服务之间反复重采样。
 */
data class AudioFormat(
    val sampleRateHz: Int = SAMPLE_RATE_16K,
    val channelCount: Int = CHANNELS_MONO,
    val encoding: PcmEncoding = PcmEncoding.PCM_16BIT,
) {

    /** 单个采样点占用的字节数。 */
    val bytesPerSample: Int get() = encoding.bitDepth / 8

    /** 一个采样帧（所有声道）占用的字节数。 */
    val bytesPerFrame: Int get() = bytesPerSample * channelCount

    /** 每秒字节数，用于预估 buffer 容量与带宽。 */
    val bytesPerSecond: Int get() = bytesPerFrame * sampleRateHz

    /** 指定时长对应的字节数（向下取整到帧边界）。 */
    fun bytesForDuration(durationMs: Long): Int {
        require(durationMs >= 0) { "durationMs must be >= 0, was $durationMs" }
        val frames = sampleRateHz.toLong() * durationMs / 1_000L
        return (frames * bytesPerFrame).toInt()
    }

    /**
     * 指定字节数对应的时长（毫秒，向下取整）。
     *
     * ## 这是「这段 PCM 有多久」的**唯一**算法
     *
     * 它曾经有三份表述，而且分居三个类：
     * ```text
     * AudioFormat.durationMsFor          ← 在这里（但只有测试在用）
     * WavWriter.durationMsOf(pcm, fmt)   ← 转写那边在用（一个「写 WAV」的类里放时长换算）
     * 内联 bytes * 1000 / format.bytesPerSecond  ← 转写的中途识别里
     * ```
     * 三份算法在整帧输入上结果完全一致，所以**没有任何测试会红** ——
     * 它们只会在将来某一次改动里悄悄分叉。现在只留这一个。
     *
     * 为什么放在 [AudioFormat] 而不是某个「工具类」：采样率与帧宽是它的字段，
     * 这个换算就是它自己的事。
     */
    fun durationMsFor(byteCount: Int): Long {
        require(byteCount >= 0) { "byteCount must be >= 0, was $byteCount" }
        val frames = byteCount / bytesPerFrame
        return frames.toLong() * 1_000L / sampleRateHz
    }

    /** 指定字节数包含的采样帧数。 */
    fun frameCountFor(byteCount: Int): Int {
        require(byteCount >= 0) { "byteCount must be >= 0, was $byteCount" }
        return byteCount / bytesPerFrame
    }

    /** 把任意字节数对齐到完整的采样帧。 */
    fun alignToFrame(byteCount: Int): Int = frameCountFor(byteCount) * bytesPerFrame

    companion object {
        const val SAMPLE_RATE_16K: Int = 16_000
        const val CHANNELS_MONO: Int = 1

        /** 第一版唯一的正式格式。 */
        val PCM_16K_MONO: AudioFormat = AudioFormat()
    }
}
