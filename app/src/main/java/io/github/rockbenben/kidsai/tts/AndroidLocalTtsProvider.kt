package io.github.rockbenben.kidsai.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.audio.PcmResampler
import io.github.rockbenben.kidsai.audio.WavReader
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * 系统 Android TTS，作为 fallback（方案 §33 / §67）。
 *
 * 为什么不用 `TextToSpeech.speak()` 直接播：
 * 那样播放控制权就跑到了系统 TTS 里，孩子插话时没法统一 flush 缓冲，
 * 也就无法保证 300ms 内打断（方案 §63）。
 * 所以这里走 `synthesizeToFile()` 拿到音频，再交给 [io.github.rockbenben.kidsai.audio.AudioPlayer] 播放。
 *
 * 代价：本地合成必须**整段完成**才能拿到文件，首字延迟比流式远端差。
 * 但它只是 fallback —— 能用远端就用远端（方案 §67）。
 *
 * 三个必要的转换：
 * ```text
 * WAV 文件 → 裸 PCM     （WavReader）
 * 多声道   → 单声道      （WavReader.toMono16）
 * 22.05kHz → 16kHz      （PcmResampler）
 * ```
 */
class AndroidLocalTtsProvider(
    context: Context,
    private val format: AudioFormat = AudioFormat.PCM_16K_MONO,
    private val timeoutMs: Long = LOCAL_TIMEOUT_MS,
) : TtsProvider, AutoCloseable {

    private val appContext = context.applicationContext

    private val engineRef = AtomicReference<TextToSpeech?>(null)

    private val ready = CompletableDeferred<Boolean>()

    /**
     * 初始化结果。
     *
     * 单独用一个 @Volatile 布尔值而不是 `ready.getCompleted()`：
     * 后者是 `@ExperimentalCoroutinesApi`，为一个只读查询引入 opt-in 不划算。
     */
    @Volatile
    private var initialized = false

    init {
        try {
            // TextToSpeech 的初始化是异步的，用 CompletableDeferred 把它变成可等待的。
            val engine = TextToSpeech(appContext) { status ->
                val ok = status == TextToSpeech.SUCCESS
                if (!ok) Logger.w(TAG) { "系统 TTS 初始化返回 status=$status" }
                initialized = ok
                ready.complete(ok)
            }
            engineRef.set(engine)
        } catch (t: Throwable) {
            // 有些精简系统没有 TTS 引擎，这里必须兜住（方案 §100 要求 10）。
            Logger.w(TAG, t) { "系统 TTS 不可用" }
            initialized = false
            ready.complete(false)
        }
    }

    override val name: String = NAME

    override val kind: TtsProviderKind = TtsProviderKind.LOCAL

    override val isAvailable: Boolean get() = initialized

    override fun synthesize(
        text: String,
        voiceId: String?,
        speechRate: Float,
    ): Flow<ByteArray> = flow {
        val engine = engineRef.get() ?: throw EngineException(EngineError.TtsFailed)
        if (!ready.await()) throw EngineException(EngineError.TtsFailed)

        engine.setSpeechRate(speechRate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE))
        voiceId?.let { applyVoice(engine, it) }

        val file = File(appContext.cacheDir, "kids_ai_tts_${System.nanoTime()}.wav")
        try {
            emit(synthesizeToPcm(engine, text, file))
        } finally {
            // 方案 §55：合成产物用完就删，不在本地留下语音文件。
            if (!file.delete()) {
                Logger.d(TAG) { "临时合成文件未能删除：${file.name}" }
            }
        }
    }.flowOn(Dispatchers.IO)

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private suspend fun synthesizeToPcm(
        engine: TextToSpeech,
        text: String,
        file: File,
    ): ByteArray {
        val done = CompletableDeferred<Boolean>()

        // 旧版 onError(String) 已被标记为 deprecated，但部分系统版本仍会调用它，
        // 所以两个签名都要实现。这里抑制「覆盖了 deprecated 成员」的提示。
        @Suppress("OVERRIDE_DEPRECATION")
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                done.complete(true)
            }

            override fun onError(utteranceId: String?) {
                done.complete(false)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                Logger.w(TAG) { "系统 TTS 合成失败 errorCode=$errorCode" }
                done.complete(false)
            }
        })

        val started = engine.synthesizeToFile(text, null, file, UTTERANCE_ID)
        if (started != TextToSpeech.SUCCESS) {
            Logger.w(TAG) { "synthesizeToFile 返回 $started" }
            throw EngineException(EngineError.TtsFailed)
        }

        val finished = withTimeoutOrNull(timeoutMs) { done.await() } ?: false
        if (!finished || !file.exists()) {
            Logger.w(TAG) { "系统 TTS 合成超时或没有产出文件" }
            throw EngineException(EngineError.TtsFailed)
        }

        val wav = WavReader.read(file.readBytes())
        if (wav == null || wav.bitsPerSample != 16) {
            Logger.w(TAG) { "系统 TTS 产出的不是 16-bit WAV" }
            throw EngineException(EngineError.TtsFailed)
        }

        val mono = WavReader.toMono16(wav.pcm, wav.channels)
        return PcmResampler.resample(mono, wav.sampleRateHz, format.sampleRateHz)
    }

    private fun applyVoice(engine: TextToSpeech, voiceId: String) {
        try {
            engine.voices
                ?.firstOrNull { it.name == voiceId }
                ?.let { engine.voice = it }
        } catch (t: Throwable) {
            // 指定音色失败不影响说话，用默认音色即可。
            Logger.d(TAG) { "设置音色失败，使用默认音色：${t.message}" }
        }
    }

    /** 释放系统 TTS 引擎。由 [DefaultTtsEngine.release] 统一调用。 */
    override fun close() {
        try {
            engineRef.getAndSet(null)?.shutdown()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "关闭系统 TTS 失败" }
        }
    }

    companion object {
        const val NAME = "android-local"

        private const val TAG = "LocalTts"

        private const val UTTERANCE_ID = "kids_ai_tts"

        /** 本地合成是整段完成的，给得比流式宽一些。 */
        private const val LOCAL_TIMEOUT_MS = 5_000L

        private const val MIN_SPEECH_RATE = 0.1f
        private const val MAX_SPEECH_RATE = 2.0f
    }
}
