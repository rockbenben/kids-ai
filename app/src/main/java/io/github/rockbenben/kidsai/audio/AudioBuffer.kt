package io.github.rockbenben.kidsai.audio

/**
 * 固定容量的环形字节缓冲。
 *
 * 用途（方案 §89）：**Pre-roll** —— 本地始终保留最近 300~500ms 音频，
 * VAD 判定「开始说话」时把这一段一起发给 ASR，避免把孩子开头的第一个字截掉。
 *
 * ⚠️ 这里原来还写着「**Post-roll**：孩子说完后继续采集 300~500ms，
 * 避免最后一个字被截断」。**那是错的，已经删掉** ——
 * 音频管道只在 `segmenter.isSpeaking` 为真时送帧，而 `SpeechEnded`
 * 之后它已经是 false，所以 post-roll 期间采到的音频**根本没有送进识别**；
 * 最后一个字的尾音其实早就被 VAD 的滞回窗口（`minSilenceMs`）收下了。
 * 详见 `ConversationConfig` 里 `postRollMs` 被删那一段。
 *
 * 设计要点：容量固定，永不扩容；写满后覆盖最旧数据。这样长时间运行也不会有内存增长。
 * 不依赖 Android API，可直接单元测试。
 */
class AudioBuffer(val capacityBytes: Int) {

    init {
        require(capacityBytes > 0) { "capacityBytes must be > 0, was $capacityBytes" }
    }

    private val data = ByteArray(capacityBytes)

    /** 下一次写入的位置。 */
    private var writeIndex = 0

    /** 当前有效字节数，最大不超过 [capacityBytes]。 */
    private var size = 0

    val capacity: Int get() = capacityBytes

    val sizeBytes: Int get() = size

    val isEmpty: Boolean get() = size == 0

    /**
     * 写入一段字节。超出容量的部分会覆盖最旧的数据。
     */
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0) { "offset must be >= 0, was $offset" }
        require(length >= 0) { "length must be >= 0, was $length" }
        require(offset + length <= bytes.size) {
            "offset($offset) + length($length) exceeds source size(${bytes.size})"
        }
        if (length == 0) return

        if (length >= capacityBytes) {
            // 单次写入就超过容量：只保留最后 capacityBytes 个字节。
            val start = offset + length - capacityBytes
            System.arraycopy(bytes, start, data, 0, capacityBytes)
            writeIndex = 0
            size = capacityBytes
            return
        }

        val firstChunk = minOf(length, capacityBytes - writeIndex)
        System.arraycopy(bytes, offset, data, writeIndex, firstChunk)
        val remaining = length - firstChunk
        if (remaining > 0) {
            System.arraycopy(bytes, offset + firstChunk, data, 0, remaining)
        }
        writeIndex = (writeIndex + length) % capacityBytes
        size = minOf(capacityBytes, size + length)
    }

    /** 按「从旧到新」的顺序返回当前全部内容，不清空缓冲。 */
    fun snapshot(): ByteArray {
        if (size == 0) return ByteArray(0)
        val out = ByteArray(size)
        val start = (writeIndex - size + capacityBytes) % capacityBytes
        val firstChunk = minOf(size, capacityBytes - start)
        System.arraycopy(data, start, out, 0, firstChunk)
        val remaining = size - firstChunk
        if (remaining > 0) {
            System.arraycopy(data, 0, out, firstChunk, remaining)
        }
        return out
    }

    /** 返回当前全部内容并清空缓冲。 */
    fun drain(): ByteArray {
        val out = snapshot()
        clear()
        return out
    }

    fun clear() {
        writeIndex = 0
        size = 0
    }

    companion object {
        /** 按音频格式与目标时长构造缓冲（例如 500ms 的 pre-roll）。 */
        fun forDuration(format: AudioFormat, durationMs: Long): AudioBuffer =
            AudioBuffer(format.bytesForDuration(durationMs))
    }
}
