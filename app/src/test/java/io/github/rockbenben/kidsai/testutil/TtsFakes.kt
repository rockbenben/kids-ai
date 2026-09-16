package io.github.rockbenben.kidsai.testutil

import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.audio.AudioPlayer
import io.github.rockbenben.kidsai.tts.TtsProvider
import io.github.rockbenben.kidsai.tts.TtsProviderKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * 可编程的假 TTS Provider。
 *
 * @param chunks 会依次吐出的音频块
 * @param failWith 设置后 [synthesize] 会抛出它
 * @param kind 决定它会被哪种 [io.github.rockbenben.kidsai.tts.TtsEngineMode] 放行。
 *   默认 [TtsProviderKind.REMOTE] 是为了兼容既有用例 ——
 *   那些用例的语义就是「远端」。
 */
internal class FakeTtsProvider(
    override val name: String = "fake",
    private val chunks: List<ByteArray> = listOf(ByteArray(100) { 1 }),
    var failWith: Throwable? = null,
    override var isAvailable: Boolean = true,
    override val kind: TtsProviderKind = TtsProviderKind.REMOTE,
) : TtsProvider {

    val synthesizedTexts = mutableListOf<String>()
    val boundSessionIds = mutableListOf<String?>()

    /** 设置后 [synthesize] 在吐数据前先等这么久，用来验证「不阻塞调用方」。 */
    var delayBeforeFirstChunkMs: Long = 0

    /**
     * 块与块之间的间隔。
     *
     * 集成测试里把它调大一点，才能观察到 `Speaking` 这个中间状态 ——
     * 一次性吐完的话，播放会瞬间结束，StateFlow 会把 Speaking 合并掉。
     */
    var delayBetweenChunksMs: Long = 0

    override fun setSessionId(sessionId: String?) {
        boundSessionIds += sessionId
    }

    override fun synthesize(
        text: String,
        voiceId: String?,
        speechRate: Float,
    ): Flow<ByteArray> = flow {
        synthesizedTexts += text
        failWith?.let { throw it }
        if (delayBeforeFirstChunkMs > 0) {
            kotlinx.coroutines.delay(delayBeforeFirstChunkMs)
        }
        chunks.forEachIndexed { index, chunk ->
            if (index > 0 && delayBetweenChunksMs > 0) {
                kotlinx.coroutines.delay(delayBetweenChunksMs)
            }
            emit(chunk)
        }
    }
}

/**
 * 记录调用的假 AudioPlayer。
 */
internal class FakeAudioPlayer : AudioPlayer {

    val written = mutableListOf<ByteArray>()

    var startedFormat: AudioFormat? = null
        private set

    var stopCount: Int = 0
        private set

    var finishCount: Int = 0
        private set

    /**
     * 假装「已经播出去」多久。
     *
     * 打断时要把它报给服务端（`conversation.item.truncate` 的 `audio_end_ms`），
     * 而这个值与「写了多少字节」**不是一回事** —— 见 `AudioPlayer.playedDurationMs`
     * 的说明。测试里必须能独立设置它，否则「先读已播时长再停播」这个顺序
     * 错了也测不出来（`stop()` 之后它会是 0）。
     */
    var playedMs: Long = 0L

    override fun playedDurationMs(): Long = playedMs

    override val isPlaying: Boolean get() = startedFormat != null

    override suspend fun start(format: AudioFormat) {
        startedFormat = format
    }

    override suspend fun write(pcm: ByteArray) {
        written += pcm
    }

    override fun stop() {
        stopCount++
        startedFormat = null
    }

    override suspend fun finish() {
        finishCount++
        startedFormat = null
    }

    override fun release() {
        stop()
    }

    /** 已经写入的总字节数。 */
    val totalBytesWritten: Int get() = written.sumOf { it.size }
}
