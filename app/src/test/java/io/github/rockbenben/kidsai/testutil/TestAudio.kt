package io.github.rockbenben.kidsai.testutil

import java.io.File

/**
 * 测试用音频工具：读取 16-bit PCM 的 WAV，并定位资源文件。
 */
object TestAudio {

    data class Wav(val pcm: ByteArray, val sampleRateHz: Int, val channels: Int)

    /**
     * 在若干候选相对路径中找出第一个存在的文件。
     *
     * Gradle 单元测试的工作目录通常是模块目录（`app/`），但不同 IDE / 运行方式
     * 下可能是仓库根目录，所以两种都试一下，找不到就给出明确报错。
     */
    fun resolve(vararg relativePaths: String): File {
        val candidates = relativePaths.map { File(it) }
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError(
                "找不到测试资源，尝试过：" + candidates.joinToString { it.absolutePath },
            )
    }

    /** 读取 16-bit PCM WAV。只支持本项目用到的格式（单/多声道、16bit）。 */
    fun readPcm16Wav(file: File): Wav {
        val bytes = file.readBytes()
        require(bytes.size > 44) { "文件太小，不是合法 WAV: ${file.path}" }
        require(ascii(bytes, 0, 4) == "RIFF") { "缺少 RIFF 头: ${file.path}" }
        require(ascii(bytes, 8, 4) == "WAVE") { "缺少 WAVE 头: ${file.path}" }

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
                    channels = shortLe(bytes, body + 2)
                    sampleRate = intLe(bytes, body + 4)
                    bitsPerSample = shortLe(bytes, body + 14)
                }

                "data" -> {
                    dataOffset = body
                    dataSize = size
                }
            }

            if (size < 0) break
            // chunk 之间按偶数字节对齐
            cursor = body + size + (size and 1)
        }

        require(dataOffset >= 0) { "WAV 里没有 data chunk: ${file.path}" }
        require(channels == 1) { "只支持单声道，实际 $channels: ${file.path}" }
        require(bitsPerSample == 16) { "只支持 16bit，实际 $bitsPerSample: ${file.path}" }

        val end = (dataOffset + dataSize).coerceAtMost(bytes.size)
        return Wav(
            pcm = bytes.copyOfRange(dataOffset, end),
            sampleRateHz = sampleRate,
            channels = channels,
        )
    }

    /** 按固定字节长度把 PCM 切成帧，不足一帧的尾巴丢弃。 */
    fun slice(pcm: ByteArray, frameBytes: Int): List<ByteArray> {
        val count = pcm.size / frameBytes
        return (0 until count).map { pcm.copyOfRange(it * frameBytes, (it + 1) * frameBytes) }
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
}
