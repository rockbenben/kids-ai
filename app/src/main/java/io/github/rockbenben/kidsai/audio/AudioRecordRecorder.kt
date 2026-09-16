package io.github.rockbenben.kidsai.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.media.AudioFormat as AndroidAudioFormat

/**
 * 基于 [AudioRecord] 的采集实现（方案 §11）。
 *
 * 为什么不用 `SpeechRecognizer`：
 * 官方明确说明它的实现可能把音频流式传到远程服务器，且不适合连续识别
 * （持续使用会明显消耗电量与带宽）。所以核心链路必须是
 * `AudioRecord → PCM → VAD → ASR`。
 *
 * 本类刻意不引入任何 echo / VAD 判断逻辑，只做三件事：
 * 1. 打开麦克风；
 * 2. 按 20ms 切块；
 * 3. 通过 Flow 推出去，顺带更新一个调试用电平值。
 */
class AudioRecordRecorder(
    private val context: Context,
    override val format: AudioFormat = AudioFormat.PCM_16K_MONO,
    /**
     * ⚠️ 它是 `override`（接口上的 [AudioRecorder.chunkDurationMs]），
     * 不是私有的内部参数 —— 见那个属性的说明：界面上「约 M 毫秒」那个换算
     * 必须来自**这个**值，否则用户看到的是假的。
     */
    override val chunkDurationMs: Int = DEFAULT_CHUNK_MS,
) : AudioRecorder {

    /**
     * 硬件实际给出的采样率；还没开始采集时是 0。
     *
     * 见 [AudioRecorder.actualSampleRateHz] 的说明 —— 少数设备会忽略我们请求的
     * 16kHz 而给别的值，且不报错。不说出来的话，症状（一个字都没有）
     * 会和「模型没装好」混在一起，排查会往完全错误的方向走。
     */
    @Volatile
    override var actualSampleRateHz: Int = 0
        private set

    /** 见 [AudioRecorder.audioSourceName]。空串 = 还没开始采集。 */
    @Volatile
    override var audioSourceName: String = ""
        private set

    /**
     * [createAudioRecord] 实际选中的音源常量。
     *
     * 单独存一份是为了让 [audioSourceName] 报的是**真正用上的那个** ——
     * 从 `AudioRecord` 上读不到它（`getAudioSource()` 在 API 24 才有，
     * 而且不是所有实现都如实返回）。
     */
    @Volatile
    private var chosenSource: Int = 0

    /**
     * 见 [AudioRecorder.echoCancellationActive]。
     *
     * ⚠️ 它记的是「真的挂上了」，不是「我们请求了」—— 两者在这台设备上
     * 完全可能不一样，而用户看到的症状是一样的。
     */
    @Volatile
    override var echoCancellationActive: Boolean = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    /** 音频块的广播 + 丢弃计数。见 [AudioChunkBus] —— 那里的计数曾经永远是 0。 */
    private val audioBus = AudioChunkBus(BUFFER_CHUNKS)

    private val _inputLevel = MutableStateFlow(0f)

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var echoCanceler: AcousticEchoCanceler? = null

    @Volatile
    private var noiseSuppressor: NoiseSuppressor? = null

    private var readJob: Job? = null

    override val inputLevel: StateFlow<Float> = _inputLevel.asStateFlow()

    /** 因下游处理不过来而被丢弃的音频块数量。会话开始时清零。 */
    override val droppedChunks: StateFlow<Long> = audioBus.dropCount

    override fun resetDropCount() = audioBus.resetDropCount()

    /** 单个音频块的字节数。 */
    val chunkBytes: Int = format.bytesForDuration(chunkDurationMs.toLong())

    /** 读循环是否还活着。见 [AudioRecorder.isRecording] 的说明 —— 不能看 audioRecord 是否为 null。 */
    @Volatile
    private var readLoopRunning = false

    override val isRecording: Boolean get() = readLoopRunning

    private val _failureReason = MutableStateFlow<String?>(null)

    override val failureReason: StateFlow<String?> = _failureReason.asStateFlow()

    /** 是不是我们自己叫停的。用来区分「正常停止」与「意外中断」。 */
    @Volatile
    private var stopping = false

    override fun audioFlow(): Flow<ByteArray> = audioBus.asFlow()

    override suspend fun start() {
        mutex.withLock {
            // ⚠️ 判据是「**读循环还活着**」，不是「`audioRecord` 非空」。
            //
            // 麦克风被别的应用抢走（来电、语音助手）时，读循环会**意外结束**，
            // 而 `audioRecord` 一直是非空的 —— 只看它的后果是：
            // ```text
            // 麦克风故障 → 横幅说「重新开始对话即可」
            // 用户真的重新开始 → 这里直接 return，什么都没做
            // → 状态显示 Listening，而麦克风早就没了（比不显示更糟）
            // ```
            // 所以：还在录就幂等返回；**已经死了就先收干净再重开**。
            if (audioRecord != null && readLoopRunning) return

            if (audioRecord != null) {
                Logger.w(TAG) { "上一次采集的读循环已经结束，重新开一次" }
                releaseRecordLocked()
            }

            ensureRecordPermission()

            val record = createAudioRecord()
            try {
                record.startRecording()
            } catch (t: Throwable) {
                record.release()
                throw EngineException(EngineError.AudioUnavailable, t)
            }

            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                record.release()
                throw EngineException(EngineError.AudioUnavailable)
            }

            audioRecord = record
            actualSampleRateHz = record.sampleRate
            audioSourceName = describeSource(chosenSource)
            echoCancellationActive = attachAudioEffects(record.audioSessionId)

            // 开始新一轮采集：清掉上一轮的故障，并把「正在采集」置真。
            stopping = false
            _failureReason.value = null
            readLoopRunning = true
            readJob = scope.launch { readLoop(record) }

            // ⚠️ 日志里报的是**实际**采样率，不是我们请求的那个。
            //
            // 原来这里打的是 `format.sampleRateHz`（请求值）—— 而设备忽略请求时
            // 它照样打 16000，于是日志看起来一切正常。这种「日志说谎」比没有日志更坏。
            //
            // 现在这种情况**不再是一条降级**：读循环会把音频重采样成声明的采样率
            // （见 `resampleToFormat`），所以功能是正常的。但日志要如实记下来 ——
            // 排查「这台设备上识别质量为什么差一点」时，它是唯一的线索。
            if (actualSampleRateHz != format.sampleRateHz) {
                Logger.w(TAG) {
                    "设备给的采样率与请求不符：请求 ${format.sampleRateHz}Hz，" +
                        "实际 ${actualSampleRateHz}Hz —— 已按实际采样率读取并**重采样**成 " +
                        "${format.sampleRateHz}Hz 再往下送（线性插值，不是抗混叠滤波，" +
                        "高频会有一点折返；但比格式对不上好得多）"
                }
            } else {
                Logger.i(TAG) {
                    "AudioRecord started sampleRate=$actualSampleRateHz " +
                        "chunkMs=$chunkDurationMs chunkBytes=$chunkBytes"
                }
            }
        }
    }

    override suspend fun stop() {
        // ⚠️ 必须在 `record.stop()` **之前**标记 —— 那之后阻塞中的 read 会立刻返回，
        // 而它完全可能返回错误码。不标记的话每次正常停止都会被当成「麦克风坏了」。
        stopping = true

        val record = mutex.withLock { audioRecord.also { audioRecord = null } }

        // 先 stop()，让阻塞中的 read() 立即返回，再取消读协程，避免线程卡住。
        try {
            record?.stop()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "AudioRecord.stop() failed" }
        }

        // ⚠️ 标志在这里**同步**置 false，不等读循环自己退出。
        //
        // `record.stop()` 是同步的 —— 这一行执行完，麦克风确实已经不录了。
        // 而读循环是**协作式取消**：它要等下一次循环条件判断才发现自己被取消，
        // 那可能晚几毫秒。让 `isRecording` 多真几毫秒，就是在说
        // 「还在录」而其实已经停了 —— 与本项目那条「标志必须描述真实状态」相悖。
        readLoopRunning = false

        readJob?.cancel()
        readJob = null

        releaseAudioEffects()

        try {
            record?.release()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "AudioRecord.release() failed" }
        }

        _inputLevel.value = 0f
        Logger.i(TAG) { "AudioRecord stopped" }
    }

    override fun release() {
        scope.cancel()
        releaseAudioEffects()
        try {
            audioRecord?.release()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "AudioRecord.release() failed during release()" }
        }
        audioRecord = null
        _inputLevel.value = 0f
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private fun ensureRecordPermission() {
        val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            throw EngineException(EngineError.MicrophonePermissionDenied)
        }
    }

    /**
     * 打开 AudioRecord。
     *
     * 权限在 [ensureRecordPermission] 里已经检查过，不满足时会抛
     * [EngineError.MicrophonePermissionDenied]。
     * 这里显式抑制 lint 的 MissingPermission，是因为 lint 无法跨方法追踪这条检查路径。
     */
    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord {
        val minBufferBytes = AudioRecord.getMinBufferSize(
            format.sampleRateHz,
            AndroidAudioFormat.CHANNEL_IN_MONO,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferBytes <= 0) {
            Logger.e(TAG) { "getMinBufferSize returned $minBufferBytes" }
            throw EngineException(EngineError.AudioUnavailable)
        }

        // 至少留出若干块的余量，避免轻微调度抖动就丢帧。
        val bufferSizeBytes = maxOf(minBufferBytes, chunkBytes * BUFFER_CHUNKS)

        var lastFailure: Throwable? = null
        for (source in PREFERRED_AUDIO_SOURCES) {
            try {
                val record = AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AndroidAudioFormat.Builder()
                            .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(format.sampleRateHz)
                            .setChannelMask(AndroidAudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferSizeBytes)
                    .build()

                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    chosenSource = source
                    return record
                }
                record.release()
                Logger.w(TAG) { "AudioRecord not initialized for source=$source" }
            } catch (t: Throwable) {
                lastFailure = t
                Logger.w(TAG, t) { "AudioRecord init failed for source=$source" }
            }
        }

        throw EngineException(EngineError.AudioUnavailable, lastFailure)
    }

    private suspend fun readLoop(record: AudioRecord) {
        // 少数设备会忽略我们请求的采样率。那种情况下：
        //   读的时候按**实际**采样率读够同样时长 → 再重采样成声明的采样率。
        // 这样下游（VAD / ASR / WAV 头）看到的永远是它以为的那个格式。
        // 采样率一致时 `deviceBytesForChunk` 原样返回，这条路上零开销。
        val deviceChunkBytes = deviceBytesForChunk(
            chunkBytes = chunkBytes,
            actualRateHz = record.sampleRate,
            declaredRateHz = format.sampleRateHz,
        )
        val buffer = ByteArray(maxOf(chunkBytes, deviceChunkBytes))

        while (currentCoroutineContext().isActive) {
            val read = try {
                record.read(buffer, 0, deviceChunkBytes)
            } catch (t: Throwable) {
                Logger.w(TAG, t) { "AudioRecord.read() threw, ending read loop" }
                // ⚠️ 只有**不是我们叫停**的时候才算意外。
                //
                // `stop()` 会先 `record.stop()` 让阻塞中的 read 立刻返回，
                // 那之后 read 完全可能返回错误码 —— 把它当成「麦克风坏了」
                // 会让每次正常停止都报一次故障。
                if (!stopping) {
                    _failureReason.value = "读取音频时出错（${t::class.simpleName}: ${t.message}）"
                }
                break
            }

            if (read > 0) {
                // 必须复制：buffer 会被下一次 read 覆盖。
                val raw = if (read == deviceChunkBytes) buffer.copyOf() else buffer.copyOf(read)
                // 统一到声明的采样率 —— 见 resampleToFormat 的说明。
                val chunk = resampleToFormat(raw, record.sampleRate, format)
                _inputLevel.value = AudioLevel.rms(chunk)
                // 送不进去就算一次丢弃 —— 计数在 bus 里做，它用的策略保证这一步真的会发生。
                audioBus.offer(chunk)
            } else if (read < 0) {
                Logger.w(TAG) { "AudioRecord.read() returned error=$read, ending read loop" }
                if (!stopping) {
                    _failureReason.value = "读取音频返回错误码 $read"
                }
                break
            }
            // read == 0 表示本次没有数据，继续下一轮。
        }

        // 循环无论怎么结束，都要如实反映「不再采集了」。
        readLoopRunning = false
        _inputLevel.value = 0f

        // ⚠️ 读循环**意外**结束时，必须把 AudioRecord 放掉。
        //
        // 不放的后果有两个，都是真机上很难查的那种：
        // ```text
        // ① 麦克风一直被占着 —— 系统状态栏的麦克风指示灯不灭，
        //    别的应用也可能拿不到（而本项目的红线之一就是
        //    「不在后台偷偷占着麦克风」）
        // ② `start()` 里的守卫（上面那条）看到的还是「非空」，
        //    于是「重新开始对话」什么都没做 —— 而横幅上写的正是这句话
        // ```
        // 正常停止不会走到这里：`stop()` 自己会 release，
        // 而 `stopping` 标志把「我们叫停的」和「真的坏了」分开。
        if (!stopping) {
            releaseRecordLocked()
        }
    }

    /**
     * 放掉 `AudioRecord` 与音频效果，并把字段清干净。
     *
     * 调用方必须已经持有 [mutex]（名字里的 `Locked` 就是这个意思）。
     *
     * 刻意**不复用** [stop]：`stop()` 会 `readJob.cancel()`，
     * 而这里是从**读协程自己内部**调的 —— 取消自己会让后面的清理跑不完。
     */
    private fun releaseRecordLocked() {
        val record = audioRecord ?: return
        audioRecord = null
        readJob = null

        releaseAudioEffects()

        try {
            record.stop()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "AudioRecord.stop() failed（故障收尾）" }
        }
        try {
            record.release()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "AudioRecord.release() failed（故障收尾）" }
        }
        Logger.i(TAG) { "麦克风资源已释放（读循环结束）" }
    }

    /**
     * 挂上系统级回声消除与降噪（方案 §36）。
     *
     * 这些效果不是所有设备都支持，失败时只降级、不报错——软件层的
     * 「TTS 播放状态」判断仍然会兜底。
     */
    private fun attachAudioEffects(sessionId: Int): Boolean {
        if (sessionId == 0) return false
        var echoActive = false
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                // ⚠️ `enabled = true` 是**请求**，不是结果 —— 它可能静默失败。
                // 所以要回读一次。用户看到的「AI 自己打断自己」与
                // 「AEC 没生效」是一回事，而这条值就是唯一的线索。
                echoActive = echoCanceler?.enabled == true
                if (!echoActive) {
                    Logger.w(TAG) { "AcousticEchoCanceler 创建了但没能启用" }
                }
            } else {
                Logger.w(TAG) { "这台设备不支持 AcousticEchoCanceler" }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "Audio effects unavailable on this device" }
        }
        return echoActive
    }

    private fun releaseAudioEffects() {
        try {
            echoCanceler?.release()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "AcousticEchoCanceler.release failed" }
        }
        try {
            noiseSuppressor?.release()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "NoiseSuppressor.release failed" }
        }
        echoCanceler = null
        noiseSuppressor = null
    }

    companion object {
        private const val TAG = "AudioRecorder"

        /** 方案 §13：20~40ms。取 20ms 以获得更低延迟。 */
        const val DEFAULT_CHUNK_MS: Int = 20

        /** 内部缓冲块数：够吸收调度抖动，又不至于引入明显延迟。 */
        private const val BUFFER_CHUNKS: Int = 8

        /**
         * 音频源优先级。
         * VOICE_RECOGNITION 针对语音识别做过优化（不做过度增益处理），优先使用；
         * 个别设备不支持时退回 MIC。
         */
        private val PREFERRED_AUDIO_SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
    }
}

/**
 * 音源常量的**稳定名字**。
 *
 * ## 为什么不直接报数字
 *
 * 调试面板与诊断报告是给人看的，而 `7` 对谁都没有意义
 * （它是 `MediaRecorder.AudioSource.VOICE_COMMUNICATION`）。
 * 用户把诊断贴回来的时候，我们要能一眼看出「这台设备上用的是哪个音源」——
 * 因为不同音源的平台处理差很多（`VOICE_COMMUNICATION` 带 AEC，另两个不带）。
 *
 * 放在类外、做成 `internal` 是为了能被单元测试直接驱动：
 * `AudioRecord` 在 JVM 上构造不了，所以「音源到底怎么选、怎么报」
 * 这件事只能这样测。
 */
internal fun describeSource(source: Int): String = when (source) {
    MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
    MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
    MediaRecorder.AudioSource.MIC -> "MIC"
    else -> "source#$source"
}
