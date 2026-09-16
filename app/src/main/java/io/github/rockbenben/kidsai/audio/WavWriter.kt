package io.github.rockbenben.kidsai.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 把裸 PCM 包成 WAV。
 *
 * ## 为什么需要它
 *
 * 客户端采集与上行的是**裸 PCM**（方案 §40，不做 Base64、不加头），
 * 而云端转写接口要的是「一个音频文件」。所以直连 ASR 时必须在本地加一层
 * WAV 头 —— 那是 44 个字节，但**写错的表现极具误导性**：
 *
 * ```text
 * 采样率写错 → 接口返回 200，但识别出一段毫不相干的文字
 * 声道数写错 → 声音变成快放/慢放，识别结果基本是乱码
 * 长度字段写错 → 有的服务直接 400，有的截断到第一个块
 * ```
 *
 * 这些都不是「报错」，而是「结果不对」，从日志里完全看不出原因。
 * 所以这个类是**纯函数**，可以直接在 JVM 单元测试里逐字段核对。
 *
 * ## 与 [WavReader] 的关系
 *
 * 一读一写，字段定义必须一致 —— 测试里用「写出来再读回去」来钉住这一点。
 */
object WavWriter {

    /** 标准 PCM WAV 头长度。 */
    const val HEADER_BYTES = 44

    /**
     * 加头。
     *
     * @param pcm 裸 PCM，按 [format] 排布
     * @return 完整的 WAV 字节
     */
    fun wrap(pcm: ByteArray, format: AudioFormat): ByteArray {
        require(pcm.isNotEmpty()) { "不该为空的音频加头 —— 空音频送去转写只会换来一句幻觉" }

        val channels = format.channelCount
        val bitsPerSample = format.encoding.bitDepth
        val blockAlign = channels * bitsPerSample / 8
        val byteRate = format.sampleRateHz * blockAlign

        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)

        // RIFF 块
        header.put(ASCII("RIFF"))
        // 整个文件长度 - 前 8 字节（"RIFF" + 这个长度字段本身）
        header.putInt(HEADER_BYTES - 8 + pcm.size)
        header.put(ASCII("WAVE"))

        // fmt 子块
        header.put(ASCII("fmt "))
        header.putInt(16) // PCM 的 fmt 块固定 16 字节
        header.putShort(1) // 格式码 1 = 无压缩 PCM
        header.putShort(channels.toShort())
        header.putInt(format.sampleRateHz)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())

        // data 子块
        header.put(ASCII("data"))
        header.putInt(pcm.size)

        return header.array() + pcm
    }

    /**
     * 这段 PCM 里有没有值得送去转写的能量。
     *
     * **必须**在本地筛一道：转写模型对静音输入经常「编」出内容
     * （典型的是「谢谢观看」「请订阅」这类训练数据里的高频尾巴），
     * 而孩子那边会看到一句莫名其妙的回复。
     *
     * 判据是均方根，与后端的 `hasSpeechEnergy` 保持同一个口径。
     */
    fun hasSpeechEnergy(pcm: ByteArray, threshold: Double = 0.008): Boolean {
        if (pcm.size < 2) return false
        val samples = pcm.size / 2
        var sum = 0.0
        for (i in 0 until samples) {
            val low = pcm[i * 2].toInt() and 0xFF
            val high = pcm[i * 2 + 1].toInt()
            val value = ((high shl 8) or low).toShort() / 32768.0
            sum += value * value
        }
        return kotlin.math.sqrt(sum / samples) >= threshold
    }

    private fun ASCII(s: String) = s.toByteArray(Charsets.US_ASCII)
}
