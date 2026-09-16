package io.github.rockbenben.kidsai.asr

/**
 * ASR 配置。
 */
data class AsrConfig(

    /**
     * 单次上行音频块的字节上限。
     *
     * 引擎送进来的是 32ms 的 VAD 帧（1024 字节），远小于这个值；
     * 这里限制的是「一次 sendAudio 可能带上的 pre-roll」，
     * 避免出现一个几十 KB 的超大二进制帧。
     * 超过会被切成多块依次发送。
     */
    val maxChunkBytes: Int = 3_200,
) {

    init {
        require(maxChunkBytes > 0) { "maxChunkBytes must be positive" }
    }

    /** 把任意长度的音频切成不超过 [maxChunkBytes] 的块。 */
    fun split(audio: ByteArray): List<ByteArray> {
        if (audio.size <= maxChunkBytes) return listOf(audio)
        val chunks = ArrayList<ByteArray>(audio.size / maxChunkBytes + 1)
        var offset = 0
        while (offset < audio.size) {
            val end = minOf(offset + maxChunkBytes, audio.size)
            chunks += audio.copyOfRange(offset, end)
            offset = end
        }
        return chunks
    }
}
