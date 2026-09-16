package io.github.rockbenben.kidsai.audio

/**
 * 把任意长度的 PCM 流切成固定长度的帧。
 *
 * 为什么需要它：
 * `AudioRecord` 按 20ms（640 字节 / 320 采样）出块，而 Silero VAD 在 16kHz 下
 * **必须**一次拿到 512 个采样（1024 字节 / 32ms）。两者不对齐，
 * 所以中间需要一层切帧器，把不足一帧的尾巴留到下一次。
 *
 * 纯 Kotlin，不依赖 Android，可直接单元测试。
 */
class PcmFrameSlicer(val frameBytes: Int) {

    init {
        require(frameBytes > 0) { "frameBytes must be positive, was $frameBytes" }
    }

    private val pending = ByteArray(frameBytes)
    private var pendingSize = 0

    /** 当前残留的字节数（不足一帧的部分）。 */
    val bufferedBytes: Int get() = pendingSize

    /**
     * 送入一块 PCM。
     *
     * @return 这次凑齐的完整帧，可能为空（说明还没凑够一帧），也可能是多帧。
     */
    fun accept(
        chunk: ByteArray,
        offset: Int = 0,
        length: Int = chunk.size - offset,
    ): List<ByteArray> {
        require(offset >= 0 && length >= 0 && offset + length <= chunk.size) {
            "illegal range offset=$offset length=$length size=${chunk.size}"
        }
        if (length == 0) return emptyList()

        val frames = ArrayList<ByteArray>(1 + length / frameBytes)
        var cursor = offset
        var remaining = length

        // 1. 先补满上一次残留的半个帧
        if (pendingSize > 0) {
            val take = minOf(frameBytes - pendingSize, remaining)
            System.arraycopy(chunk, cursor, pending, pendingSize, take)
            pendingSize += take
            cursor += take
            remaining -= take
            if (pendingSize == frameBytes) {
                frames += pending.copyOf()
                pendingSize = 0
            }
        }

        // 2. 剩下部分直接整帧切走
        while (remaining >= frameBytes) {
            frames += chunk.copyOfRange(cursor, cursor + frameBytes)
            cursor += frameBytes
            remaining -= frameBytes
        }

        // 3. 尾巴留下来等下一次
        if (remaining > 0) {
            System.arraycopy(chunk, cursor, pending, 0, remaining)
            pendingSize = remaining
        }

        return frames
    }

    /** 丢弃残留数据（一次会话结束时调用）。 */
    fun reset() {
        pendingSize = 0
    }
}
