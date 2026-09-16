package io.github.rockbenben.kidsai.network

import io.github.rockbenben.kidsai.audio.AudioFormat
import org.junit.Assert.assertEquals

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WebSocket 协议编解码（方案 §39 / §40 / §41）。
 *
 * 这层错了会非常难排查：现象是「后端明明发了结果，App 却一直没反应」。
 * 所以每一种消息都要有用例兜住，尤其是「收到看不懂的东西不能崩」。
 */
class MessageProtocolTest {

    private val format = AudioFormat.PCM_16K_MONO

    // -----------------------------------------------------------------------
    // 基本编解码
    // -----------------------------------------------------------------------

    @Test
    fun `基本字段可以往返`() {
        val envelope = WsEnvelope(
            type = MessageType.SPEECH_PARTIAL,
            sessionId = "session_20260917_a1b2c3d4",
            seq = 7,
            timestamp = 1_700_000_000_000,
            text = "我今天在学校",
        )

        val decoded = WsCodec.decode(WsCodec.encode(envelope))

        assertEquals(envelope, decoded)
    }

    @Test
    fun `未赋值的字段不会被写成 null`() {
        // 语音链路对带宽敏感：不该把一堆 "text":null 发出去。
        val json = WsCodec.encode(WsEnvelope(type = MessageType.SESSION_START, sessionId = "s1"))

        assertTrue("应包含 type：$json", json.contains("\"type\":\"session.start\""))
        assertTrue("应包含 sessionId：$json", json.contains("\"sessionId\":\"s1\""))
        assertTrue("不应写出 null 值：$json", !json.contains(":null"))

        val decoded = WsCodec.decode(json)!!
        assertEquals("s1", decoded.sessionId)
        assertNull(decoded.text)
    }

    @Test
    fun `未知字段不会导致解析失败`() {
        // 后端先上线新字段时，旧客户端必须能继续工作
        val json = """
            {"type":"speech.partial","sessionId":"s1","text":"你好","brandNewField":123}
        """.trimIndent()

        val decoded = WsCodec.decode(json)

        assertNotNull(decoded)
        assertEquals("你好", decoded!!.text)
    }

    @Test
    fun `坏消息返回 null 而不是抛异常`() {
        assertNull(WsCodec.decode("这不是 JSON"))
        assertNull(WsCodec.decode(""))
        assertNull(WsCodec.decode("""{"noTypeField":true}"""))
        assertNull(WsCodec.decode("""{"type":123}"""))
    }

    // -----------------------------------------------------------------------
    // 客户端上行
    // -----------------------------------------------------------------------

    @Test
    fun `session_start 与 session_stop 的 type 正确`() {
        assertEquals(MessageType.SESSION_START, WsCodec.sessionStart("s1").type)
        assertEquals(MessageType.SESSION_STOP, WsCodec.sessionStop("s1").type)
    }

    @Test
    fun `audio_start 会声明音频格式`() {
        val envelope = WsCodec.audioStart("s1", format, seq = 3)

        assertEquals(MessageType.AUDIO_START, envelope.type)
        assertEquals(3L, envelope.seq)
        assertEquals(16_000, envelope.sampleRateHz)
        assertEquals(1, envelope.channels)
        assertEquals("pcm_s16le", envelope.encoding)
    }

    @Test
    fun `audio_end 带 seq`() {
        val envelope = WsCodec.audioEnd("s1", seq = 9)

        assertEquals(MessageType.AUDIO_END, envelope.type)
        assertEquals(9L, envelope.seq)
    }

    @Test
    fun `刻意不实现 turn_waiting —— 它是「不该做的事」的守卫`() {
        // 方案 §39 的事件列表里有 turn.waiting，但两端都**刻意不实现**。
        //
        // 它的语义是「我还没说完，你先别急」，而那正是「什么时候该 AI 开口」
        // 这个判断的一部分 —— 方案 §2.1 把这件事整个放在客户端，
        // 服务端不参与（§107：服务端不试图判断 turn 边界）。
        //
        // 一旦把 turn 状态也发给服务端，这个核心判断就被分裂到两个地方，
        // 结果是两边都改不动（§109 说这才是产品真正的竞争力）。
        //
        // 这条断言的存在意义：把这个**取舍**钉住。
        // 只写注释的话，将来有人「顺手补上」一个类型不会有任何东西报警。
        //
        // 必须用反射把常量真的枚举出来。曾经写成「硬编码一个类型列表，
        // 断言 turn.waiting 不在里面」—— 那是**恒真**的：真加了常量，
        // 硬编码的列表也不会包含它。看起来像守卫，其实什么都没守。
        val declaredTypes = MessageType::class.java.declaredFields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .filter { it.type == String::class.java }
            .map { it.get(null) as String }
            .toList()

        assertTrue(
            "反射没取到任何常量，这条断言就没意义了（Kotlin 的 const val 应编译成静态字段）",
            declaredTypes.size >= 20,
        )
        assertFalse(
            "turn.waiting 是刻意不实现的，理由见 MessageType 的注释；" +
                "实际常量：$declaredTypes",
            declaredTypes.contains("turn.waiting"),
        )
    }

    // -----------------------------------------------------------------------
    // 服务端下行
    // -----------------------------------------------------------------------

    @Test
    fun `speech_partial 解析成非最终结果`() {
        val payload = WsCodec.parseTranscript(
            WsEnvelope(type = MessageType.SPEECH_PARTIAL, text = "我今天在", confidence = 0.62f),
        )

        assertNotNull(payload)
        assertEquals("我今天在", payload!!.text)
        assertEquals(false, payload.isFinal)
        val confidence = payload.confidence
        assertNotNull("服务端给了置信度就该原样传下来", confidence)
        assertEquals(0.62f, confidence!!, 0.0001f)
    }

    @Test
    fun `speech_final 解析成最终结果`() {
        val payload = WsCodec.parseTranscript(
            WsEnvelope(type = MessageType.SPEECH_FINAL, text = "我今天在学校", confidence = 0.91f),
        )

        assertNotNull(payload)
        assertEquals(true, payload!!.isFinal)
    }

    @Test
    fun `显式 isFinal 优先于 type`() {
        // 后端有可能用 speech.partial 下发带 isFinal=true 的补丁，以显式字段为准
        val payload = WsCodec.parseTranscript(
            WsEnvelope(type = MessageType.SPEECH_PARTIAL, text = "结束", isFinal = true),
        )

        assertEquals(true, payload!!.isFinal)
    }

    @Test
    fun `非识别类消息不会被当成 transcript`() {
        assertNull(WsCodec.parseTranscript(WsEnvelope(type = MessageType.SESSION_STARTED)))
        assertNull(WsCodec.parseTranscript(WsEnvelope(type = MessageType.AI_RESPONSE, text = "你好")))
        assertNull(WsCodec.parseTranscript(WsEnvelope(type = MessageType.SPEECH_PARTIAL)))
    }

    @Test
    fun `error 消息解析出 code 与 message`() {
        val error = WsCodec.parseError(
            WsEnvelope(type = MessageType.ERROR, code = "asr_unavailable", message = "识别服务不可用"),
        )

        assertNotNull(error)
        assertEquals("asr_unavailable", error!!.code)
        assertEquals("识别服务不可用", error.message)
    }

    @Test
    fun `error 缺字段时给出兜底值`() {
        val error = WsCodec.parseError(WsEnvelope(type = MessageType.ERROR))

        assertEquals("unknown", error!!.code)
        assertEquals("unknown error", error.message)
    }

    @Test
    fun `非 error 消息不会被当成错误`() {
        assertNull(WsCodec.parseError(WsEnvelope(type = MessageType.SPEECH_FINAL, text = "你好")))
    }

    @Test
    fun `时间戳字段可以往返`() {
        val payload = WsCodec.parseTranscript(
            WsEnvelope(
                type = MessageType.SPEECH_FINAL,
                text = "你好",
                startTimeMs = 120,
                endTimeMs = 980,
            ),
        )

        assertEquals(120L, payload!!.startTimeMs)
        assertEquals(980L, payload.endTimeMs)
    }

    // -----------------------------------------------------------------------
    // 服务端报错的**归属**
    // -----------------------------------------------------------------------

    @Test
    fun `报错的 code 前缀决定它属于哪一层`() {
        // 三个 `Remote*Provider`（ASR / LLM / TTS）共用同一条 WebSocket，
        // 所以「这条报错是在说谁」只能由 code 回答。
        assertEquals(ServerErrorOwner.Asr, ownerOf("asr_unavailable"))
        assertEquals(ServerErrorOwner.Llm, ownerOf("llm_unavailable"))
        assertEquals(ServerErrorOwner.Tts, ownerOf("tts_failed"))
    }

    @Test
    fun `认不出来的前缀算「不知道」，而不是猜一个`() {
        // ⚠️ 猜错的代价是**把用户指去改一个没坏的地方** ——
        // 实测过：`llm_unavailable` 被当成识别失败，界面提示
        // 「孩子说的话识别不出来，可以在「设置 → 语音识别」里换一条路试试」。
        // 「一条指错方向的提示」比没有提示更坏。
        assertEquals(ServerErrorOwner.Unknown, ownerOf("session_expired"))
        assertEquals(ServerErrorOwner.Unknown, ownerOf(""))
        assertEquals(ServerErrorOwner.Unknown, ownerOf("asr"))
        assertEquals(ServerErrorOwner.Unknown, ownerOf("ASR_UNAVAILABLE"))
    }
}
