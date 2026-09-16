package io.github.rockbenben.kidsai.tts

import io.github.rockbenben.kidsai.audio.AudioFormat
import io.github.rockbenben.kidsai.util.EngineError
import io.github.rockbenben.kidsai.util.EngineException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/**
 * 客户端**直连**语音合成（`POST /v1/audio/speech`）。
 *
 * 用 MockWebServer 真跑 HTTP —— 要验的正是「请求体长什么样、
 * 收到的字节有没有按对的采样率解释」，那些东西替换掉 HTTP 层就看不见了。
 */
class DirectOpenAiTtsProviderTest {

    private lateinit var server: MockWebServer

    private val format = AudioFormat.PCM_16K_MONO

    /** 测试里不做真连接超时等待。 */
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // -----------------------------------------------------------------------
    // 工具
    // -----------------------------------------------------------------------

    private fun openAiConfig(
        endpoint: String = server.url("/v1/audio/speech").toString(),
        model: String = "gpt-4o-mini-tts",
    ) = TtsRuntimeConfig(
        providerId = "openai",
        endpoint = endpoint,
        model = model,
        apiKey = "sk-test",
        supportsSampleRate = false,
        pcmSampleRateHz = 24_000,
    )

    private fun siliconFlowConfig(
        endpoint: String = server.url("/v1/audio/speech").toString(),
        model: String = "FunAudioLLM/CosyVoice2-0.5B",
    ) = TtsRuntimeConfig(
        providerId = "siliconflow",
        endpoint = endpoint,
        model = model,
        apiKey = "sk-test",
        supportsSampleRate = true,
        pcmSampleRateHz = 16_000,
    )

    private fun provider(config: TtsRuntimeConfig?) =
        DirectOpenAiTtsProvider(configProvider = { config }, format = format, httpClient = httpClient)

    /** 一段有内容的 16-bit PCM（正弦波），这样重采样才有东西可插值。 */
    private fun pcm(sampleCount: Int, sampleRateHz: Int = 24_000): ByteArray {
        val out = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val value = (sin(2 * PI * 440.0 * i / sampleRateHz) * 12_000).toInt()
            out[i * 2] = (value and 0xFF).toByte()
            out[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun enqueueAudio(bytes: ByteArray, code: Int = 200) {
        server.enqueue(
            MockResponse()
                .setResponseCode(code)
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(bytes)),
        )
    }

    private fun collect(provider: DirectOpenAiTtsProvider, text: String = "你好呀") =
        runBlocking { provider.synthesize(text, null, 1.0f).toList() }

    // -----------------------------------------------------------------------
    // 请求体
    // -----------------------------------------------------------------------

    @Test
    fun `请求体带齐 model input voice response_format 与 speed`() {
        enqueueAudio(pcm(1_600))
        collect(provider(openAiConfig()), text = "今天天气真好")

        val body = server.takeRequest().body.readUtf8()

        assertTrue("缺少 model：$body", body.contains("\"model\":\"gpt-4o-mini-tts\""))
        assertTrue("缺少 input：$body", body.contains("\"input\":\"今天天气真好\""))
        assertTrue("缺少 response_format：$body", body.contains("\"response_format\":\"pcm\""))
        assertTrue("缺少 speed：$body", body.contains("\"speed\":1.00"))
        assertTrue(
            "没传音色时要用目录里的默认音色，而不是把 voice 留空 —— " +
                "留空在部分实现上等于「用动态音色」，声音完全不同：$body",
            body.contains("\"voice\":\"marin\""),
        )
    }

    @Test
    fun `OpenAI 那条不发 sample_rate —— 它没有这个参数`() {
        enqueueAudio(pcm(1_600))
        collect(provider(openAiConfig()))

        val body = server.takeRequest().body.readUtf8()
        assertFalse("OpenAI 会把未知字段当成请求不合法：$body", body.contains("sample_rate"))
    }

    @Test
    fun `SiliconFlow 那条要发 sample_rate 16000`() {
        enqueueAudio(pcm(1_600, sampleRateHz = 16_000))
        collect(provider(siliconFlowConfig()))

        val body = server.takeRequest().body.readUtf8()
        assertTrue(
            "能指定就要指定 —— 不指定的话默认 44100，得重采样，而且首块更晚：$body",
            body.contains("\"sample_rate\":16000"),
        )
    }

    @Test
    fun `音色带模型前缀时用传进来的那个值`() {
        enqueueAudio(pcm(1_600, sampleRateHz = 16_000))
        val p = provider(siliconFlowConfig(model = "fnlp/MOSS-TTSD-v0.5"))

        runBlocking { p.synthesize("你好", "fnlp/MOSS-TTSD-v0.5:alex", 1.0f).toList() }

        val body = server.takeRequest().body.readUtf8()
        assertTrue("实际是：$body", body.contains("\"voice\":\"fnlp/MOSS-TTSD-v0.5:alex\""))
    }

    @Test
    fun `裸音色名会补上当前模型的前缀`() {
        // 设置里存的是裸名字（`alex`），而 SiliconFlow 要的是 `模型名:音色名`。
        // 补前缀这件事必须发生在**这里**，因为它依赖当前模型 ——
        // 而模型是用户可覆盖的。
        enqueueAudio(pcm(1_600, sampleRateHz = 16_000))
        val p = provider(siliconFlowConfig(model = "fnlp/MOSS-TTSD-v0.5"))

        runBlocking { p.synthesize("你好", "alex", 1.0f).toList() }

        val body = server.takeRequest().body.readUtf8()
        assertTrue("实际是：$body", body.contains("\"voice\":\"fnlp/MOSS-TTSD-v0.5:alex\""))
    }

    @Test
    fun `换模型之后音色的前缀跟着换 —— 否则请求会 400 然后悄悄降级`() {
        enqueueAudio(pcm(1_600, sampleRateHz = 16_000))
        val p = provider(siliconFlowConfig(model = "fnlp/MOSS-TTSD-v0.5"))

        // 用户上次选的是 CosyVoice2 的 alex，设置里存的是裸名字 `alex`，
        // 所以这里传进来的就是 `alex`。要是存的是完整形式，前缀就会过期。
        runBlocking { p.synthesize("你好", "alex", 1.0f).toList() }

        val body = server.takeRequest().body.readUtf8()
        assertFalse(
            "前缀还停在旧模型上：$body",
            body.contains("CosyVoice2-0.5B:alex"),
        )
    }

    @Test
    fun `不需要音色的那家不发 voice 字段`() {
        enqueueAudio(pcm(1_600, sampleRateHz = 16_000))
        val custom = TtsRuntimeConfig(
            providerId = "custom",
            endpoint = server.url("/v1/audio/speech").toString(),
            model = "tts-1",
            apiKey = "",
            supportsSampleRate = true,
            pcmSampleRateHz = 16_000,
        )

        collect(provider(custom))

        val body = server.takeRequest().body.readUtf8()
        assertFalse("voice 为空串在部分实现上等于「用动态音色」：$body", body.contains("\"voice\""))
    }

    @Test
    fun `请求头带上密钥`() {
        enqueueAudio(pcm(1_600))
        collect(provider(openAiConfig()))

        assertEquals("Bearer sk-test", server.takeRequest().getHeader("authorization"))
    }

    @Test
    fun `请求发到配置里的地址上`() {
        enqueueAudio(pcm(1_600))
        collect(provider(openAiConfig()))

        assertEquals("/v1/audio/speech", server.takeRequest().path)
    }

    // -----------------------------------------------------------------------
    // 采样率：这是本项目最容易出错的一处
    // -----------------------------------------------------------------------

    @Test
    fun `24kHz 的音频会被重采样成 16kHz —— 否则声音会变调`() {
        // 2400 个采样（24kHz 下 100ms）→ 16kHz 下应当是 1600 个采样左右。
        val source = pcm(2_400, sampleRateHz = 24_000)
        enqueueAudio(source)

        val actual = collect(provider(openAiConfig())).flatten()

        assertFalse(
            "原样透传的话长度会是 ${source.size} —— 那样声音会快放、音调变高",
            actual.size == source.size,
        )
        // 分块重采样会在每块边界丢掉不到一个采样的时间，所以不要求逐字节等于
        // 「整段重采样」的结果（那要求分块方式完全一致，而分块由 socket 决定）。
        // 这里钉的是**比例对**：24k→16k 就是 2/3。
        val expected = source.size * 2 / 3
        assertTrue(
            "期望约 $expected 字节（2/3），实际 ${actual.size}",
            kotlin.math.abs(actual.size - expected) <= 4,
        )
    }

    @Test
    fun `已经是 16kHz 的音频不做任何改动`() {
        val source = pcm(1_600, sampleRateHz = 16_000)
        enqueueAudio(source)

        val actual = collect(provider(siliconFlowConfig())).flatten()

        assertTrue(
            "请求的就是 16kHz，重采样应当是恒等变换 —— 逐字节相同。" +
                "实际 ${actual.size} 字节，期望 ${source.size}",
            actual.contentEquals(source),
        )
    }

    @Test
    fun `音频是边收边发的，不会攒成一整段`() {
        // 一次性给 6400 字节（16kHz 下 200ms）。如果实现先把整段收完再发，
        // 就会出现一个 6400 字节的块 —— 那正是「首块延迟 = 整段合成时间」。
        val source = pcm(3_200, sampleRateHz = 16_000)
        enqueueAudio(source)

        val chunks = collect(provider(siliconFlowConfig()))

        assertTrue("至少要有一块", chunks.isNotEmpty())
        assertTrue(
            "每块不该超过 CHUNK_BYTES（${DirectOpenAiTtsProvider.CHUNK_BYTES}），" +
                "实际各块大小：${chunks.map { it.size }}",
            chunks.all { it.size <= DirectOpenAiTtsProvider.CHUNK_BYTES },
        )
        assertEquals("总字节数不能少", source.size, chunks.flatten().size)
    }

    /** 把流出来的块拼回一整段。 */
    private fun List<ByteArray>.flatten(): ByteArray =
        fold(ByteArray(0)) { acc, bytes -> acc + bytes }

    // -----------------------------------------------------------------------
    // 失败路径：必须抛出来，让引擎降级
    // -----------------------------------------------------------------------

    @Test
    fun `HTTP 报错时抛出可恢复异常，而不是安静地返回空流`() {
        // 安静返回空流的话，引擎会以为「合成成功但没内容」，
        // 而孩子那边是**一点声音都没有**，也没有降级到本机。
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"bad key"}"""))

        assertThrows(EngineException::class.java) {
            collect(provider(openAiConfig()))
        }
    }

    /**
     * 状态码要映射成**有排查方向**的错误类型。
     *
     * 不映射的话所有失败都是 `TtsFailed`，而引擎把它压成一句 `TtsFailed`
     * 放进降级横幅 —— 用户看到「云端语音用不了」，但完全不知道是
     * 密钥错了（401）、模型名错了（404）还是额度用完了（429）。
     * 而这三件的处理方式完全不同。
     */
    @Test
    fun `401 与 403 报成「密钥不对」`() {
        for (code in listOf(401, 403)) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("nope"))
            val thrown = assertThrows(EngineException::class.java) {
                collect(provider(openAiConfig()))
            }
            assertEquals(
                "HTTP $code 应当报 AuthFailed，实际 ${thrown.error}",
                EngineError.AuthFailed,
                thrown.error,
            )
        }
    }

    @Test
    fun `429 报成「额度用完或太频繁」`() {
        server.enqueue(MockResponse().setResponseCode(429).setBody("slow down"))

        val thrown = assertThrows(EngineException::class.java) {
            collect(provider(openAiConfig()))
        }
        assertEquals(EngineError.QuotaExceeded, thrown.error)
    }

    @Test
    fun `其他状态码（比如模型名写错）报成通用的合成失败`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("model not found"))

        val thrown = assertThrows(EngineException::class.java) {
            collect(provider(openAiConfig()))
        }
        assertEquals(EngineError.TtsFailed, thrown.error)
    }

    @Test
    fun `响应成功但一个字节都没有时也算失败`() {
        enqueueAudio(ByteArray(0))

        assertThrows(EngineException::class.java) {
            collect(provider(openAiConfig()))
        }
    }

    @Test
    fun `配置不完整时直接失败，不发请求`() {
        val p = provider(openAiConfig(endpoint = ""))

        assertThrows(EngineException::class.java) { collect(p) }
        assertEquals("不该发出任何请求", 0, server.requestCount)
    }

    // -----------------------------------------------------------------------
    // isAvailable：它决定引擎会不会选这条路
    // -----------------------------------------------------------------------

    @Test
    fun `没配好时 isAvailable 为 false —— 引擎据此直接走本机，不浪费一个往返`() {
        assertFalse(provider(null).isAvailable)
        assertFalse(provider(openAiConfig(endpoint = "")).isAvailable)
        assertFalse(provider(openAiConfig().copy(apiKey = "")).isAvailable)
        assertTrue(provider(openAiConfig()).isAvailable)
    }

    @Test
    fun `名字里带上模型名 —— 用户改了模型要看得出来`() {
        val p = provider(openAiConfig(model = "tts-1-hd"))
        assertTrue("实际是：${p.name}", p.name.contains("tts-1-hd"))
        assertTrue("没配置时也要说清楚", provider(null).name.contains("unconfigured"))
    }

    @Test
    fun `kind 是 DIRECT —— 设置页据此把它和自建后端分开`() {
        assertEquals(TtsProviderKind.DIRECT, provider(openAiConfig()).kind)
    }
}
