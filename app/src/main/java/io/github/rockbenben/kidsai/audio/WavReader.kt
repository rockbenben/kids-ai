package io.github.rockbenben.kidsai.audio

/**
 * 极简 WAV 读取：把 WAV 字节解析成裸 PCM。
 *
 * 为什么需要它：Android 系统 TTS 的 `synthesizeToFile` 产出的是 WAV 文件，
 * 而播放链路（[AudioPlayer]）只认裸 PCM。中间需要一个转换。
 *
 * 纯 Kotlin，不依赖 Android，可直接单元测试。
 *
 * 只支持本项目会用到的形态：16-bit PCM、单声道或多声道。
 */
object WavReader {

    /** 解析结果。 */
    data class Result(
        val pcm: ByteArray,
        val sampleRateHz: Int,
        val channels: Int,
        val bitsPerSample: Int,
    ) {
        /** 采样点是否有可能是本项目期望的 16-bit 单声道。 */
        val isPcm16Mono: Boolean get() = bitsPerSample == 16 && channels == 1
    }

    /**
     * @return 解析失败（不是合法 WAV、没有 data 块）时返回 `null`。
     */
    fun read(bytes: ByteArray): Result? {
        if (bytes.size < MIN_HEADER_BYTES) return null
        if (ascii(bytes, 0, 4) != "RIFF" || ascii(bytes, 8, 4) != "WAVE") return null

        var cursor = 12
        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var dataOffset = -1
        var dataSize = 0

        while (cursor + 8 <= bytes.size) {
            val id = ascii(bytes, cursor, 4)
            val size = intLe(bytes, cursor + 4)
            val body = cursor + 8

            when (id) {
                "fmt " -> {
                    if (body + 16 > bytes.size) return null
                    channels = shortLe(bytes, body + 2)
                    sampleRate = intLe(bytes, body + 4)
                    bitsPerSample = shortLe(bytes, body + 14)
                }

                "data" -> {
                    dataOffset = body
                    dataSize = size
                }
            }

            if (size < 0) return null
            // chunk 之间按偶数字节对齐
            cursor = body + size + (size and 1)
        }

        if (dataOffset < 0 || dataOffset > bytes.size) return null
        if (channels <= 0 || sampleRate <= 0 || bitsPerSample <= 0) return null

        val end = (dataOffset + dataSize).coerceAtMost(bytes.size)
        return Result(
            pcm = bytes.copyOfRange(dataOffset, end),
            sampleRateHz = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
        )
    }

    /**
     * 把多声道 16-bit PCM 降为单声道（简单平均）。
     *
     * 系统 TTS 在某些机型上会输出立体声，而播放链路只吃单声道。
     * 已经是单声道时原样返回，不做多余拷贝。
     */
    fun toMono16(pcm: ByteArray, channels: Int): ByteArray {
        if (channels <= 1) return pcm
        val frames = pcm.size / (BYTES_PER_SAMPLE * channels)
        if (frames <= 0) return ByteArray(0)

        val out = ByteArray(frames * BYTES_PER_SAMPLE)
        for (frame in 0 until frames) {
            var sum = 0
            for (channel in 0 until channels) {
                val offset = (frame * channels + channel) * BYTES_PER_SAMPLE
                val low = pcm[offset].toInt() and 0xFF
                val high = pcm[offset + 1].toInt()
                sum += ((high shl 8) or low).toShort().toInt()
            }
            val averaged = (sum / channels).coerceIn(MIN_SAMPLE, MAX_SAMPLE)
            val outOffset = frame * BYTES_PER_SAMPLE
            out[outOffset] = (averaged and 0xFF).toByte()
            out[outOffset + 1] = ((averaged shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.US_ASCII)

    private fun intLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun shortLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    /** 一个最小的 WAV 头（44 字节）就是这么多。 */
    private const val MIN_HEADER_BYTES = 44

    private const val BYTES_PER_SAMPLE = 2
    private const val MIN_SAMPLE = -32_768
    private const val MAX_SAMPLE = 32_767
}
