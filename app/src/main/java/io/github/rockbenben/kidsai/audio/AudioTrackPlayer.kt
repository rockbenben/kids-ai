package io.github.rockbenben.kidsai.audio

import android.media.AudioAttributes
import android.media.AudioTrack
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.Logger
import io.github.rockbenben.kidsai.util.Time
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.media.AudioFormat as AndroidAudioFormat

/**
 * 基于 [AudioTrack] 的播放实现，MODE_STREAM。
 *
 * 它只负责「把 PCM 播出来」，**不关心这段音频是谁合成的**（方案 §33 的解耦要求）——
 * 合成那一段在 `tts/` 里，两边互不知道对方的存在。
 *
 * ⚠️ 这段原来写着「Phase 1 只提供能力，不接入真实 TTS（方案 §95.14）」。
 * 那是当时的事实，而 TTS 早就接上了 —— **「将来才接」的注释会腐烂**：
 * 接上之后没有任何东西会提醒你回来改它，而读的人会以为这一层还是空的。
 */
class AudioTrackPlayer : AudioPlayer {

    private val mutex = Mutex()

    @Volatile
    private var track: AudioTrack? = null

    @Volatile
    private var bytesWritten: Long = 0L

    @Volatile
    private var currentFormat: AudioFormat = AudioFormat.PCM_16K_MONO

    override val isPlaying: Boolean get() = track != null

    override suspend fun start(format: AudioFormat) = mutex.withLock {
        stopInternal()
        currentFormat = format
        bytesWritten = 0L

        val minBufferBytes = AudioTrack.getMinBufferSize(
            format.sampleRateHz,
            AndroidAudioFormat.CHANNEL_OUT_MONO,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferBytes <= 0) {
            Logger.e(TAG) { "AudioTrack.getMinBufferSize returned $minBufferBytes" }
            throw EngineException(EngineError.TtsFailed)
        }

        val audioTrack = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AndroidAudioFormat.Builder()
                        .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(format.sampleRateHz)
                        .setChannelMask(AndroidAudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minBufferBytes * BUFFER_MULTIPLIER)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            throw EngineException(EngineError.TtsFailed, t)
        }

        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            audioTrack.release()
            throw EngineException(EngineError.TtsFailed)
        }

        audioTrack.play()
        track = audioTrack
    }

    override suspend fun write(pcm: ByteArray) {
        val audioTrack = track ?: throw EngineException(EngineError.TtsFailed)
        var offset = 0
        while (offset < pcm.size) {
            val written = audioTrack.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written < 0) {
                throw EngineException(EngineError.TtsFailed)
            }
            offset += written
        }
        bytesWritten += pcm.size
    }

    /**
     * 立即停止并清空。刻意保持同步、无锁等待，确保打断路径足够快。
     */
    override fun stop() {
        val audioTrack = track ?: return
        track = null
        val startedAt = Time.monotonicMs()
        try {
            audioTrack.pause()
            audioTrack.flush()
            audioTrack.stop()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "AudioTrack stop sequence failed" }
        }
        try {
            audioTrack.release()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "AudioTrack.release failed" }
        }
        Logger.d(TAG) { "playback stopped in ${Time.monotonicMs() - startedAt}ms" }
    }

    override suspend fun finish() {
        val audioTrack = track ?: return
        val framesWritten = (bytesWritten / currentFormat.bytesPerFrame).toInt()
        val deadline = Time.monotonicMs() + MAX_DRAIN_MS
        while (audioTrack.playbackHeadPosition < framesWritten && Time.monotonicMs() < deadline) {
            delay(DRAIN_POLL_MS)
        }
        stop()
    }

    /**
     * 已经播出去的毫秒数。
     *
     * 用 `AudioTrack.playbackHeadPosition`（**已播帧数**），不是 `bytesWritten`
     * —— 见接口上的说明：写入 ≠ 播出，拿写入量会多算。
     */
    override fun playedDurationMs(): Long {
        val audioTrack = track ?: return 0L
        val rate = currentFormat.sampleRateHz
        if (rate <= 0) return 0L
        return try {
            audioTrack.playbackHeadPosition.toLong() * 1_000L / rate
        } catch (t: Throwable) {
            // 播放器已经被释放时会抛（IllegalStateException）。
            // 这不是故障：打断的那一瞬间正好会撞上。
            Logger.d(TAG) { "读 playbackHeadPosition 失败，按 0 处理" }
            0L
        }
    }

    override fun release() {
        stopInternal()
    }

    private fun stopInternal() {
        val audioTrack = track ?: return
        track = null
        try {
            audioTrack.pause()
            audioTrack.flush()
            audioTrack.stop()
            audioTrack.release()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "AudioTrack release failed" }
        }
    }

    companion object {
        private const val TAG = "AudioPlayer"

        /** 播放缓冲留一点余量，降低 underrun 概率。 */
        private const val BUFFER_MULTIPLIER = 2

        /** finish() 最多等待多久，避免异常情况下卡死（方案 §84：不允许无限等待）。 */
        private const val MAX_DRAIN_MS = 10_000L

        private const val DRAIN_POLL_MS = 10L
    }
}
