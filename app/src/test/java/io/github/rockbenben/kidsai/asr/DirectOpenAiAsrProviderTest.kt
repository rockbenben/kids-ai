package io.github.rockbenben.kidsai.asr

import io.github.rockbenben.kidsai.audio.AudioFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 客户端**直连**语音转写。
 *
 * 用 MockWebServer 真跑 HTTP —— 要验的正是「请求体长什么样、WAV 头写对没有、
 * 静音有没有被拦住」，那些东西替换掉 HTTP 层就看不见了。
 */
class DirectOpenAiAsrProviderTest {

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope

    private val format = AudioFormat.PCM_16K_MONO

    /**
     * 收到的识别结果。
     *
     * ⚠️ 必须**在触发之前**开始收集，而且订阅要用 UNDISPATCHED。
     *
     * `results()` 是 `replay = 0` 的 SharedFlow：结果发出来时如果还没有订阅者，
     * 它就丢了。第一版是在 `endUtterance()` 之后才订阅的 —— 靠「网络往返
     * 刚好比订阅慢」侥幸通过，机器一忙就偶发失败。
     *
     * 这与引擎里那条纪律是同一件事：**订阅 SharedFlow 必须同步完成**。
     */
    private val received = java.util.concurrent.CopyOnWriteArrayList<AsrResult>()

    private fun startCollecting(p: AsrProvider) {
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            p.results().collect { received += it }
        }
    }

    /** 等一个满足条件的结果。用轮询而不是睡固定时长。 */
    private suspend fun awaitResult(
        timeoutMs: Long = 5_000,
        predicate: (AsrResult) -> Boolean = { true },
    ): AsrResult? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            received.firstOrNull(predicate)?.let { return it }
            delay(20)
        }
        return null
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        server.shutdown()
        scope.cancel()
    }

    /** 造一段有能量的人声。 */
    private fun speech(ms: Long, amplitude: Double = 0.3): ByteArray {
        val samples = (format.sampleRateHz.toLong() * ms / 1_000L).toInt()
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = kotlin.math.sin(2 * Math.PI * 300 * i / format.sampleRateHz) * amplitude
            val s = (v * 32767).toInt().toShort()
            out[i * 2] = (s.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun silent(ms: Long): ByteArray = ByteArray((format.sampleRateHz.toLong() * ms / 1_000L).toInt() * 2)

    private fun config(
        apiKey: String = "sk-test",
        supportsLanguageParam: Boolean = true,
        providerId: String = "siliconflow",
    ) = AsrRuntimeConfig(
        providerId = providerId,
        endpoint = server.url("/v1/audio/transcriptions").toString(),
        model = "FunAudioLLM/SenseVoiceSmall",
        apiKey = apiKey,
        supportsLanguageParam = supportsLanguageParam,
    )

    private fun provider(
        cfg: AsrRuntimeConfig?,
        interimIntervalMs: Long = 0,
    ) = DirectOpenAiAsrProvider(
        configProvider = { cfg },
        format = format,
        scope = scope,
        interimIntervalMs = interimIntervalMs,
    )

    private fun okResponse(text: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("content-type", "application/json")
        .setBody("""{"text":"$text"}""")

    // -----------------------------------------------------------------------
    // 配置
    // -----------------------------------------------------------------------

    @Test
    fun `没配置时状态是 NotConfigured，且不发请求`() = runBlocking {
        val p = provider(null)
        startCollecting(p)
        p.open("s1")

        assertEquals(AsrState.NotConfigured, p.state.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `要密钥的供应商没填密钥时也是 NotConfigured`() = runBlocking {
        val p = provider(config(apiKey = ""))
        startCollecting(p)
        p.open("s1")

        assertEquals(AsrState.NotConfigured, p.state.value)
    }

    @Test
    fun `本地 Whisper 不需要密钥，配好地址就能用`() = runBlocking {
        val p = provider(config(apiKey = "", providerId = "custom"))
        startCollecting(p)
        p.open("s1")

        assertEquals(AsrState.Ready, p.state.value)
    }

    @Test
    fun `配好了状态就是 Ready`() = runBlocking {
        val p = provider(config())
        startCollecting(p)
        p.open("s1")

        assertEquals(AsrState.Ready, p.state.value)
    }

    // -----------------------------------------------------------------------
    // 正常一轮
    // -----------------------------------------------------------------------

    @Test
    fun `送一段人声，endUtterance 会拿到最终结果`() = runBlocking {
        server.enqueue(okResponse("爸爸今天给我买了一个奥特曼"))
        val p = provider(config())
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()

        val result = awaitResult { it.isFinal }

        assertNotNull("应当拿到识别结果", result)
        assertEquals("爸爸今天给我买了一个奥特曼", result!!.text)
        assertTrue("必须是 final", result.isFinal)
    }

    @Test
    fun `上传的是合法的 WAV，采样率与 AudioFormat 一致`() = runBlocking {
        // 这是真实会踩的坑：WAV 头写错时接口**不报错**，
        // 只是返回一段毫不相干的文字。所以逐字段核对。
        server.enqueue(okResponse("你好"))
        val p = provider(config())
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()
        awaitResult { it.isFinal }

        // ⚠️ 必须读**原始字节**。先 readUtf8() 再从字符串里抠二进制是有损的 ——
        // 第一版就是这么写的，采样率读出来是 15935 而不是 16000
        // （UTF-8 解码把二进制吃掉了），而失败信息看起来像是实现写错了。
        val raw = server.takeRequest().body.readByteArray()

        // 在**整段字节**里找这些字段。不能只看开头那几百字节 ——
        // multipart 里 file 那一项排在前面，而 WAV 数据有十几 KB，
        // 所以 model / language 出现在很靠后的位置。
        assertTrue("必须是 multipart", indexOfAscii(raw, "name=\"file\"") > 0)
        assertTrue("文件名要是 .wav", indexOfAscii(raw, "utterance.wav") > 0)
        assertTrue("要带 model 字段", indexOfAscii(raw, "FunAudioLLM/SenseVoiceSmall") > 0)
        assertTrue("要带 language 字段", indexOfAscii(raw, "name=\"language\"") > 0)

        // 在原始字节里找 "RIFF"
        val riffAt = indexOfAscii(raw, "RIFF")
        assertTrue("请求体里应当有 RIFF 头", riffAt > 0)

        assertEquals("WAVE", String(raw, riffAt + 8, 4, Charsets.US_ASCII))
        assertEquals("采样率", 16_000, intAt(raw, riffAt + 24))
        assertEquals("单声道", 1, shortAt(raw, riffAt + 22))
        assertEquals("位深", 16, shortAt(raw, riffAt + 34))
    }


    @Test
    fun `文档里没有 language 的那家就不发这个字段`() = runBlocking {
        // ## 为什么这条必须存在
        //
        // 2026-09-18 核对官方文档时发现：SiliconFlow 的转写接口
        // **只文档化了 `file` 与 `model`**（OpenAI 与 Groq 都有 language）。
        //
        // 给它发一个没声明的字段，最坏情况是 400 —— 而表现是
        // **每一次识别都失败**（失败时返回 null），用户看到的是
        // 「孩子说了话，一个字都没识别出来」，与「麦克风坏了」「模型名不对」
        // 长得一模一样，而日志里只有一行 HTTP 400。
        //
        // 规则：**只发文档里写了的字段**。少一个参数顶多准确率差一点，
        // 发错字段是整条路不通。
        val p = provider(config(providerId = "siliconflow", supportsLanguageParam = false))

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()
        awaitResult { it.isFinal }

        val raw = server.takeRequest().body.readByteArray()
        assertTrue("file 与 model 还是要发", indexOfAscii(raw, "name=\"file\"") > 0)
        assertTrue(indexOfAscii(raw, "FunAudioLLM/SenseVoiceSmall") > 0)
        assertEquals(
            "这家没有文档化 language，就不该发它",
            -1,
            indexOfAscii(raw, "name=\"language\""),
        )
    }

    @Test
    fun `请求头带 Bearer 密钥`() = runBlocking {
        server.enqueue(okResponse("你好"))
        val p = provider(config())
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()
        awaitResult { it.isFinal }

        assertEquals("Bearer sk-test", server.takeRequest().getHeader("authorization"))
    }

    @Test
    fun `密钥首尾的空格会被自动去掉`() = runBlocking {
        server.enqueue(okResponse("你好"))
        val p = provider(config(apiKey = "  sk-abc  "))
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()
        awaitResult { it.isFinal }

        assertEquals("Bearer sk-abc", server.takeRequest().getHeader("authorization"))
    }

    @Test
    fun `纯文本响应也能认 —— 少数自建 Whisper server 不返回 JSON`() = runBlocking {
        // 只认 JSON 的话，自建那条路会「一直没反应」而看不出原因。
        server.enqueue(MockResponse().setResponseCode(200).setBody("今天天气真好"))
        val p = provider(config(apiKey = "", providerId = "custom"))
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()

        val result = awaitResult { it.isFinal }
        assertEquals("今天天气真好", result?.text)
    }

    // -----------------------------------------------------------------------
    // 两道本地过滤
    // -----------------------------------------------------------------------

    @Test
    fun `静音不送转写 —— 模型会对静音「编」出内容`() = runBlocking {
        val p = provider(config())
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(silent(1000))
        p.endUtterance()

        delay(300)
        assertEquals("静音不该产生任何请求", 0, server.requestCount)
    }

    @Test
    fun `太短的音频不送转写`() = runBlocking {
        val p = provider(config())
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(100)) // < minDurationMs(300)
        p.endUtterance()

        delay(300)
        assertEquals("太短的不该产生请求", 0, server.requestCount)
    }

    @Test
    fun `空的一段不会崩，也不发请求`() = runBlocking {
        val p = provider(config())
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.endUtterance()

        delay(200)
        assertEquals(0, server.requestCount)
    }

    // -----------------------------------------------------------------------
    // 错误路径
    // -----------------------------------------------------------------------

    @Test
    fun `接口报错时不发结果，也不抛异常`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("rate limited"))
        val p = provider(config())
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()

        delay(400)
        assertNull("失败时不该产出结果 —— 上层会当作「这一段没有文本」", awaitResult(200))
    }

    @Test
    fun `返回空文本时当作没有内容`() = runBlocking {
        server.enqueue(okResponse("   "))
        val p = provider(config())
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()

        delay(400)
        assertNull(awaitResult(200))
    }

    @Test
    fun `地址不合法时不崩，只是没有结果`() = runBlocking {
        val p = provider(config().copy(endpoint = "这不是一个地址"))
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()

        delay(400)
        assertNull(awaitResult(200))
    }

    // -----------------------------------------------------------------------
    // 中途转写
    // -----------------------------------------------------------------------

    @Test
    fun `说话过程中会送出 partial`() = runBlocking {
        server.enqueue(okResponse("爸爸今天"))
        server.enqueue(okResponse("爸爸今天给我买了一个奥特曼"))
        val p = provider(config(), interimIntervalMs = 300)
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(500)) // 超过 300ms → 触发中途转写

        val interim = awaitResult { !it.isFinal }
        assertNotNull("应当有中间结果", interim)
        assertEquals("爸爸今天", interim!!.text)
        assertTrue("中间结果不是 final", !interim.isFinal)
    }

    @Test
    fun `中途转写失败不影响最终结果`() = runBlocking {
        // ⚠️ 这个用例必须**只触发一次中途转写**。
        //
        // 中途转写的请求是异步发出的，如果触发多次，它的请求可能排在
        // 最终请求**之后**到达 —— 那样最终请求会拿到本该给中途的那个响应，
        // 表现成「中途失败影响了最终结果」，其实是测试自己不确定。
        // 第一版就是这样，失败了两次才看出来。
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom")) // 中途
        server.enqueue(okResponse("完整的句子"))                              // final
        val p = provider(config(), interimIntervalMs = 300)
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(500)) // 触发一次中途转写

        // ⚠️ 必须**等中途请求真的到达服务器**再发最终请求。
        //
        // 中途转写是异步发出的，只 delay 一个估计时长在机器忙的时候不够 ——
        // 那时最终请求可能先到，就会拿到本该给中途的那个响应。
        // 第一版就是这么写的，单独跑过、全量跑偶发失败。
        // 用请求计数来同步，结果与机器快慢无关。
        awaitRequestCount(1)
        delay(200) // 让它把响应读完
        p.endUtterance()

        val final = awaitResult { it.isFinal }
        assertEquals("中途失败不该影响最终结果", "完整的句子", final?.text)
    }

    @Test
    fun `上一段的结果回来时已经过期就丢弃`() = runBlocking {
        // 孩子说一半、停一下、又说下一句。上一段的转写回来时必须能被认出来
        // 并丢掉 —— 否则上一句的文字会插进新一轮，表现是「AI 答非所问」。
        server.enqueue(okResponse("上一句"))
        val p = provider(config())
        startCollecting(p)

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(speech(800))
        p.endUtterance()

        // 还没等结果回来，孩子又开始说下一句
        p.beginUtterance()

        delay(400)
        assertNull("过期的结果不该被送出来", awaitResult(200))
    }

    @Test
    fun `close 之后状态回到 Idle`() = runBlocking {
        val p = provider(config())
        startCollecting(p)
        p.open("s1")
        p.close()

        assertEquals(AsrState.Idle, p.state.value)
    }

    @Test
    fun `name 会反映当前供应商与模型，方便调试面板显示`() = runBlocking {
        // 与 LLM 侧同一条（见 `DirectOpenAiLlmProviderTest`）：
        // 转写模型名也是用户能在「高级 → 转写模型名」里覆盖的，
        // 面板不显示它，用户改完就看不出实际用的哪个。
        assertEquals(
            "direct:siliconflow · FunAudioLLM/SenseVoiceSmall",
            provider(config()).name,
        )
        assertEquals("direct:unconfigured", provider(null).name)
    }

    // -----------------------------------------------------------------------

    /** 等服务器真的收到第 n 个请求。用轮询而不是睡固定时长，避免与机器快慢相关。 */
    private suspend fun awaitRequestCount(n: Int, timeoutMs: Long = 5_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (server.requestCount < n && System.currentTimeMillis() < deadline) {
            delay(20)
        }
        assertTrue("等服务器收到第 $n 个请求超时（实际 ${server.requestCount}）", server.requestCount >= n)
    }

    /** 在字节数组里找一段 ASCII 的位置。 */
    private fun indexOfAscii(bytes: ByteArray, needle: String): Int {
        val target = needle.toByteArray(Charsets.US_ASCII)
        outer@ for (i in 0..bytes.size - target.size) {
            for (j in target.indices) {
                if (bytes[i + j] != target[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun intAt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun shortAt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}
