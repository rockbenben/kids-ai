package io.github.rockbenben.kidsai.tts

import java.util.concurrent.CopyOnWriteArrayList
import io.github.rockbenben.kidsai.network.MessageType
import io.github.rockbenben.kidsai.network.NetworkState
import io.github.rockbenben.kidsai.network.WsFrame
import io.github.rockbenben.kidsai.testutil.FakeWebSocketClient
import io.github.rockbenben.kidsai.testutil.awaitUntil
import io.github.rockbenben.kidsai.util.EngineException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * WebSocket 上的流式 TTS（方案 §33 / §40 / §100 要求 3）。
 *
 * 重点验证：
 * ```text
 * tts.request 上行
 * Binary Frame（裸 PCM）下行 → 直接就是音频块，不做 Base64
 * tts.finished 收尾
 * ```
 */
class RemoteTtsProviderTest {

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /**
     * 已连接的假客户端。
     *
     * 注意 [FakeWebSocketClient] 默认是 DISCONNECTED ——
     * ASR 那边会先调 connect()，而 TTS 这里不会，所以要显式给 CONNECTED。
     */
    private fun connectedClient() = FakeWebSocketClient(initialNetworkState = NetworkState.CONNECTED)

    // -----------------------------------------------------------------------
    // 可用性
    // -----------------------------------------------------------------------

    @Test
    fun `未连接时不可用`() {
        val client = FakeWebSocketClient(initialNetworkState = NetworkState.DISCONNECTED)

        assertFalse(RemoteTtsProvider(client, scope).isAvailable)
    }

    @Test
    fun `已连接时可用`() {
        val client = FakeWebSocketClient(initialNetworkState = NetworkState.CONNECTED)

        assertTrue(RemoteTtsProvider(client, scope).isAvailable)
    }

    @Test
    fun `未连接时合成会抛出可恢复异常`() {
        val client = FakeWebSocketClient(initialNetworkState = NetworkState.DISCONNECTED)
        val provider = RemoteTtsProvider(client, scope)

        assertThrows(EngineException::class.java) {
            runBlocking { provider.synthesize("你好", null, 1.0f).toList() }
        }
    }

    // -----------------------------------------------------------------------
    // 上行
    // -----------------------------------------------------------------------

    @Test
    fun `合成会发出 tts_request 并带上语速`() = runBlocking {
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope).apply { setSessionId("session_abc") }

        scope.launch { provider.synthesize("你好呀", null, 1.2f).collect { } }
        awaitUntil { client.sentEnvelopes.isNotEmpty() }

        val request = client.sentEnvelopes.single()
        assertEquals(MessageType.TTS_REQUEST, request.type)
        assertEquals("你好呀", request.text)
        assertEquals("session_abc", request.sessionId)
        assertTrue(request.payload.toString().contains("1.2"))
    }

    @Test
    fun `合成音频走二进制帧，不会塞进 JSON`() = runBlocking {
        // 与 ASR 侧 `RemoteAsrProviderTest` 里那条对称 —— 那边一直有，这边一直没有。
        //
        // 守的是方案 §40 的设计决定：「实际生产环境建议用 Binary WebSocket Frame
        // 发送 PCM」，并明确写了「不要把 PCM Base64 后塞进 JSON」。
        //
        // 为什么要留 `MessageType.TTS_CHUNK` 这个常量：它**不是**为了将来用它，
        // 而是为了让这条断言能写出「我们绝不用 JSON 传 TTS 音频」这句话。
        // 用裸字符串 `"tts.chunk"` 写的话，没人知道它守的是哪条设计决定，
        // 后来的人会以为那只是个过时的常量然后删掉。
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope)

        val chunks = CopyOnWriteArrayList<ByteArray>()
        val job = scope.launch {
            provider.synthesize("你好", null, 1.0f).collect { chunks += it }
        }
        awaitUntil { client.sentEnvelopes.any { it.type == MessageType.TTS_REQUEST } }

        // 服务端把音频作为二进制帧推下来
        client.pushFrame(WsFrame.Binary(ByteArray(512) { 3 }))

        awaitUntil { chunks.isNotEmpty() }

        assertTrue(
            "TTS 音频应走 Binary Frame，不应出现在 JSON 消息里（方案 §40）",
            client.sentEnvelopes.none { it.type == MessageType.TTS_CHUNK },
        )
        job.cancel()
    }

    @Test
    fun `每次合成的 seq 都会递增`() = runBlocking {
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope)

        // 只数 tts.request：被打断时还会补发 tts.stop，那不是一次新的合成
        fun requests() = client.sentEnvelopes.filter { it.type == MessageType.TTS_REQUEST }

        repeat(3) { index ->
            val job = scope.launch { provider.synthesize("第 $index 句", null, 1.0f).collect { } }
            awaitUntil { requests().size == index + 1 }
            job.cancel()
        }

        val sequences = requests().map { it.seq }
        assertEquals(3, sequences.toSet().size)
    }

    @Test
    fun `被打断时会补发 tts_stop`() = runBlocking {
        // 这是联调时补上的协议缺口：barge-in 时客户端只停了本地播放，
        // 服务端并不知道，还会继续把剩下的音频帧发过来 ——
        // 那些残留帧会被**下一轮**的合成收走，孩子会听到上一句话的尾巴。
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope).apply { setSessionId("session_abc") }

        val job = scope.launch { provider.synthesize("你好", null, 1.0f).collect { } }
        awaitUntil { client.sentEnvelopes.any { it.type == MessageType.TTS_REQUEST } }

        job.cancel()

        awaitUntil { client.sentEnvelopes.any { it.type == MessageType.TTS_STOP } }
        val stop = client.sentEnvelopes.first { it.type == MessageType.TTS_STOP }
        assertEquals("session_abc", stop.sessionId)
    }

    @Test
    fun `正常结束时不会补发 tts_stop`() = runBlocking {
        // 只有被打断才需要告诉服务端停；正常收尾再发一次是多余的流量
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope)

        val completed = AtomicBoolean(false)
        val job = scope.launch {
            provider.synthesize("你好", null, 1.0f).collect { }
            completed.set(true)
        }
        awaitUntil { client.sentEnvelopes.isNotEmpty() }

        client.pushText("""{"type":"tts.finished"}""")
        awaitUntil { completed.get() }

        assertFalse(client.sentEnvelopes.any { it.type == MessageType.TTS_STOP })
        job.cancel()
    }

    // -----------------------------------------------------------------------
    // 下行
    // -----------------------------------------------------------------------

    @Test
    fun `二进制帧会变成音频块`() = runBlocking {
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope)

        val received = CopyOnWriteArrayList<ByteArray>()
        val job = scope.launch { provider.synthesize("你好", null, 1.0f).collect { received += it } }
        awaitUntil { client.sentEnvelopes.isNotEmpty() }

        client.pushFrame(WsFrame.Binary(ByteArray(1024) { 7 }))
        client.pushFrame(WsFrame.Binary(ByteArray(512) { 9 }))
        client.pushText("""{"type":"tts.finished"}""")

        awaitUntil { received.size == 2 }
        assertEquals(1024, received[0].size)
        assertEquals(512, received[1].size)
        assertEquals(7.toByte(), received[0][0])
        assertEquals(9.toByte(), received[1][0])
        job.cancel()
    }

    @Test
    fun `空二进制帧会被忽略`() = runBlocking {
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope)

        val received = CopyOnWriteArrayList<ByteArray>()
        val job = scope.launch { provider.synthesize("你好", null, 1.0f).collect { received += it } }
        awaitUntil { client.sentEnvelopes.isNotEmpty() }

        client.pushFrame(WsFrame.Binary(ByteArray(0)))
        client.pushFrame(WsFrame.Binary(ByteArray(100)))
        client.pushText("""{"type":"tts.finished"}""")

        awaitUntil { received.size == 1 }
        assertEquals(100, received[0].size)
        job.cancel()
    }

    @Test
    fun `tts_finished 会结束流`() = runBlocking {
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope)

        val completed = AtomicBoolean(false)
        val job = scope.launch {
            provider.synthesize("你好", null, 1.0f).collect { }
            completed.set(true)
        }
        awaitUntil { client.sentEnvelopes.isNotEmpty() }

        client.pushText("""{"type":"tts.finished"}""")

        awaitUntil { completed.get() }
        job.cancel()
    }

    @Test
    fun `服务端报错会让合成失败`() = runBlocking {
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope)

        val failure = AtomicReference<Throwable?>(null)
        val job = scope.launch {
            try {
                provider.synthesize("你好", null, 1.0f).collect { }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        awaitUntil { client.sentEnvelopes.isNotEmpty() }

        client.pushText("""{"type":"error","code":"tts_unavailable","message":"合成失败"}""")

        awaitUntil { failure.get() != null }
        assertTrue(failure.get() is EngineException)
        job.cancel()
    }

    @Test
    fun `无关消息不会打断合成`() = runBlocking {
        val client = connectedClient()
        val provider = RemoteTtsProvider(client, scope)

        val received = CopyOnWriteArrayList<ByteArray>()
        val job = scope.launch { provider.synthesize("你好", null, 1.0f).collect { received += it } }
        awaitUntil { client.sentEnvelopes.isNotEmpty() }

        client.pushText("""{"type":"ai.response.done","text":"无关消息"}""")
        client.pushFrame(WsFrame.Binary(ByteArray(64)))
        client.pushText("""{"type":"tts.finished"}""")

        awaitUntil { received.size == 1 }
        assertEquals(64, received[0].size)
        job.cancel()
    }
}
