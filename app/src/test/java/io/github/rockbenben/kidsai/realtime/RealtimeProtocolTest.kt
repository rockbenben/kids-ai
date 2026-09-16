package io.github.rockbenben.kidsai.realtime

import io.github.rockbenben.kidsai.realtime.RealtimeProtocol.ServerEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 实时语音协议的编解码。
 *
 * 这一层是**纯函数**，所以能完全离线测。它值得测是因为：
 * 协议错一格在真机上的表现是「连上了，但一句话都不回」——
 * 没有任何报错，只有沉默，而那是最难查的一类问题。
 */
class RealtimeProtocolTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun sessionConfig() = RealtimeProtocol.SessionConfig(
        model = "gpt-realtime-2.1",
        instructions = "你是小伙伴。",
        voice = "marin",
    )

    // -----------------------------------------------------------------------
    // 客户端 → 服务端
    // -----------------------------------------------------------------------

    @Test
    fun `session_update 带上模型、提示词、音色与采样率`() {
        val obj = json.parseToJsonElement(
            RealtimeProtocol.encodeSessionUpdate(sessionConfig()),
        ).jsonObject

        assertEquals("session.update", obj["type"]?.jsonPrimitive?.content)

        val session = obj["session"]!!.jsonObject
        assertEquals("gpt-realtime-2.1", session["model"]?.jsonPrimitive?.content)
        assertEquals("你是小伙伴。", session["instructions"]?.jsonPrimitive?.content)

        val audio = session["audio"]!!.jsonObject
        assertEquals("marin", audio["output"]!!.jsonObject["voice"]?.jsonPrimitive?.content)
        assertEquals(
            "24000",
            audio["input"]!!.jsonObject["format"]!!.jsonObject["rate"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `session_update 打开服务端 VAD —— 这是「快」的关键`() {
        // ⚠️ 这一条是整件事的要点，不是可选装饰。
        //
        // 没有它的话，服务端不知道「什么时候算说完」，得靠客户端攒够静音再
        // 手动 commit —— 那又回到了批式那套（也就是现在慢的根源）。
        val obj = json.parseToJsonElement(
            RealtimeProtocol.encodeSessionUpdate(sessionConfig()),
        ).jsonObject

        val turnDetection = obj["session"]!!.jsonObject["audio"]!!.jsonObject["input"]!!
            .jsonObject["turn_detection"]

        assertNotNull("必须打开服务端 VAD，否则轮次边界又回到客户端攒静音", turnDetection)
        assertEquals("semantic_vad", turnDetection!!.jsonObject["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `上行音频是 Base64 的裸 PCM，不能带 WAV 头`() {
        // 加了 WAV 头的话，服务端会把头那几个字节也当音频解出一段噪声 ——
        // 表现是「识别结果开头总是多几个字」，而每段音频本身都是对的。
        val pcm = ByteArray(64) { it.toByte() }

        val obj = json.parseToJsonElement(RealtimeProtocol.encodeAudioAppend(pcm)).jsonObject

        assertEquals("input_audio_buffer.append", obj["type"]?.jsonPrimitive?.content)

        val decoded = Base64.getDecoder().decode(obj["audio"]!!.jsonPrimitive.content)
        assertTrue("解出来必须是原始字节", pcm.contentEquals(decoded))
        assertFalse(
            "不能是 RIFF/WAVE（那说明把 WAV 头也塞进去了）",
            decoded.size >= 4 && String(decoded, 0, 4, Charsets.US_ASCII) == "RIFF",
        )
    }

    @Test
    fun `打断时告诉服务端孩子只听到哪里`() {
        val obj = json.parseToJsonElement(
            RealtimeProtocol.encodeTruncate(itemId = "item_1234", audioEndMs = 1_500),
        ).jsonObject

        assertEquals("conversation.item.truncate", obj["type"]?.jsonPrimitive?.content)
        assertEquals("item_1234", obj["item_id"]?.jsonPrimitive?.content)
        assertEquals("1500", obj["audio_end_ms"]?.jsonPrimitive?.content)
    }

    @Test
    fun `可以主动取消进行中的回复`() {
        val obj = json.parseToJsonElement(RealtimeProtocol.encodeResponseCancel()).jsonObject
        assertEquals("response.cancel", obj["type"]?.jsonPrimitive?.content)
    }

    // -----------------------------------------------------------------------
    // 服务端 → 客户端
    // -----------------------------------------------------------------------

    @Test
    fun `解析会话就绪`() {
        assertEquals(ServerEvent.SessionReady, RealtimeProtocol.decode("""{"type":"session.created"}"""))
        assertEquals(
            "session.updated 也要认（改配置之后会收到它）",
            ServerEvent.SessionReady,
            RealtimeProtocol.decode("""{"type":"session.updated"}"""),
        )
    }

    @Test
    fun `解析服务端 VAD 的两个事件`() {
        // speech_started 就是**打断信号**：服务端自己会取消进行中的回复，
        // 客户端要立刻停播并记下「播到哪了」。
        assertEquals(
            ServerEvent.SpeechStarted,
            RealtimeProtocol.decode("""{"type":"input_audio_buffer.speech_started"}"""),
        )
        assertEquals(
            ServerEvent.SpeechStopped,
            RealtimeProtocol.decode("""{"type":"input_audio_buffer.speech_stopped"}"""),
        )
    }

    @Test
    fun `音频 delta 会解成原始 PCM`() {
        val pcm = ByteArray(32) { (it * 3).toByte() }
        val base64 = Base64.getEncoder().encodeToString(pcm)

        val event = RealtimeProtocol.decode(
            """{"type":"response.output_audio.delta","delta":"$base64"}""",
        )

        assertTrue("实际 $event", event is ServerEvent.AudioDelta)
        assertTrue(pcm.contentEquals((event as ServerEvent.AudioDelta).pcm))
    }

    @Test
    fun `音频 delta 的两代名字都认`() {
        // ⚠️ 官方换过一次命名（response.audio.delta → response.output_audio.delta），
        // 新旧都还在用。只认一边的话，换一家或换一个 API 版本就整条路不通，
        // 而报错信息只会是「没有音频」。
        val base64 = Base64.getEncoder().encodeToString(ByteArray(8))

        val old = RealtimeProtocol.decode("""{"type":"response.audio.delta","delta":"$base64"}""")
        val new = RealtimeProtocol.decode("""{"type":"response.output_audio.delta","delta":"$base64"}""")

        assertTrue("旧名字也要认：$old", old is ServerEvent.AudioDelta)
        assertTrue("新名字也要认：$new", new is ServerEvent.AudioDelta)
    }

    @Test
    fun `转写 delta 的两代名字都认`() {
        val old = RealtimeProtocol.decode(
            """{"type":"response.audio_transcript.delta","delta":"你好"}""",
        )
        val new = RealtimeProtocol.decode(
            """{"type":"response.output_audio_transcript.delta","delta":"你好"}""",
        )

        assertEquals(ServerEvent.OutputTranscriptDelta("你好"), old)
        assertEquals(ServerEvent.OutputTranscriptDelta("你好"), new)
    }

    @Test
    fun `取消事件的两代拼法都认`() {
        // 英式 cancelled / 美式 canceled —— 两种都在真实流量里出现过。
        assertEquals(
            ServerEvent.ResponseCancelled,
            RealtimeProtocol.decode("""{"type":"response.cancelled"}"""),
        )
        assertEquals(
            ServerEvent.ResponseCancelled,
            RealtimeProtocol.decode("""{"type":"response.canceled"}"""),
        )
    }

    @Test
    fun `解析孩子说了什么`() {
        val event = RealtimeProtocol.decode(
            """{"type":"conversation.item.input_audio_transcription.completed","transcript":"恐龙是什么"}""",
        )
        assertEquals(ServerEvent.InputTranscriptDone("恐龙是什么"), event)
    }

    @Test
    fun `解析输出项 id —— 打断时要用它发 truncate`() {
        val event = RealtimeProtocol.decode(
            """{"type":"response.output_item.added","item":{"id":"item_abc"}}""",
        )
        assertEquals(ServerEvent.OutputItemStarted("item_abc"), event)
    }

    @Test
    fun `解析回复结束与报错`() {
        assertEquals(ServerEvent.ResponseDone, RealtimeProtocol.decode("""{"type":"response.done"}"""))

        val failure = RealtimeProtocol.decode(
            """{"type":"error","error":{"message":"Invalid API key"}}""",
        )
        assertEquals(ServerEvent.Failure("Invalid API key"), failure)
    }

// -----------------------------------------------------------------------
    // 两家的字段风格不同（2026-09-18 核对文档时发现）
    // -----------------------------------------------------------------------

    @Test
    fun `OpenAI 风格的音频格式是 audio_pcm 加 rate`() {
        val obj = json.parseToJsonElement(
            RealtimeProtocol.encodeSessionUpdate(sessionConfig()),
        ).jsonObject

        val format = obj["session"]!!.jsonObject["audio"]!!.jsonObject["input"]!!
            .jsonObject["format"]!!.jsonObject

        assertEquals("audio/pcm", format["type"]?.jsonPrimitive?.content)
        assertEquals("24000", format["rate"]?.jsonPrimitive?.content)
    }

    @Test
    fun `Qwen-Omni 风格的音频格式是 pcm 加 sample_rate`() {
        // ⚠️ 「OpenAI 兼容」在这里**不等于字段一样**。
        // 把 OpenAI 那套发给 Qwen 的话，最坏情况是会话配置被拒 ——
        // 而表现是「连上了但一句话都不回」。
        val config = sessionConfig().copy(flavor = RealtimeProtocol.Flavor.DASHSCOPE)

        val obj = json.parseToJsonElement(RealtimeProtocol.encodeSessionUpdate(config)).jsonObject
        val format = obj["session"]!!.jsonObject["audio"]!!.jsonObject["input"]!!
            .jsonObject["format"]!!.jsonObject

        assertEquals("pcm", format["type"]?.jsonPrimitive?.content)
        assertEquals("24000", format["sample_rate"]?.jsonPrimitive?.content)
        assertNull("不该带 OpenAI 那个 rate 字段", format["rate"])
    }

    @Test
    fun `音色为空时不发这个字段，而不是发一个空字符串`() {
        // Qwen-Omni 的音色名清单没有公开 —— 留空让服务端用默认值。
        // 发空字符串的话，严格一点的服务端会报「参数不合法」，
        // 而错误信息指不到音色上。
        val config = sessionConfig().copy(voice = "")

        val obj = json.parseToJsonElement(RealtimeProtocol.encodeSessionUpdate(config)).jsonObject
        val output = obj["session"]!!.jsonObject["audio"]!!.jsonObject["output"]!!.jsonObject

        assertNull("实际 $output", output["voice"])
    }

    @Test
    fun `两代事件名 —— Qwen-Omni 用的正是旧的那一代`() {
        // 2026-09-18 核对 DashScope 文档时确认：它的服务端音频事件是
        // `response.audio.delta`（旧名）。这个「两代都认」的决定当场派上用场。
        val base64 = Base64.getEncoder().encodeToString(ByteArray(4))
        val event = RealtimeProtocol.decode(
            """{"type":"response.audio.delta","delta":"$base64"}""",
        )
        assertTrue("Qwen-Omni 用的就是这个名字：$event", event is ServerEvent.AudioDelta)
    }

    // -----------------------------------------------------------------------
    // 容错：一条坏消息不该把整场对话打断
    // -----------------------------------------------------------------------

    @Test
    fun `不认识的事件落到 Unknown，而不是抛异常`() {
        // ⚠️ 协议会**加新事件**。把不认识的事件当错误处理的话，
        // 服务端加一个字段，整个 App 就哑了。
        val event = RealtimeProtocol.decode("""{"type":"rate_limits.updated"}""")
        assertEquals(ServerEvent.Unknown("rate_limits.updated"), event)
    }

    @Test
    fun `坏 JSON 返回 null，而不是抛异常`() {
        assertNull(RealtimeProtocol.decode("这不是 JSON"))
        assertNull(RealtimeProtocol.decode(""))
        assertNull("没有 type 字段的 JSON 也当无效", RealtimeProtocol.decode("""{"foo":1}"""))
    }

    @Test
    fun `坏 Base64 的音频 delta 落到 Unknown，而不是抛异常`() {
        val event = RealtimeProtocol.decode(
            """{"type":"response.output_audio.delta","delta":"!!!不是 base64!!!"}""",
        )
        assertEquals(ServerEvent.Unknown("response.output_audio.delta"), event)
    }

    @Test
    fun `AudioDelta 的比较是按内容，不是按引用`() {
        // data class 里放 ByteArray 的经典坑：不手写 equals 的话比较的是引用，
        // 于是「同一个音频」在测试里判不相等 —— 而失败信息看起来像解析错了。
        val a = RealtimeProtocol.decode(
            """{"type":"response.output_audio.delta","delta":"${Base64.getEncoder().encodeToString(ByteArray(4))}"}""",
        )
        val b = RealtimeProtocol.decode(
            """{"type":"response.output_audio.delta","delta":"${Base64.getEncoder().encodeToString(ByteArray(4))}"}""",
        )

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun `日志描述里不带音频内容`() {
        // 调试日志会被复制出去贴给别人。音频内容（哪怕只是长度）不该出现在里面，
        // 长度可以，内容不行 —— 而这里连长度都只给字节数，不给 base64。
        val pcm = ByteArray(1024) { 7 }
        val event = ServerEvent.AudioDelta(pcm)

        val described = RealtimeProtocol.describe(event)

        assertEquals("AudioDelta(1024B)", described)
        assertFalse("不能把 base64 写进日志", described.contains(Base64.getEncoder().encodeToString(pcm)))
    }
}
