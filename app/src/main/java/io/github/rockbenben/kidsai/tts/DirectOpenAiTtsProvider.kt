package io.github.rockbenben.kidsai.tts

import io.github.rockbenben.kidsai.ai.provider.TtsProviderCatalog
import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.audio.PcmResampler
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import java.util.concurrent.TimeUnit

/** 当前生效的语音合成配置（用户在设置里选的）。 */
data class TtsRuntimeConfig(
    val providerId: String,
    val endpoint: String,
    val model: String,
    val apiKey: String,
    /** 请求体里能不能带 `sample_rate`。 */
    val supportsSampleRate: Boolean,
    /** 收到的 PCM 是**多少 Hz**。见 [io.github.rockbenben.kidsai.ai.provider.TtsProviderSpec.pcmSampleRateHz]。 */
    val pcmSampleRateHz: Int,
) {
    val usable: Boolean
        get() = endpoint.isNotBlank() && model.isNotBlank() &&
            (apiKey.isNotBlank() || TtsProviderCatalog.byId(providerId).apiKeyOptional)
}

/**
 * **客户端直连**语音合成（OpenAI 兼容的 `POST {base}/audio/speech`）。
 *
 * ## 与 [RemoteTtsProvider] 的关系
 *
 * 那个走自建后端（密钥在服务端），这个直接连供应商（密钥是用户自己填的）。
 * 两者实现同一个 [TtsProvider] 接口，由装配层按 [TtsProviderKind] 分别装配。
 *
 * ## 为什么请求 `response_format: "pcm"`
 *
 * 拿到裸 PCM 就能**边收边播**：第一块字节到达即可送进 AudioPlayer，
 * 不需要等整段合成完、也不需要解码（方案 §57 要求首块 < 700ms）。
 * mp3 / wav 都要先解出足够的帧才能出声，首块延迟更长。
 *
 * ## 采样率：能指定就指定，不能指定就重采样
 *
 * 本项目的播放链路固定 16kHz。两家的做法不同：
 * ```text
 * SiliconFlow  请求体带 sample_rate: 16000 → 拿到的就是 16kHz，不用重采样
 * OpenAI       没有这个参数，pcm 固定 24kHz → 必须重采样，否则声音变调
 * ```
 * 两者的差别由 [TtsRuntimeConfig.pcmSampleRateHz] 一个字段表达：
 * 它既是「请求什么」，也是「收到的是什么」。请求 16k 的那条路上，
 * [PcmResampler] 是恒等变换。
 *
 * ## 重采样按块做，不会在块边界留下爆音
 *
 * 分块重采样听起来会让人担心「每块各自插值，接缝处对不上」。实际不会：
 * 一块 3200 字节的输入按 1.5 的比例正好映射到整数个输出采样附近，
 * 下一块的第一帧对应的输入位置**紧接**上一块最后一帧 —— 接缝处的
 * 波形是连续的。代价只是每块丢掉不到一个采样的时间（约 0.04% 的速度误差，
 * 听不出来）。
 *
 * ## 没有 `setSessionId`
 *
 * 方案 §41 的会话串联是**自建后端**的需求（它要把同一轮的
 * ASR / LLM / TTS 调用串起来做日志与限流）。直连厂商时没有那个中间层，
 * 也就没有地方可以串。所以这里不覆盖默认实现 —— 而不是覆盖一个空方法。
 */
class DirectOpenAiTtsProvider(
    /**
     * **运行时**读取配置。
     *
     * 不用构造时快照：用户会在设置页里改供应商、密钥和音色，
     * 快照的话改完必须重启 App 才生效（而且不会有任何提示）。
     */
    private val configProvider: () -> TtsRuntimeConfig?,
    private val format: AudioFormat = AudioFormat.PCM_16K_MONO,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) : TtsProvider {

    /**
     * 名字里**带上当前模型名** —— 与 LLM / ASR 侧同一条理由：
     * 模型名是用户可覆盖的，调试面板只显示 `direct:siliconflow` 的话，
     * 他改了模型看不出实际用的哪个。
     */
    override val name: String
        get() = configProvider()?.let { "direct:${it.providerId} · ${it.model}" }
            ?: "direct:unconfigured"

    override val kind: TtsProviderKind = TtsProviderKind.DIRECT

    /**
     * **如实反映「现在能不能用」**。
     *
     * 它决定 `DefaultTtsEngine` 会不会选这条路（方案 §67）。
     * 这里不撒谎的收益很具体：没填密钥时它会返回 false，
     * 引擎直接走本机 TTS，而不是先发一个必然 401 的请求、等它失败、
     * 再降级 —— 那会让孩子多等一个网络往返。
     */
    override val isAvailable: Boolean
        get() = configProvider()?.usable == true

    override fun synthesize(
        text: String,
        voiceId: String?,
        speechRate: Float,
    ): Flow<ByteArray> = flow {
        val config = configProvider()
        if (config == null || !config.usable) {
            throw EngineException(EngineError.TtsFailed)
        }

        // 音色在这里才补模型前缀 —— 存下来的只有裸名字（`alex`），
        // 前缀按**当前模型**算。存完整形式的话，用户一换模型，
        // 存下来的前缀就过期了 → 请求 400 → 悄悄降级成本机机械音。
        //
        // 传进来的 voiceId 可能为 null（设置里没选过），那时用目录默认音色 ——
        // 而不是把 voice 字段留空。留空在部分实现上等于「用动态音色」，
        // 会得到完全不同的声音。
        val voice = TtsProviderCatalog.byId(config.providerId)
            .voiceFor(config.model, voiceId.orEmpty())

        val request = buildRequest(config, text, voice, speechRate)

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                // 只记状态码与一小段正文：密钥可能被回显在错误里。
                Logger.w(TAG) {
                    "合成失败：HTTP ${response.code} ${response.body.string().take(200)}"
                }
                // 把状态码映射成**有排查方向**的错误类型。
                //
                // 不映射的话所有失败都是 `TtsFailed`，而引擎把它压成一句
                // 「TtsFailed」放进降级横幅 —— 用户看到「云端语音用不了」，
                // 但完全不知道是密钥错了（401）、模型名错了（404）
                // 还是额度用完了（429）。而这三件的处理方式完全不同。
                throw EngineException(
                    when (response.code) {
                        401, 403 -> EngineError.AuthFailed
                        429 -> EngineError.QuotaExceeded
                        else -> EngineError.TtsFailed
                    },
                )
            }

            val source = response.body.source()
            val buffer = Buffer()
            var chunkIndex = 0

            while (true) {
                val read = source.read(buffer, CHUNK_BYTES.toLong())
                if (read == -1L) break

                // 被打断时尽快退出：读是阻塞的，这一行让取消在下一次
                // 收到数据时立刻生效，而不是等 OkHttp 的读超时。
                currentCoroutineContext().ensureActive()

                val raw = buffer.readByteArray()
                val pcm = if (config.pcmSampleRateHz == format.sampleRateHz) {
                    raw
                } else {
                    PcmResampler.resample(raw, config.pcmSampleRateHz, format.sampleRateHz)
                }
                if (pcm.isEmpty()) continue

                if (chunkIndex == 0) {
                    Logger.i(TAG) {
                        "首块音频已到：${pcm.size} 字节（源 ${config.pcmSampleRateHz}Hz → " +
                            "播放 ${format.sampleRateHz}Hz）"
                    }
                }
                chunkIndex++
                emit(pcm)
            }

            if (chunkIndex == 0) {
                // 2xx 但一个字节都没有。不能当作成功 —— 引擎会据此判失败并降级。
                Logger.w(TAG) { "响应成功但没有音频内容" }
                throw EngineException(EngineError.TtsFailed)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun buildRequest(
        config: TtsRuntimeConfig,
        text: String,
        voice: String?,
        speechRate: Float,
    ): Request = Request.Builder()
        .url(config.endpoint)
        // 在这里 trim，而不是只在装配处 —— 任何构造路径都可能带着
        // 首尾空格进来，而那个空格会让服务端 401。
        .apply {
            val key = config.apiKey.trim()
            if (key.isNotEmpty()) header("authorization", "Bearer $key")
        }
        .post(
            ttsRequestBody(config, text, voice, speechRate)
                .toRequestBody(JSON_MEDIA_TYPE),
        )
        .build()

    companion object {
        const val TAG = "DirectTts"

        /**
         * 一次读多少字节。
         *
         * 3200 字节 = 16kHz 单声道 100ms。选 100ms 是因为它明显小于
         * `AudioPlayer` 的缓冲深度，所以网络抖动不会直接变成断续的声音。
         */
        const val CHUNK_BYTES = 3_200

        /** 请求体的媒体类型。语音合成是 JSON 请求 + 二进制响应。 */
        val JSON_MEDIA_TYPE = "application/json".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            // 合成要等模型推理。读超时按「两块之间的最长间隔」算 ——
            // 整段的上限由 TtsConfig.totalTimeoutMs 兜（默认 15s）。
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

/**
 * 构造 `POST /v1/audio/speech` 的请求体。
 *
 * **纯函数**，所以在 JVM 上就能把「哪个字段什么时候发」钉死 ——
 * 尤其是 `sample_rate`（发错了对方会 400，而报错只会说「请求不合法」）。
 *
 * 字段与出处（2026-09 核实的官方文档）：
 * ```text
 * model            两家都要
 * input            两家都要
 * voice            OpenAI: coral / marin…；SiliconFlow: `模型名:音色名`
 * response_format  固定 "pcm"（见类注释里为什么不是 mp3）
 * speed            两家都是 0.25~4.0；本项目只暴露 0.5~1.5
 * sample_rate      只有 SiliconFlow 有（wav/pcm 支持 8000/16000/24000/32000/44100）
 * ```
 *
 * 刻意**不发** `stream`：SiliconFlow 文档里有这个参数，但它对流式响应的
 * 分帧方式没有写清楚，而首块延迟的目标（< 700ms）不发它也能达到 ——
 * 直接读响应体本身就已经是边到边发。不确定的字段不加。
 */
internal fun ttsRequestBody(
    config: TtsRuntimeConfig,
    text: String,
    voice: String?,
    speechRate: Float,
): String = buildString {
    append('{')
    append("\"model\":").append(jsonString(config.model))
    append(",\"input\":").append(jsonString(text))
    if (!voice.isNullOrBlank()) {
        append(",\"voice\":").append(jsonString(voice))
    }
    append(",\"response_format\":\"pcm\"")
    // 固定三位小数：JSON 里 1.0 与 1 是不同的写法，钉死它测试才好写。
    append(",\"speed\":").append(String.format(java.util.Locale.US, "%.2f", speechRate))
    if (config.supportsSampleRate) {
        append(",\"sample_rate\":").append(config.pcmSampleRateHz)
    }
    append('}')
}

/** 极小的 JSON 字符串转义。够用即可，不引依赖。 */
private fun jsonString(value: String): String {
    val out = StringBuilder(value.length + 2)
    out.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> if (ch < ' ') out.append("\\u%04x".format(ch.code)) else out.append(ch)
        }
    }
    out.append('"')
    return out.toString()
}
