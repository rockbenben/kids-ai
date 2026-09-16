package io.github.rockbenben.kidsai.network

import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * WebSocket 客户端的**端到端**验证（方案 §77 / §78 / §97）。
 *
 * 用 MockWebServer 在本地起一个真实的 WebSocket 服务，
 * 因此连接、文本帧、二进制帧、断线重连都是真跑的，
 * 而不是靠「编译通过」假装验证。
 */
class OkHttpWebSocketClientTest {

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    // -----------------------------------------------------------------------
    // 测试脚手架
    // -----------------------------------------------------------------------

    private fun wsUrl(): String = server.url("/ws").toString().replaceFirst("http://", "ws://")

    private fun client(
        policy: ReconnectPolicy = ReconnectPolicy(delaysMs = listOf(50L, 50L, 50L)),
        /**
         * 默认给一个**很大**的值，等于关掉「连接稳定后重置退避计数」这个变量。
         *
         * 不这么做的话，「重试次数用尽」这类用例会依赖机器快慢：
         * 生产默认是 5 秒，而机器卡顿时「连上 → 被测试关掉」可能就超过 5 秒，
         * 于是退避被重置、重试次数永远用不尽、测试卡到超时。
         * 那种失败看起来像「退避策略写错了」，根因却完全不同。
         */
        stableConnectionMs: Long = 1_000_000L,
    ) = OkHttpWebSocketClient(
        // 地址改成运行时读取之后，这里传的是「怎么拿地址」而不是地址本身
        serverUrlProvider = { wsUrl() },
        scope = scope,
        reconnectPolicy = policy,
        stableConnectionMs = stableConnectionMs,
    )

    /** 入队一个接受 WebSocket 升级的响应，并记录服务端收到的内容。 */
    private fun enqueueUpgrade(
        received: MutableList<String> = CopyOnWriteArrayList(),
        serverSocket: AtomicReference<WebSocket>? = null,
    ): MockResponse = MockResponse().withWebSocketUpgrade(
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverSocket?.set(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                received += "text:$text"
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                received += "bin:${bytes.size}"
            }
        },
    )

    // -----------------------------------------------------------------------
    // 连接
    // -----------------------------------------------------------------------

    @Test
    fun `连接成功后状态变为 CONNECTED`() = runBlocking {
        server.enqueue(enqueueUpgrade())
        val client = client()

        client.connect("session_test")

        awaitUntil { client.state.value == NetworkState.CONNECTED }
        assertEquals(NetworkState.CONNECTED, client.state.value)
    }

    @Test
    fun `连接地址里带上 sessionId 便于后端路由`() = runBlocking {
        server.enqueue(enqueueUpgrade())
        val client = client()

        client.connect("session_abc")

        awaitUntil { client.state.value == NetworkState.CONNECTED }
        val path = server.takeRequest().path
        assertNotNull(path)
        assertTrue("实际 path=$path", path!!.contains("sessionId=session_abc"))
    }

    // -----------------------------------------------------------------------
    // 收发
    // -----------------------------------------------------------------------

    @Test
    fun `能发送文本消息`() = runBlocking {
        val received = CopyOnWriteArrayList<String>()
        server.enqueue(enqueueUpgrade(received))
        val client = client()
        client.connect("session_test")
        awaitUntil { client.state.value == NetworkState.CONNECTED }

        val ok = client.send(WsEnvelope(type = MessageType.SPEECH_PARTIAL, text = "你好"))

        assertTrue("send 应返回 true", ok)
        awaitUntil { received.isNotEmpty() }
        assertTrue(received[0].startsWith("text:"))
        assertTrue(received[0].contains("speech.partial"))
    }

    @Test
    fun `能发送二进制音频帧`() = runBlocking {
        val received = CopyOnWriteArrayList<String>()
        server.enqueue(enqueueUpgrade(received))
        val client = client()
        client.connect("session_test")
        awaitUntil { client.state.value == NetworkState.CONNECTED }

        val ok = client.sendAudio(ByteArray(1024))

        assertTrue(ok)
        awaitUntil { received.isNotEmpty() }
        assertEquals("bin:1024", received[0])
    }

    @Test
    fun `空音频不会被发送`() = runBlocking {
        val received = CopyOnWriteArrayList<String>()
        server.enqueue(enqueueUpgrade(received))
        val client = client()
        client.connect("session_test")
        awaitUntil { client.state.value == NetworkState.CONNECTED }

        assertTrue("空数组视为成功但不发", client.sendAudio(ByteArray(0)))
        Thread.sleep(100)
        assertTrue(received.isEmpty())
    }

    @Test
    fun `能收到服务端推送的文本消息`() = runBlocking {
        val serverSocket = AtomicReference<WebSocket>()
        server.enqueue(enqueueUpgrade(serverSocket = serverSocket))
        val client = client()
        client.connect("session_test")
        awaitUntil { client.state.value == NetworkState.CONNECTED }

        val frames = CopyOnWriteArrayList<WsFrame>()
        val job = scope.launch { client.incoming().collect { frames += it } }
        // 等订阅真正建立：incoming() 是 SharedFlow 且没有 replay，
        // 订阅之前推过来的帧会被直接丢掉。
        Thread.sleep(150)

        serverSocket.get().send("""{"type":"speech.final","text":"我今天在学校","confidence":0.9}""")

        awaitUntil { frames.isNotEmpty() }
        val envelope = (frames[0] as WsFrame.Text).envelope
        assertEquals(MessageType.SPEECH_FINAL, envelope.type)
        assertEquals("我今天在学校", envelope.text)
        job.cancel()
    }

    @Test
    fun `能收到服务端推送的二进制帧`() = runBlocking {
        val serverSocket = AtomicReference<WebSocket>()
        server.enqueue(enqueueUpgrade(serverSocket = serverSocket))
        val client = client()
        client.connect("session_test")
        awaitUntil { client.state.value == NetworkState.CONNECTED }

        val frames = CopyOnWriteArrayList<WsFrame>()
        val job = scope.launch { client.incoming().collect { frames += it } }
        // 等订阅真正建立：incoming() 是 SharedFlow 且没有 replay，
        // 订阅之前推过来的帧会被直接丢掉。
        Thread.sleep(150)

        serverSocket.get().send(ByteString.of(*ByteArray(512)))

        awaitUntil { frames.isNotEmpty() }
        assertTrue(frames[0] is WsFrame.Binary)
        assertEquals(512, (frames[0] as WsFrame.Binary).bytes.size)
        job.cancel()
    }

    @Test
    fun `坏 JSON 会被忽略且连接保持可用`() = runBlocking {
        val serverSocket = AtomicReference<WebSocket>()
        server.enqueue(enqueueUpgrade(serverSocket = serverSocket))
        val client = client()
        client.connect("session_test")
        awaitUntil { client.state.value == NetworkState.CONNECTED }

        val frames = CopyOnWriteArrayList<WsFrame>()
        val job = scope.launch { client.incoming().collect { frames += it } }
        // 等订阅真正建立：incoming() 是 SharedFlow 且没有 replay，
        // 订阅之前推过来的帧会被直接丢掉。
        Thread.sleep(150)

        serverSocket.get().send("这不是 JSON")
        Thread.sleep(100)

        assertTrue("坏消息不应进入流", frames.isEmpty())
        assertEquals("连接必须保持可用", NetworkState.CONNECTED, client.state.value)

        // 之后的好消息仍然要能收到
        serverSocket.get().send("""{"type":"speech.partial","text":"你好"}""")
        awaitUntil { frames.isNotEmpty() }
        job.cancel()
    }

    // -----------------------------------------------------------------------
    // 断线重连（方案 §77）
    // -----------------------------------------------------------------------

    @Test
    fun `服务端断开后会自动重连`() = runBlocking {
        val firstSocket = AtomicReference<WebSocket>()
        server.enqueue(enqueueUpgrade(serverSocket = firstSocket))
        server.enqueue(enqueueUpgrade())

        val client = client()
        client.connect("session_test")
        awaitUntil { client.state.value == NetworkState.CONNECTED }

        firstSocket.get().close(1000, "server restart")

        awaitUntil(timeoutMs = 5_000) { client.state.value == NetworkState.CONNECTED && server.requestCount >= 2 }
        assertEquals("应当发起了第二次连接", 2, server.requestCount)
    }

    @Test
    fun `重试次数用尽后进入 FAILED`() = runBlocking {
        // 两次请求都给 404：第一次是初始连接，第二次是唯一一次重试。
        // 重试也用尽之后必须落到 FAILED，而不是一直转圈。
        //
        // ⚠️ 这里**刻意不**走「先连上、再让服务端关掉」那条路。
        //
        // 那样写更贴近现实，但断言会依赖一件不该依赖的事：**对端关闭会触发
        // 几次回调**。`onClosed` / `onFailure` 都可能触发，触发两次就会把
        // 重试预算提前用光，于是那个 20ms 后的重连任务落在一个**空队列**上 ——
        // MockWebServer 队列空时会一直挂着等，客户端就停在 RECONNECTING
        // 而不是 FAILED。而它是否被观察到，取决于测试轮询有没有正好撞上
        // 那 20ms 的窗口 —— 表现就是「三遍里挂一次」，报错还指向
        // 「期望 FAILED 实际 RECONNECTING」，方向完全错。
        //
        // 生产代码侧已经加了「过期 socket 的回调一律忽略」的守卫
        // （见 `isCurrentSocket`），那条路不会再重复消耗预算；
        // 但这条用例验的是**状态机**，就不该顺带验 OkHttp 的回调次数。
        // 「对端关闭 → 重连」由上面那条用例单独覆盖。
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))

        val client = client(ReconnectPolicy(delaysMs = listOf(20L), maxAttempts = 1))
        client.connect("session_test")

        awaitUntil(timeoutMs = 5_000, message = "重试次数用尽后应当进入 FAILED，实际是 ${client.state.value}") {
            client.state.value == NetworkState.FAILED
        }

        assertEquals(NetworkState.FAILED, client.state.value)
        assertEquals("初始连接 + 一次重试，不该有第三次", 2, server.requestCount)
    }

    @Test
    fun `重复 connect 时，旧连接的回调不会污染新连接`() = runBlocking {
        // 旧连接的 `onClosed` / `onFailure` 是在 OkHttp 的线程池线程上回来的，
        // 完全可能晚于「新连接已经建好」。
        //
        // 没有守卫的话，那次回调会把 webSocket 字段置空 —— 于是**新**连接被忘掉：
        //   · 之后所有 send() / sendAudio() 返回 false：音频静默丢掉
        //   · 状态还是 CONNECTED，界面上一点异常都看不出来
        //   · 还会再排一次重连，而新连接其实好好的
        val firstSocket = AtomicReference<WebSocket>()
        server.enqueue(enqueueUpgrade(serverSocket = firstSocket))
        server.enqueue(enqueueUpgrade())

        val client = client()
        client.connect("session_test")
        awaitUntil { client.state.value == NetworkState.CONNECTED && firstSocket.get() != null }

        // 再连一次：客户端应当换到新连接，并且把旧的关掉
        client.connect("session_test")
        awaitUntil { server.requestCount >= 2 }
        awaitUntil { client.state.value == NetworkState.CONNECTED }

        // 旧连接的关闭回调此时回来 —— 必须被忽略
        firstSocket.get().close(1000, "bye")
        Thread.sleep(400)

        assertEquals(
            "旧连接的关闭不该改变当前状态",
            NetworkState.CONNECTED,
            client.state.value,
        )
        assertEquals(
            "旧连接的关闭不该触发重连",
            2,
            server.requestCount,
        )
    }

    @Test
    fun `主动 close 之后不再重连`() = runBlocking {
        server.enqueue(enqueueUpgrade())
        val client = client()
        client.connect("session_test")
        awaitUntil { client.state.value == NetworkState.CONNECTED }
        val requestsBefore = server.requestCount

        client.close()

        assertEquals(NetworkState.DISCONNECTED, client.state.value)
        Thread.sleep(300)
        assertEquals("不应再发起新连接", requestsBefore, server.requestCount)
    }

    // -----------------------------------------------------------------------
    // 边界
    // -----------------------------------------------------------------------

    @Test
    fun `没有配置服务器地址时进入 NOT_CONFIGURED，而不是停在 DISCONNECTED`() = runBlocking {
        // 用户装了 APK 但没填地址时走的就是这条路。
        //
        // 这里**不能**是 DISCONNECTED：它在界面上等于「正常的空闲」，
        // 于是「压根没配后端」表现成「App 一切正常，但说什么都没反应」——
        // 用户只会得出「AI 坏了」，而真正的原因只是一个没填的地址。
        // 所以它必须是一个能被界面单独识别出来的状态。
        val client = OkHttpWebSocketClient(serverUrlProvider = { null }, scope = scope)

        client.connect("session_test")

        assertEquals(NetworkState.NOT_CONFIGURED, client.state.value)
    }

    @Test
    fun `地址是空白字符串时同样视为未配置`() = runBlocking {
        val client = OkHttpWebSocketClient(serverUrlProvider = { "   " }, scope = scope)

        client.connect("session_test")

        assertEquals(NetworkState.NOT_CONFIGURED, client.state.value)
    }

    @Test
    fun `服务器地址非法时进入 FAILED 而不是崩溃`() = runBlocking {
        val client = OkHttpWebSocketClient(serverUrlProvider = { "这不是一个地址" }, scope = scope)

        client.connect("session_test")

        assertEquals(NetworkState.FAILED, client.state.value)
    }

    @Test
    fun `连接不可用时发送返回 false`() = runBlocking {
        val client = client()

        // 还没 connect
        assertTrue(!client.send(WsEnvelope(type = MessageType.SESSION_START)))
        assertTrue(!client.sendAudio(ByteArray(16)))
    }

    @Test
    fun `buildUrl 会正确拼接 sessionId`() {
        assertEquals(
            "wss://backend/ws?sessionId=s1",
            OkHttpWebSocketClient.buildUrl("wss://backend/ws", "s1"),
        )
        assertEquals(
            "wss://backend/ws?token=x&sessionId=s1",
            OkHttpWebSocketClient.buildUrl("wss://backend/ws?token=x", "s1"),
        )
        assertEquals(
            "wss://backend/ws?sessionId=s1",
            OkHttpWebSocketClient.buildUrl("wss://backend/ws   ", "s1"),
        )
    }
}
