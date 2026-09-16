package io.github.rockbenben.kidsai.network

import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.conversation.ConversationMetrics
import io.github.rockbenben.kidsai.util.AppJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * WebSocket 消息协议（方案 §39 / §40 / §41）。
 *
 * 统一 JSON，`type` 决定语义：
 * ```json
 * { "type": "speech.partial", "sessionId": "session_20260917_a1b2c3d4", "text": "我今天在学校" }
 * ```
 *
 * **音频不走 JSON**（方案 §40）：PCM 直接作为 Binary WebSocket Frame 发送。
 * 把 PCM Base64 塞进 JSON 会让体积膨胀 33%、还要多做一次编解码，
 * 是语音链路里非常典型的性能坑。
 *
 * 所有字段都是可空的：不同 `type` 只填自己用得到的字段。
 * 这样后端新增字段时，旧客户端不会因为缺少字段而崩溃
 * （[AppJson] 已经开了 `ignoreUnknownKeys`）。
 */
@Serializable
data class WsEnvelope(
    @SerialName("type") val type: String,
    @SerialName("sessionId") val sessionId: String? = null,
    @SerialName("seq") val seq: Long? = null,
    @SerialName("timestamp") val timestamp: Long? = null,

    /** 识别文本（speech.partial / speech.final / ai.response …）。 */
    @SerialName("text") val text: String? = null,

    /** 该文本是不是最终结果（方案 §18）。 */
    @SerialName("isFinal") val isFinal: Boolean? = null,

    /** 置信度 0~1。 */
    @SerialName("confidence") val confidence: Float? = null,

    /** 这段语音在会话内的起止时间（毫秒）。 */
    @SerialName("startTimeMs") val startTimeMs: Long? = null,
    @SerialName("endTimeMs") val endTimeMs: Long? = null,

    /** 错误码与给用户看的信息（type = error）。 */
    @SerialName("code") val code: String? = null,
    @SerialName("message") val message: String? = null,

    /** AI 决策的 action（方案 §29：silent / backchannel / question / response）。 */
    @SerialName("action") val action: String? = null,

    /** 语气，Phase 6 的 TTS 会用到。 */
    @SerialName("emotion") val emotion: String? = null,

    /** 这一轮之后是否继续监听（方案 §29 的 should_continue_listening）。 */
    @SerialName("shouldContinueListening") val shouldContinueListening: Boolean? = null,

    /** audio.start 里声明本次音频流的格式。 */
    @SerialName("sampleRateHz") val sampleRateHz: Int? = null,
    @SerialName("channels") val channels: Int? = null,
    @SerialName("encoding") val encoding: String? = null,

    /** 扩展位。协议演进时优先往这里加东西，而不是改已有字段语义。 */
    @SerialName("payload") val payload: JsonObject? = null,
)

/**
 * 协议里的 `type` 取值。
 *
 * 刻意用常量而不是枚举：后端可以先把新事件上线，客户端再跟进解析，
 * 枚举会让「收到未知 type」变成反序列化失败。
 *
 * ## ⚠️ 23 个常量里有 7 个客户端**不会构造**，它们分两种情况
 *
 * ```text
 * ① 服务端发出、客户端有意忽略（5 个）
 *    SESSION_STARTED   服务端对 session.start 的确认。客户端发完就置 Ready，不等回告
 *    SESSION_STOPPED   服务端对 session.stop 的确认。**客户端根本不发 session.stop**
 *                      （关连接就够了，后端 socket close 会做同样的清理）
 *    SPEECH_STARTED    服务端开始收音频的通知。客户端自己发起的，不需要它回告
 *    AI_THINKING       服务端开始推理的通知。客户端有自己的状态机（PreparingResponse）
 *    TTS_STARTED       服务端开始合成的通知。播放状态由本地播放器的回调驱动
 *
 * ② 方案 §39 列了、§40 明确否决（2 个）
 *    AUDIO_CHUNK / TTS_CHUNK —— 音频一律走 Binary Frame，不塞进 JSON
 * ```
 *
 * 它们**由后端真的发出**（见 `backend/src/protocol.js`），所以不是废常量 ——
 * 它们让「协议里有哪些事件」这件事在客户端有一份可查的登记。
 *
 * 写这一段是因为**读的人分不清「有意忽略」和「忘了接」**：
 * 一个声明了却没人引用的常量，看代码的人无法判断它属于哪一种。
 * 判断依据写在这里，比让人去猜便宜得多。
 *
 * ⚠️ **这份清单自己会腐烂** —— 2026-09-19 核对时抓到两处：
 * ```text
 * SESSION_STARTED   整条漏了（上面写的是「四个常量」，而实际是七个里的五个）
 * SESSION_STOPPED   理由写反了：「客户端是即发即忘的」暗示它会发，
 *                   而客户端**压根不发 session.stop**
 * ```
 * 复核办法（一条命令，不用读代码）：
 * ```bash
 * python3 tools/scan-unwired.py     # 第五组：main 没人用、只有测试在用
 * ```
 * 那一组列出的 `MessageType` 常量就是这张清单该有的成员。
 * 新加常量时，要么给它一个生产路径上的调用者，要么加进上面这张表并写清为什么。
 *
 * ## 另有一个「有构造器但生产路径没人调」的
 *
 * `SESSION_STOP` 的构造器 `WsCodec.sessionStop` 存在，但**生产路径上没有调用者**
 * （只有 `MessageProtocolTest` 在调）。这不是缺口 —— 后端在 socket close 时
 * 会做同样的清理，理由写在 `sessionStop` 自己的 KDoc 里。
 * 它属于扫描器第五组，人工过一眼即可。
 */
object MessageType {

    const val SESSION_START = "session.start"

    /**
     * 服务端确认 `session.start` 已受理。
     *
     * ⚠️ **客户端有意不处理它** —— 发完 `session.start` 就置 `AsrState.Ready`，
     * 不等这个回告。理由是那个「等」会变成一个纯延迟：服务端并没有在
     * 这个事件里带任何客户端需要的字段，而连接失败另有 `error` 与
     * 连接状态两条路能发现（见 `RemoteAsrProvider` 的 `observeConnection`）。
     *
     * 2026-09-19 之前它**没有 KDoc**，而 `MessageType` 那张「客户端不处理的常量」
     * 清单里也没有它 —— 于是读代码的人看到它没人引用，分不清是
     * 「有意忽略」还是「忘了接」。清单现在补全了。
     */
    const val SESSION_STARTED = "session.started"
    const val SESSION_STOP = "session.stop"

    /**
     * 服务端确认 `session.stop` 已受理。
     *
     * ⚠️ 这条确认**永远不会来**，因为客户端**根本不发 `session.stop`** ——
     * `close()` 里只发 `audio.end` 然后关连接，后端在 socket close 时
     * 做同样的清理（见 `backend/src/session.js` 的 `close()`）。
     *
     * 保留这个常量属于「协议登记」：后端确实会发它（`protocol.js`），
     * 客户端也确实能解析它 —— 只是不需要。
     *
     * ⚠️ 这段说明 2026-09-19 之前写的是「客户端是即发即忘的」，
     * 那句话暗示客户端会发 —— 与事实相反。
     */
    const val SESSION_STOPPED = "session.stopped"

    const val AUDIO_START = "audio.start"

    /**
     * 方案 §39 里列了这个类型，但 **§40 明确否决了它**：
     * 「实际生产环境建议用 Binary WebSocket Frame 发送 PCM」，
     * 并写了「不要把 PCM Base64 后塞进 JSON」。
     *
     * 保留这个常量**不是为了将来用它**，而是为了让测试能写下
     * 「我们绝不用 JSON 传音频」这句断言（见 [RemoteAsrProviderTest]）——
     * 用裸字符串写那句断言，就没人知道它守的是哪条设计决定。
     *
     * ⚠️ 谁要是真的开始发这个类型，先回去读 §40。
     */
    const val AUDIO_CHUNK = "audio.chunk"
    const val AUDIO_END = "audio.end"

    const val SPEECH_STARTED = "speech.started"
    const val SPEECH_PARTIAL = "speech.partial"
    const val SPEECH_FINAL = "speech.final"

    /**
     * 客户端判定「孩子说完了」，请求服务端做决策（方案 §2.1）。
     *
     * ⚠️ 方案 §39 的事件列表里还有一个 `turn.waiting`，**这里刻意不实现**。
     * 它的语义是「我还没说完，你先别急」，而那正是「什么时候该 AI 开口」
     * 这个判断的一部分 —— 方案 §2.1 把这件事**整个**放在客户端，
     * 服务端不参与（§107：服务端不试图判断 turn 边界）。
     *
     * 一旦把 turn 状态也发给服务端，这个核心判断就被分裂到两个地方，
     * 结果是两边都改不动（§109 说这才是产品真正的竞争力）。
     */
    const val TURN_COMPLETED = "turn.completed"

    const val AI_THINKING = "ai.thinking"

    /** 模型先说「我打算怎么回」，让客户端可以提前准备（方案 §29）。 */
    const val AI_DECISION = "ai.decision"

    /** 流式文本片段。Phase 6 的 TTS 希望在模型还在生成时就开始合成。 */
    const val AI_RESPONSE_DELTA = "ai.response.delta"

    /** 这一轮生成结束。 */
    const val AI_RESPONSE_DONE = "ai.response.done"

    /** §39 里的简写形式，等价于 [AI_RESPONSE_DONE]，两种都要认。 */
    const val AI_RESPONSE = "ai.response"

    const val TTS_STARTED = "tts.started"

    /** 请求合成一段文字。 */
    const val TTS_REQUEST = "tts.request"

    /**
     * 与 [AUDIO_CHUNK] 同理：§39 列了它，§40 否决了它。
     *
     * 合成出来的音频同样走 Binary Frame ——
     * 也就是说**收到二进制帧就意味着「这是 TTS 的 PCM」**，
     * 不需要先来一个 JSON 说明。
     */
    const val TTS_CHUNK = "tts.chunk"
    const val TTS_FINISHED = "tts.finished"

    /**
     * 让服务端停止下发 TTS。
     *
     * 为什么需要它：barge-in 时客户端只是**本地**停掉播放，
     * 服务端并不知道，还会继续把剩下的音频帧发过来。
     * 那些残留帧会被**下一轮**的合成流程收走 —— 孩子会听到上一句话的尾巴。
     */
    const val TTS_STOP = "tts.stop"

    /**
     * 上报一次会话的质量指标（方案 §58 / §59）。
     *
     * **只报数字，不报任何文本或音频**（方案 §55 / §56）。
     * 这是儿童产品，指标上报是最容易漏掉隐私的地方 ——
     * 一旦有人往里加个 "lastUserText" 图方便，整条红线就破了。
     */
    const val METRICS_REPORT = "metrics.report"

    const val ERROR = "error"
}

/**
 * 一帧 WebSocket 数据。
 *
 * 文本帧是 JSON 协议消息；二进制帧目前只有一种含义：
 * 服务端下发的音频（Phase 6 的 TTS）。客户端上行音频也走二进制，见
 * [WsCodec.audioStart] 的说明。
 */
sealed interface WsFrame {

    data class Text(val envelope: WsEnvelope) : WsFrame

    class Binary(val bytes: ByteArray) : WsFrame
}

/**
 * 协议编解码。纯 Kotlin，可直接单元测试。
 */
object WsCodec {

    /** 编码成 JSON 字符串。 */
    fun encode(envelope: WsEnvelope): String = AppJson.instance.encodeToString(envelope)

    /**
     * 解析一条文本消息。
     *
     * @return 解析失败时返回 `null` —— 坏消息只应该被忽略并记日志，
     *   绝不能把整场会话打断（方案 §84）。
     */
    fun decode(text: String): WsEnvelope? = try {
        AppJson.instance.decodeFromString<WsEnvelope>(text)
    } catch (_: Throwable) {
        null
    }

    // -----------------------------------------------------------------------
    // 客户端上行
    // -----------------------------------------------------------------------

    fun sessionStart(sessionId: String, timestampMs: Long = 0L): WsEnvelope = WsEnvelope(
        type = MessageType.SESSION_START,
        sessionId = sessionId,
        timestamp = timestampMs,
    )

    /**
     * 结束一个会话。
     *
     * ## ⚠️ 客户端**不**发这个 —— 这是知情的，不是漏了
     *
     * 客户端的收尾走的是**关掉 WebSocket**（`RemoteAsrProvider.close()` →
     * `client.close()`）。这条路是等价的：
     *
     * ```text
     * 后端 socket.on('close') → session.close()
     *   → cancelTts() + asr.closeSession(sessionId)
     * 后端收到 session.stop  → cancelTts() + asr.closeSession(sessionId) + 回一个 ack
     * ```
     *
     * 差别只有那个 ack，而客户端**不处理**它（见 [MessageType] 的说明）。
     * 而且「发一条消息再立刻关 socket」反而更不可靠 —— 消息有可能没被冲刷出去，
     * 那时还是得靠 close 兜底。所以这里保持只关 socket。
     *
     * 保留这个构造函数是因为 `session.stop` **是协议的一部分**（后端实现了它、
     * 也有测试），删掉它会让「协议里有这个事件」这件事在客户端消失。
     *
     * 注意这和 `tts.stop` 那个缺口**不是**一回事：那个是真缺口 ——
     * 客户端被打断时只停了本地播放，而服务端还在继续下发，
     * 残留帧会被下一轮收走（见 [RemoteTtsProvider]）。这个不是。
     */
    fun sessionStop(sessionId: String, timestampMs: Long = 0L): WsEnvelope = WsEnvelope(
        type = MessageType.SESSION_STOP,
        sessionId = sessionId,
        timestamp = timestampMs,
    )

    /**
     * 声明一段音频流的开始。
     *
     * 之后紧跟若干个 **Binary Frame**（裸 PCM，16-bit 小端、mono），
     * 最后用 [audioEnd] 收尾。中间不再发 JSON —— 这就是方案 §40 要求的做法。
     */
    fun audioStart(
        sessionId: String,
        format: AudioFormat,
        seq: Long,
        timestampMs: Long = 0L,
    ): WsEnvelope = WsEnvelope(
        type = MessageType.AUDIO_START,
        sessionId = sessionId,
        seq = seq,
        timestamp = timestampMs,
        sampleRateHz = format.sampleRateHz,
        channels = format.channelCount,
        encoding = "pcm_s16le",
    )

    fun audioEnd(
        sessionId: String,
        seq: Long,
        timestampMs: Long = 0L,
    ): WsEnvelope = WsEnvelope(
        type = MessageType.AUDIO_END,
        sessionId = sessionId,
        seq = seq,
        timestamp = timestampMs,
    )

    /**
     * 一轮说完，请后端做 Response Decision（方案 §25 / §29）。
     *
     * 把 system / user prompt 一起发过去，是因为 Prompt 属于**产品逻辑**，
     * 由客户端决定；而模型与密钥属于**基础设施**，留在后端（方案 §45）。
     */
    fun turnCompleted(
        sessionId: String,
        turnId: Long,
        systemPrompt: String,
        userPrompt: String,
        timestampMs: Long = 0L,
    ): WsEnvelope = WsEnvelope(
        type = MessageType.TURN_COMPLETED,
        sessionId = sessionId,
        seq = turnId,
        timestamp = timestampMs,
        text = userPrompt,
        payload = buildJsonObject {
            put("systemPrompt", JsonPrimitive(systemPrompt))
            put("turnId", JsonPrimitive(turnId))
        },
    )

    /**
     * 请求把这段文字合成为语音（方案 §33）。
     *
     * 之后服务端会用 Binary Frame 下发 PCM，最后以 `tts.finished` 收尾。
     */
    /**
     * 上报会话质量指标。
     *
     * 字段全部是数字与状态名，**没有任何用户内容**。
     */
    fun metricsReport(
        sessionId: String?,
        durationMs: Long,
        turns: Long,
        vadFrames: Long,
        metrics: ConversationMetrics,
        timestampMs: Long = 0L,
    ): WsEnvelope = WsEnvelope(
        type = MessageType.METRICS_REPORT,
        sessionId = sessionId,
        timestamp = timestampMs,
        payload = buildJsonObject {
            put("durationMs", JsonPrimitive(durationMs))
            put("turns", JsonPrimitive(turns))
            put("vadFrames", JsonPrimitive(vadFrames))
            put("bargeInCount", JsonPrimitive(metrics.bargeInCount))
            put("lastBargeInLatencyMs", JsonPrimitive(metrics.lastBargeInLatencyMs))
            put("bargeInBudgetMs", JsonPrimitive(metrics.bargeInBudgetMs))
            put("lastSpeechToResponseMs", JsonPrimitive(metrics.lastSpeechToResponseMs))
            put("responseLatencySamples", JsonPrimitive(metrics.responseLatencySamples))
            put("spokenTurns", JsonPrimitive(metrics.spokenTurns))
            put("interruptedTurns", JsonPrimitive(metrics.interruptedTurns))
            put("falseTurnEndRate", JsonPrimitive(metrics.falseTurnEndRate))
        },
    )

    fun ttsStop(sessionId: String, seq: Long): WsEnvelope = WsEnvelope(
        type = MessageType.TTS_STOP,
        sessionId = sessionId,
        seq = seq,
    )

    fun ttsRequest(
        sessionId: String,
        seq: Long,
        text: String,
        voiceId: String?,
        speechRate: Float,
        timestampMs: Long = 0L,
    ): WsEnvelope = WsEnvelope(
        type = MessageType.TTS_REQUEST,
        sessionId = sessionId,
        seq = seq,
        timestamp = timestampMs,
        text = text,
        payload = buildJsonObject {
            put("speechRate", JsonPrimitive(speechRate))
            voiceId?.let { put("voiceId", JsonPrimitive(it)) }
        },
    )

    // -----------------------------------------------------------------------
    // 服务端下行解析
    // -----------------------------------------------------------------------

    /** 把 speech.partial / speech.final 统一解析成 (文本, 是否最终, 置信度)。 */
    fun parseTranscript(envelope: WsEnvelope): TranscriptPayload? {
        val isTranscript = envelope.type == MessageType.SPEECH_PARTIAL ||
            envelope.type == MessageType.SPEECH_FINAL
        if (!isTranscript) return null

        val text = envelope.text ?: return null
        val isFinal = envelope.isFinal ?: (envelope.type == MessageType.SPEECH_FINAL)

        return TranscriptPayload(
            text = text,
            isFinal = isFinal,
            // 不填 0f：0 会被当成「置信度极低」，而真相是「服务端没给」。
            // 见 AsrResult.confidence 的说明。
            confidence = envelope.confidence,
            startTimeMs = envelope.startTimeMs ?: 0L,
            endTimeMs = envelope.endTimeMs ?: 0L,
        )
    }

    /** 服务端报错信息。 */
    fun parseError(envelope: WsEnvelope): WsErrorPayload? {
        if (envelope.type != MessageType.ERROR) return null
        return WsErrorPayload(
            code = envelope.code ?: "unknown",
            message = envelope.message ?: envelope.text ?: "unknown error",
        )
    }

    /** 流式文本片段。 */
    fun parseDelta(envelope: WsEnvelope): String? =
        if (envelope.type == MessageType.AI_RESPONSE_DELTA) envelope.text else null

    /** `ai.decision`：模型先说「我打算怎么回」，此时通常只有 action。 */
    fun parseAiDecision(envelope: WsEnvelope): AiResponsePayload? =
        if (envelope.type == MessageType.AI_DECISION) envelope.toAiPayload() else null

    /** `ai.response.done` / `ai.response`：这一轮生成结束。 */
    fun parseAiResponse(envelope: WsEnvelope): AiResponsePayload? =
        if (envelope.type == MessageType.AI_RESPONSE_DONE ||
            envelope.type == MessageType.AI_RESPONSE
        ) {
            envelope.toAiPayload()
        } else {
            null
        }

    /**
     * 把信封里的决策字段取出来。
     *
     * 字段既可能放在顶层（简单实现），也可能放在 `payload` 里（结构化实现），
     * 两种都要认 —— 后端实现方式不同，客户端不应该因此失效。
     */
    private fun WsEnvelope.toAiPayload(): AiResponsePayload {
        val fromPayload = payload
        return AiResponsePayload(
            action = fromPayload?.get("action").textOrNull() ?: action,
            text = fromPayload?.get("text").textOrNull() ?: text,
            emotion = fromPayload?.get("emotion").textOrNull() ?: emotion,
            shouldContinueListening = (
                fromPayload?.get("should_continue_listening").textOrNull()
                    ?: shouldContinueListening?.toString()
                )?.toBooleanStrictOrNull(),
        )
    }

    private fun JsonElement?.textOrNull(): String? =
        (this as? JsonPrimitive)?.content?.takeIf { it != "null" }
}

/**
 * 服务端下发的 AI 决策字段（原始字符串，映射成领域模型由 ai 层负责）。
 */
data class AiResponsePayload(
    val action: String?,
    val text: String?,
    val emotion: String?,
    val shouldContinueListening: Boolean?,
)

data class TranscriptPayload(
    val text: String,
    val isFinal: Boolean,
    /** 服务端给的置信度；**没给就是 null**，不要默认成 0f（那会被当成「极低」）。 */
    val confidence: Float?,
    val startTimeMs: Long,
    val endTimeMs: Long,
)

data class WsErrorPayload(
    val code: String,
    val message: String,
)

/**
 * 服务端报的错**属于哪一层**。
 *
 * ## 为什么需要它
 *
 * 后端在**同一条 WebSocket** 上发所有事件（ASR / LLM / TTS 共用一个连接，
 * 见 `AppContainer` 里那三个 `Remote*Provider` 都拿着同一个 `webSocketClient`），
 * `error` 也不例外。而客户端有**三个**消费者各自订阅这条连接 ——
 * 每个看到 `error` 都会以为「那是在说我」。
 *
 * 实测的后果（2026-09-19 核对时发现）：后端发 `llm_unavailable`
 * （比如用户的 LLM 密钥填错了），`RemoteAsrProvider` 把它当成识别失败，
 * 于是界面上出现：
 * ```text
 * 上游模型服务返回 HTTP 401 —— 孩子说的话识别不出来，AI 也不会有回复。
 * 可以在「设置 → 语音识别」里换一条路试试
 * ```
 * **归因和出路都指错了方向** —— 真正要改的是「设置 → AI 供应商」里的密钥。
 * 这正是方案里那条：**归因 ≠ 出路，而且出路要指到具体的小节名**。
 *
 * ## 约定：`code` 的前缀表示归属
 *
 * ```text
 * asr_*  语音识别
 * llm_*  对话模型
 * tts_*  语音合成
 * ```
 * 后端那一侧由 `backend/test/protocol.test.js` 守着（每个 code 必须匹配这个前缀），
 * 所以这里的映射不会因为「后端加了个新 code」而静默失效。
 *
 * ⚠️ 认不出来的前缀返回 [Unknown] —— **宁可不说，也不要猜**。
 * 猜错的代价就是上面那种误导；而「一条指错方向的提示」比没有提示更坏，
 * 因为它会让用户去改一个没坏的地方。
 */
internal enum class ServerErrorOwner { Asr, Llm, Tts, Unknown }

/** 见 [ServerErrorOwner]。 */
internal fun ownerOf(errorCode: String): ServerErrorOwner = when {
    errorCode.startsWith("asr_") -> ServerErrorOwner.Asr
    errorCode.startsWith("llm_") -> ServerErrorOwner.Llm
    errorCode.startsWith("tts_") -> ServerErrorOwner.Tts
    else -> ServerErrorOwner.Unknown
}
