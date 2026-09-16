package io.github.rockbenben.kidsai.asr

import io.github.rockbenben.kidsai.ai.provider.AsrProviderCatalog
import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.audio.WavWriter
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** 当前生效的 ASR 配置（用户在设置里选的）。 */
data class AsrRuntimeConfig(
    val providerId: String,
    val endpoint: String,
    val model: String,
    val apiKey: String,
    /**
     * 这家能不能收 `language` 参数。
     *
     * ⚠️ **不能一律发**。2026-09-18 核对文档发现 SiliconFlow 的转写接口
     * 只文档化了 `file` 与 `model` —— 给它发未声明的字段，最坏情况是 400，
     * 而表现是**每一次识别都失败**，与「麦克风坏了」「模型名不对」
     * 长得一模一样。规则：只发文档里写了的字段。
     *
     * 见 `AsrProviderSpec.supportsLanguageParam`。
     */
    val supportsLanguageParam: Boolean = true,
) {
    val usable: Boolean
        get() = endpoint.isNotBlank() && model.isNotBlank() &&
            (apiKey.isNotBlank() || AsrProviderCatalog.byId(providerId).apiKeyOptional)
}

/**
 * **客户端直连**语音转写（OpenAI 兼容的 `POST {base}/audio/transcriptions`）。
 *
 * ## 与 [RemoteAsrProvider] 的关系
 *
 * 那个走自建后端（密钥在服务端），这个直接连供应商（密钥是用户自己填的）。
 * 两者实现同一个 [AsrProvider] 接口，由装配层二选一。
 *
 * ## 流式 → 批式的适配
 *
 * 客户端上行的是**流式 PCM**，而转写接口要的是**完整音频文件**。两层适配：
 * ```text
 * 说话过程中：每隔 interimIntervalMs 把「到目前为止的音频」送去转写一次 → partial
 * 说完之后：  把完整音频送去转写 → final
 * ```
 * 中途转写是**尽力而为**：失败不影响最终结果，只是少了中间反馈。
 *
 * ## 两道本地过滤（不是省事，是必须的）
 *
 * 1. **静音不送**：转写模型对静音输入经常「编」出内容（典型的是
 *    「谢谢观看」「请订阅」这类训练数据里的高频尾巴），而孩子会看到
 *    一句莫名其妙的回复。
 * 2. **太短不送**：少于 300ms 的音频转不出有意义的东西，纯浪费一次请求。
 */
class DirectOpenAiAsrProvider(
    /**
     * **运行时**读取配置。
     *
     * 不用构造时快照：用户会在设置页里改供应商和密钥，
     * 快照的话改完必须重启 App 才生效（而且不会有任何提示）。
     */
    private val configProvider: () -> AsrRuntimeConfig?,
    private val format: AudioFormat,
    private val scope: CoroutineScope,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    /**
     * 说话过程中，每隔多久把「到目前为止的音频」送去转写一次（拿中途结果）。
     *
     * ## 1_500 → 600（2026-09-18）
     *
     * 真机反馈：「用云端识别比本地还要慢」。
     *
     * 慢的不是**最终**结果（那一段通常被回合等待盖住了），
     * 而是**用户看到的字**：本机 Vosk 是逐帧出 partial 的，字跟着嘴走；
     * 而云端这条路上，partial 每 1.5 秒才蹦一次 ——
     * 「识别很慢」的直观感受主要来自这里，与模型快不快无关。
     *
     * ## 代价是请求数
     *
     * ```text
     * 一段 3 秒的话：约 5 次中途 + 1 次最终 = 6 次请求
     * （1.5 秒间隔时是 2 + 1 = 3 次）
     * ```
     * 所以这是**拿钱换响应**。缓解措施是 [interimInFlight]：
     * 上一次还没回来就跳过这一次 —— 网络慢的时候它自然退化成
     * 「一次接一次」，而不是堆积成队列。
     *
     * ⚠️ 中途结果**只给用户看**，不参与最终决策（最终决策用 final）。
     * 但它确实会喂给 `TurnDetector.onPartialText`，
     * 而那是「孩子还在说」的一个信号 —— 所以它不是纯装饰。
     */
    private val interimIntervalMs: Long = 600L,
    private val timeoutMs: Long = 15_000L,
    private val minDurationMs: Long = 300L,
) : AsrProvider {

    /**
     * 名字里**带上当前模型名** —— 与 LLM 侧同一条理由（见
     * `DirectOpenAiLlmProvider.name` 的说明）：转写模型名同样是用户可覆盖的，
     * 调试面板只显示 `direct:siliconflow` 的话，他改了模型看不出实际用的哪个。
     */
    override val name: String
        get() = configProvider()?.let { "direct:${it.providerId} · ${it.model}" }
            ?: "direct:unconfigured"

    private val _state = MutableStateFlow<AsrState>(AsrState.Idle)
    override val state: StateFlow<AsrState> = _state.asStateFlow()

    private val _results = MutableSharedFlow<AsrResult>(
        replay = 0,
        extraBufferCapacity = RESULT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * 当前这一段的音频。
     *
     * 用 [ByteArrayOutputStream] + 显式锁，而不是 CopyOnWrite 之类的结构：
     * `sendAudio` 来自音频管道线程，而中途转写要从另一个线程取快照 ——
     * 两者必须互斥，否则会拿到一个「写了一半」的数组。
     */
    private val bufferLock = Any()
    private var buffer = ByteArrayOutputStream()

    /** 上一次触发中途转写的字节数，用于算间隔。 */
    private var lastInterimBytes = 0

    /** 中途转写是否还在飞 —— 一次只允许一个，避免请求堆积。 */
    @Volatile
    private var interimInFlight = false

    /** 这一段的序号。中途转写回来时用它判断结果还新不新鲜。 */
    @Volatile
    private var utteranceSeq = 0

    private var interimJob: Job? = null

    // -----------------------------------------------------------------------
    // 生命周期
    // -----------------------------------------------------------------------

    override suspend fun open(sessionId: String) {
        _state.value = if (configProvider()?.usable == true) AsrState.Ready else AsrState.NotConfigured
    }

    override suspend fun close() {
        interimJob?.cancel()
        interimJob = null
        synchronized(bufferLock) { buffer = ByteArrayOutputStream() }
        _state.value = AsrState.Idle
    }

    override fun beginUtterance() {
        utteranceSeq++
        synchronized(bufferLock) {
            buffer = ByteArrayOutputStream()
        }
        lastInterimBytes = 0
        interimInFlight = false
    }

    override fun sendAudio(audio: ByteArray) {
        if (audio.isEmpty()) return

        synchronized(bufferLock) {
            // 上限保护：一段话不该长到几十秒。真的到了就丢掉新的，
            // 而不是无限增长 —— 一个超大的请求比「少听半句」更糟
            // （上传慢、超时、还可能被服务端拒）。
            if (buffer.size() + audio.size <= MAX_UTTERANCE_BYTES) {
                buffer.write(audio)
            }
        }

        maybeStartInterim()
    }

    override fun endUtterance() {
        val seq = utteranceSeq
        val pcm = synchronized(bufferLock) { buffer.toByteArray() }
        val durationMs = format.durationMsFor(pcm.size)

        // 本地过滤一：太短
        if (durationMs < minDurationMs) {
            Logger.d(TAG) { "音频只有 ${durationMs}ms，跳过转写" }
            return
        }
        // 本地过滤二：静音
        if (!WavWriter.hasSpeechEnergy(pcm)) {
            Logger.d(TAG) { "这一段没有语音能量，跳过转写" }
            return
        }

        interimJob?.cancel()
        interimJob = scope.launch {
            val text = transcribe(pcm)
            // 回来时这一段可能已经结束了（孩子又开始说下一句）——
            // 那样这个结果已经没有意义，丢掉。
            if (seq != utteranceSeq) {
                Logger.d(TAG) { "转写结果回来时已经过期，丢弃" }
                return@launch
            }
            if (text.isNullOrBlank()) return@launch

            _results.emit(
                AsrResult(
                    text = text,
                    isFinal = true,
                    // OpenAI 兼容的转写接口**不返回置信度** —— 填 null 而不是编一个数。
                    confidence = null,
                    startTimeMs = 0,
                    endTimeMs = durationMs,
                ),
            )
        }
    }

    override fun results(): Flow<AsrResult> = _results.asSharedFlow()

    // -----------------------------------------------------------------------
    // 中途转写
    // -----------------------------------------------------------------------

    private fun maybeStartInterim() {
        if (interimIntervalMs <= 0 || interimInFlight) return
        if (configProvider()?.usable != true) return

        val seq = utteranceSeq
        val snapshot: ByteArray
        synchronized(bufferLock) {
            // 用**字节数**算时长，不要先 toByteArray() 再量 ——
            // 那会把整段音频复制一遍，而这段代码跑在音频管道的热路径上
            // （每 20ms 一次）。真正需要快照的时候才复制。
            val bytes = buffer.size()
            // 用 AudioFormat 里那**唯一**一份时长算法，不要在这里再写一遍
            // （曾经三处各写一份，而它们的结果完全一致 —— 所以没有任何测试会红，
            //  只会在将来某次改动里悄悄分叉）。
            val elapsedMs = format.durationMsFor(bytes)
            val lastMs = format.durationMsFor(lastInterimBytes)
            if (elapsedMs - lastMs < interimIntervalMs) return
            lastInterimBytes = bytes
            snapshot = buffer.toByteArray()
        }

        interimInFlight = true
        scope.launch {
            try {
                val text = transcribe(snapshot)
                // 过期判断用**序号**：beginUtterance 会让它自增，
                // 自增了就说明这一段已经结束、结果不该再发出去。
                if (!text.isNullOrBlank() && seq == utteranceSeq) {
                    _results.emit(
                        AsrResult(
                            text = text,
                            isFinal = false,
                            confidence = null,
                            startTimeMs = 0,
                            endTimeMs = 0,
                        ),
                    )
                }
            } finally {
                if (seq == utteranceSeq) interimInFlight = false
            }
        }
    }

    // -----------------------------------------------------------------------
    // 真正发请求
    // -----------------------------------------------------------------------

    /** @return 识别文本；失败或没有内容返回 null。 */
    private suspend fun transcribe(pcm: ByteArray): String? {
        val config = configProvider()
        if (config == null || !config.usable) return null

        val wav = WavWriter.wrap(pcm, format)

        return withContext(Dispatchers.IO) {
            val request = try {
                Request.Builder()
                    .url(config.endpoint)
                    // 在这里 trim，而不是只在装配处 —— 任何构造路径都可能
                    // 带着首尾空格进来，而那个空格会让服务端 401。
                    .apply {
                        val key = config.apiKey.trim()
                        if (key.isNotEmpty()) header("authorization", "Bearer $key")
                    }
                    .post(buildMultipart(wav, config.model, config.supportsLanguageParam))
                    .build()
            } catch (t: Throwable) {
                Logger.w(TAG, t) { "转写请求构造失败" }
                return@withContext null
            }

            try {
                httpClient.newCall(request).execute().use { response ->
                    val body = response.body.string()
                    if (!response.isSuccessful) {
                        // 只记状态码与一小段正文：密钥可能被回显在错误里
                        Logger.w(TAG) { "转写失败：HTTP ${response.code} ${body.take(200)}" }
                        return@withContext null
                    }
                    parseText(body)
                }
            } catch (t: Throwable) {
                // 识别失败不该让会话中断 —— 上层会当作「这一段没有文本」
                Logger.w(TAG, t) { "转写请求失败" }
                null
            }
        }
    }

    private fun buildMultipart(
        wav: ByteArray,
        model: String,
        supportsLanguageParam: Boolean,
    ): MultipartBody =
        MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "utterance.wav",
                wav.toRequestBody(WAV_MEDIA_TYPE),
            )
            .addFormDataPart("model", model)
            // 只给文档里声明了这个参数的接口发 —— 见 AsrRuntimeConfig 的说明。
            .apply {
                if (supportsLanguageParam && LANGUAGE.isNotBlank()) {
                    addFormDataPart("language", LANGUAGE)
                }
            }
            .build()

    /**
     * 从响应里取出文本。
     *
     * 大多数供应商返回 `{"text": "..."}`，但也有直接返回纯文本的
     * （少数自建 Whisper server）。两种都认 —— 只认一种的话，
     * 自建那条路会「一直没反应」而看不出原因。
     */
    private fun parseText(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("{")) {
            val text = runCatching {
                json.parseToJsonElement(trimmed)
                    .let { it as? kotlinx.serialization.json.JsonObject }
                    ?.get("text")
                    ?.let { it as? kotlinx.serialization.json.JsonPrimitive }
                    ?.content
            }.getOrNull()
            return text?.trim()?.takeIf { it.isNotEmpty() }
        }

        // 不是 JSON 就当作纯文本
        return trimmed.takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val TAG = "DirectAsr"

        /** 结果缓冲：转写比音频帧慢得多，64 足够。 */
        const val RESULT_BUFFER = 64

        /**
         * 一段话的音频上限（16kHz/16-bit/mono 下约 30 秒）。
         *
         * 超过就停止累积。一个几十兆的请求上传慢、容易超时、
         * 还可能被服务端直接拒 —— 那比「少听半句」更糟。
         */
        const val MAX_UTTERANCE_BYTES = 16_000 * 2 * 30

        /** 识别语言。给 'zh' 能明显改善中文结果，也能减少模型「猜」成英文。 */
        const val LANGUAGE = "zh"

        val WAV_MEDIA_TYPE = "audio/wav".toMediaType()

        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            // 转写比对话慢：一次要传整段音频上去
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
