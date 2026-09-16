package io.github.rockbenben.kidsai.realtime

import io.github.rockbenben.kidsai.util.AppJson
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

/**
 * 实时语音协议（**OpenAI Realtime** 风格）。
 *
 * ## 为什么单开一层纯函数
 *
 * 这一层只做「对象 ⇄ JSON 文本」，不碰 WebSocket、不碰音频设备 ——
 * 于是它可以完全离线测（[RealtimeProtocolTest]），而协议错一格
 * 在真机上的表现是「连上了但一句话都不回」，非常难查。
 *
 * ## 为什么选 OpenAI 的协议而不是各家的私有协议
 *
 * ```text
 * OpenAI      wss://api.openai.com/v1/realtime?model=...
 * Qwen-Omni   DashScope 也提供 **OpenAI 兼容模式**的实时接口
 * 其他家      多数在往这个形状靠
 * ```
 * 所以实现这一套能覆盖多家；将来接私有协议（比如火山引擎的原生协议）
 * 再单独加一个 codec 即可 —— 与这个项目「每层可单独替换」的红线一致。
 *
 * ## ⚠️ 事件名有两代
 *
 * 官方换过一次命名，新旧都还在用：
 * ```text
 * 旧  response.audio.delta              →  新  response.output_audio.delta
 * 旧  response.audio_transcript.delta   →  新  response.output_audio_transcript.delta
 * 旧  response.canceled                 →  新  response.cancelled
 * ```
 * [decode] **两代都认**。只认一边的话，换一家或换一个 API 版本就整条路不通，
 * 而报错信息只会是「没有音频」。
 */
object RealtimeProtocol {

    private const val TAG = "RealtimeProtocol"

    // -----------------------------------------------------------------------
    // 客户端 → 服务端
    // -----------------------------------------------------------------------

    /**
     * `session.update` 的字段风格。
     *
     * ## 为什么需要它（2026-09-18 核对文档时发现）
     *
     * 「OpenAI 兼容」在这里**不等于字段一样** —— 音频格式那一段两家写法不同：
     * ```text
     * OpenAI      "format": { "type": "audio/pcm", "rate": 24000 }
     * Qwen-Omni   "format": { "type": "pcm",       "sample_rate": 16000 }
     * ```
     * 而这一段的默认值也**不一样**（OpenAI 输入默认 24k，Qwen 默认 16k）——
     * 所以不能「都不发，用默认值」，那样其中一家必然错。
     *
     * ⚠️ 两家的**事件名**倒是一致的（Qwen 用旧一代的 `response.audio.delta`，
     * 而 [decode] 两代都认 —— 那个决定正好在这里派上用场）。
     */
    enum class Flavor {
        /** OpenAI 风格：`audio/pcm` + `rate`。 */
        OPENAI,

        /**
         * Qwen-Omni（DashScope）风格：`pcm` + `sample_rate`。
         *
         * ⚠️ 这一支是**照着官方文档写的，没有在真机上验证过** ——
         * 我没有 DashScope 的账号。用之前先看日志里有没有 `error` 事件。
         */
        DASHSCOPE,
    }

    /** 建会话时的参数。 */
    data class SessionConfig(
        val model: String,
        /** 系统提示词。角色设定、语气、长度偏好都在里面。 */
        val instructions: String,
        /** 音色名。⚠️ 各家支持的名字不一样，是**用户可覆盖**的。 */
        val voice: String,
        /**
         * 上行音频的采样率（Hz）。
         *
         * 官方示例用 24000，而麦克风采集是 16000 —— 所以调用方要重采样
         * （项目里已经有 `PcmResampler`）。
         */
        val inputSampleRateHz: Int = 24_000,
        /** `session.update` 的字段风格。见 [Flavor]。 */
        val flavor: Flavor = Flavor.OPENAI,
    )

    /** 配置会话。连上之后**第一件事**就发它，否则用的是服务端默认值。 */
    fun encodeSessionUpdate(config: SessionConfig): String = buildJsonObject {
        put("type", JsonPrimitive("session.update"))
        put(
            "session",
            buildJsonObject {
                put("type", JsonPrimitive("realtime"))
                put("model", JsonPrimitive(config.model))
                put("instructions", JsonPrimitive(config.instructions))
                put("output_modalities", buildJsonArray { add(JsonPrimitive("audio")) })
                put(
                    "audio",
                    buildJsonObject {
                        put(
                            "input",
                            buildJsonObject {
                                put("format", audioFormat(config.flavor, config.inputSampleRateHz))
                                // ★ 服务端 VAD —— **这是「像豆包一样快」的关键**。
                                //
                                // 轮次边界由服务端判断，不需要我们本地攒够静音再上传。
                                // `semantic_vad` 比单纯的「静音多久」更准：
                                // 它看语义是否说完，而不是只看有没有声音。
                                put(
                                    "turn_detection",
                                    buildJsonObject { put("type", JsonPrimitive("semantic_vad")) },
                                )
                            },
                        )
                        put(
                            "output",
                            buildJsonObject {
                                put("format", audioFormat(config.flavor, OUTPUT_SAMPLE_RATE_HZ))
                                // 音色为空就**不发** —— 让服务端用自己的默认值。
                                // 发一个空字符串的话，严格一点的服务端会直接报错，
                                // 而错误信息只会说「参数不合法」，指不到音色上。
                                if (config.voice.isNotBlank()) {
                                    put("voice", JsonPrimitive(config.voice))
                                }
                            },
                        )
                    },
                )
            },
        )
    }.toString()

    /**
     * 音频格式那一段 JSON。**两家的字段名不一样** —— 见 [Flavor]。
     *
     * 抽出来是为了让「差异只在这一处」这件事在代码里看得见：
     * 散在 input / output 两处各写一遍的话，改一家漏一家。
     */
    private fun audioFormat(flavor: Flavor, sampleRateHz: Int): JsonObject = buildJsonObject {
        when (flavor) {
            Flavor.OPENAI -> {
                put("type", JsonPrimitive("audio/pcm"))
                put("rate", JsonPrimitive(sampleRateHz))
            }

            Flavor.DASHSCOPE -> {
                put("type", JsonPrimitive("pcm"))
                put("sample_rate", JsonPrimitive(sampleRateHz))
            }
        }
    }

    /**
     * 追加一块麦克风音频。
     *
     * ⚠️ 必须是 **Base64 的裸 PCM**，不是 WAV（没有头）。加头会让服务端
     * 把 WAV 头也当音频解出一段噪声 —— 表现是「识别开头总是多几个字」。
     *
     * ⚠️ 与自建后端那条路**刻意相反**：那边走二进制帧、不做 Base64
     * （见 `MessageProtocol` 里「不要把 PCM Base64 后塞进 JSON」那条）。
     * 这里是**协议要求**，不是选择 —— 所以两个 `WsCodec` 各写各的，
     * 不要为了「统一」把它们合并。
     */
    fun encodeAudioAppend(pcm: ByteArray): String = buildJsonObject {
        put("type", JsonPrimitive("input_audio_buffer.append"))
        put("audio", JsonPrimitive(Base64.getEncoder().encodeToString(pcm)))
    }.toString()

    /**
     * 告诉服务端「上一句我只听到这里」。
     *
     * ## 为什么 WebSocket 模式下必须自己发
     *
     * WebRTC 模式下输出缓冲由服务端管，它知道播到哪了，打断时自动截断。
     * 而 WebSocket 模式下**播放由客户端管**，服务端不知道 ——
     * 不告诉它的话，它以为整句都播完了，于是：
     * ```text
     * 对话历史里留着孩子根本没听到的后半句 → 后面的回答接不上
     * ```
     * 调用时机：收到 `speech_started`（或 `response.cancelled`）时，
     * 用**已经播出去的毫秒数**作为 `audio_end_ms`。
     */
    fun encodeTruncate(itemId: String, audioEndMs: Long): String = buildJsonObject {
        put("type", JsonPrimitive("conversation.item.truncate"))
        put("item_id", JsonPrimitive(itemId))
        put("content_index", JsonPrimitive(0))
        put("audio_end_ms", JsonPrimitive(audioEndMs))
    }.toString()

    /** 主动取消进行中的回复（孩子插话时用）。 */
    fun encodeResponseCancel(): String =
        buildJsonObject { put("type", JsonPrimitive("response.cancel")) }.toString()

    // -----------------------------------------------------------------------
    // 服务端 → 客户端
    // -----------------------------------------------------------------------

    /** 只建模**我们真正要用**的事件；其余落到 [Unknown] 并被忽略。 */
    sealed interface ServerEvent {

        /** 会话就绪。收到它才该开始送音频。 */
        data object SessionReady : ServerEvent

        /** 服务端 VAD 判定「有人在说话」—— 就是**打断**的信号。 */
        data object SpeechStarted : ServerEvent

        /** 服务端 VAD 判定「说完了」—— 它自己会开始生成回复。 */
        data object SpeechStopped : ServerEvent

        /** 开始生成回复。 */
        data object ResponseStarted : ServerEvent

        /** 一块输出音频（已经 Base64 解码好的裸 PCM）。 */
        data class AudioDelta(val pcm: ByteArray) : ServerEvent {
            // data class + ByteArray 必须手写这两个，否则比较的是引用，
            // 而测试里 `assertEquals(AudioDelta(a), AudioDelta(a))` 会失败。
            override fun equals(other: Any?): Boolean =
                this === other || (other is AudioDelta && pcm.contentEquals(other.pcm))

            override fun hashCode(): Int = pcm.contentHashCode()
        }

        /** AI 这句话的文本（中途）。用于界面显示。 */
        data class OutputTranscriptDelta(val text: String) : ServerEvent

        /** AI 这句话的文本（定稿）。 */
        data class OutputTranscriptDone(val text: String) : ServerEvent

        /** **孩子**说了什么（服务端转写）。用于界面显示与对话历史。 */
        data class InputTranscriptDone(val text: String) : ServerEvent

        /**
         * 这一句回复的音频输出项 id。
         *
         * 打断时要用它发 `conversation.item.truncate` —— 没有它就没法告诉
         * 服务端「孩子只听到这里」。
         */
        data class OutputItemStarted(val itemId: String) : ServerEvent

        /** 回复结束（正常）。 */
        data object ResponseDone : ServerEvent

        /** 回复被取消（打断，或我们主动 cancel）。 */
        data object ResponseCancelled : ServerEvent

        /** 服务端报错。 */
        data class Failure(val message: String) : ServerEvent

        /** 不认识的事件。**不是错误** —— 协议会加新事件，忽略即可。 */
        data class Unknown(val type: String) : ServerEvent
    }

    /** 输出音频的采样率。见 [SessionConfig.inputSampleRateHz] 的说明。 */
    const val OUTPUT_SAMPLE_RATE_HZ = 24_000

    /**
     * 解析一条服务端事件。
     *
     * 解析不出来时返回 `null`（调用方忽略即可）—— 不抛异常：
     * 一条不认识的消息不该把整场对话打断。
     */
    fun decode(raw: String): ServerEvent? {
        val obj = try {
            AppJson.instance.parseToJsonElement(raw).jsonObject
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "服务端事件不是合法 JSON（长度 ${raw.length}）" }
            return null
        }

        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null

        return when (type) {
            "session.created", "session.updated" -> ServerEvent.SessionReady
            "input_audio_buffer.speech_started" -> ServerEvent.SpeechStarted
            "input_audio_buffer.speech_stopped" -> ServerEvent.SpeechStopped
            "response.created" -> ServerEvent.ResponseStarted

            // 新旧两代名字都认 —— 见类注释。
            "response.output_audio.delta", "response.audio.delta" ->
                obj["delta"]?.jsonPrimitive?.contentOrNull?.let { decodeAudio(it) }
                    ?: ServerEvent.Unknown(type)

            "response.output_audio_transcript.delta", "response.audio_transcript.delta" ->
                ServerEvent.OutputTranscriptDelta(
                    obj["delta"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )

            "response.output_audio_transcript.done", "response.audio_transcript.done" ->
                ServerEvent.OutputTranscriptDone(
                    obj["transcript"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )

            "conversation.item.input_audio_transcription.completed" ->
                ServerEvent.InputTranscriptDone(
                    obj["transcript"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )

            "response.output_item.added" -> {
                val itemId = obj["item"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                if (itemId == null) ServerEvent.Unknown(type) else ServerEvent.OutputItemStarted(itemId)
            }

            "response.done" -> ServerEvent.ResponseDone
            // ⚠️ 两种拼法都出现过（英式 / 美式），都认。
            "response.cancelled", "response.canceled" -> ServerEvent.ResponseCancelled

            "error" -> ServerEvent.Failure(
                obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: "服务端返回了错误（没有 message）",
            )

            else -> ServerEvent.Unknown(type)
        }
    }

    /**
     * Base64 音频解码。
     *
     * 解不出来时返回 `null` 而不是抛 —— 一块坏音频不该让整场对话断掉。
     */
    private fun decodeAudio(base64: String): ServerEvent.AudioDelta? = try {
        ServerEvent.AudioDelta(Base64.getDecoder().decode(base64))
    } catch (t: Throwable) {
        Logger.w(TAG, t) { "音频 delta 不是合法 Base64（长度 ${base64.length}）" }
        null
    }

    /** 便于日志：把事件压成一行。**不含音频内容**。 */
    fun describe(event: ServerEvent): String = when (event) {
        is ServerEvent.AudioDelta -> "AudioDelta(${event.pcm.size}B)"
        is ServerEvent.OutputTranscriptDelta -> "OutputTranscriptDelta(${event.text.length}字)"
        is ServerEvent.OutputTranscriptDone -> "OutputTranscriptDone(${event.text.length}字)"
        is ServerEvent.InputTranscriptDone -> "InputTranscriptDone(${event.text.length}字)"
        is ServerEvent.OutputItemStarted -> "OutputItemStarted(${event.itemId})"
        is ServerEvent.Failure -> "Failure(${event.message})"
        is ServerEvent.Unknown -> "Unknown(${event.type})"
        else -> event.toString()
    }
}
