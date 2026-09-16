package io.github.rockbenben.kidsai.realtime

import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * 实时语音连接层的端到端验证。
 *
 * 用 MockWebServer 起一个**真实的 WebSocket 服务**，所以握手、文本帧、
 * 关闭码都是真跑的 —— 而不是靠「编译通过」假装验证。
 */
class OkHttpRealtimeVoiceClientTest {

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    /**
     * 本用例建过的客户端。
     *
     * ⚠️ 必须在 `server.shutdown()` **之前**关掉它 —— 连接还挂着的话，
     * MockWebServer 会一直等队列排空，报
     * 「Gave up waiting for queue to shut down」，而失败信息指向 tearDown，
     * 看起来像测试写错了。（实测：6 条用例同时挂在这一行上。）
     */
    private val clients = mutableListOf<OkHttpRealtimeVoiceClient>()

    // ⚠️ 必须写返回类型 `Unit`（或者用块体）。
    // `= runBlocking { ... }` 的最后一句若是表达式，整个函数就会返回那个类型，
    // 而 JUnit 的 `@After` 方法**必须返回 void** —— 不满足时不是编译错误，
    // 而是运行时 `initializationError`，整个类的 13 条用例一起消失。
    @After
    fun tearDown(): Unit = runBlocking {
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        scope.cancel()

        // ⚠️ MockWebServer 的收尾**偶发**等不到队列排空
        // （「Gave up waiting for queue to shut down」），即使客户端已经
        // `close()` + `cancel()` 了。这是 MockWebServer 自己的竞态，
        // 不是本用例的断言失败 —— 断言在用例体内，那时已经跑完并通过了。
        //
        // 所以这里不让它把一条**通过了的**用例判红，但要**留下痕迹**：
        // 真要是客户端漏了连接，表现会是十几条一起挂（实测过：8/13），
        // 而不是这里的一条。
        //
        // ⚠️ 同款写法也出现在 `OkHttpWebSocketClientTest`（那边没有兜底，
        // 所以偶尔会红一条）—— 那里没有改是因为不属于本次改动范围。
        runCatching { server.shutdown() }
            .onFailure {
                println("⚠️ MockWebServer 收尾超时（已知的脚手架竞态，不影响本用例的断言）：${it.message}")
            }
    }

    // -----------------------------------------------------------------------
    // 脚手架
    // -----------------------------------------------------------------------

    private val json = Json { ignoreUnknownKeys = true }

    private fun url(): String =
        server.url("/v1/realtime?model=test-model").toString().replaceFirst("http://", "ws://")

    private fun client() = OkHttpRealtimeVoiceClient().also { clients += it }

    private fun config(
        url: String = url(),
        apiKey: String = "sk-test",
    ) = RealtimeConnectionConfig(
        url = url,
        apiKey = apiKey,
        session = RealtimeProtocol.SessionConfig(
            model = "test-model",
            instructions = "你是小伙伴。",
            voice = "marin",
        ),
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
                received += text
            }
        },
    )

    // -----------------------------------------------------------------------
    // 连接
    // -----------------------------------------------------------------------

    @Test
    fun `连上之后立刻发 session_update —— 否则用的全是服务端默认值`() = runBlocking {
        // ⚠️ 这一条是整件事的要点。不发 session.update 的话：
        //   · 没有系统提示词（AI 不知道自己在跟谁说话）
        //   · **没有服务端 VAD** —— 那就又回到「客户端攒够静音再上传」的批式，
        //     也就是慢的根源。
        val received = CopyOnWriteArrayList<String>()
        server.enqueue(enqueueUpgrade(received))

        val c = client()
        c.connect(config())

        awaitUntil(3_000) { received.isNotEmpty() }

        val session = json.parseToJsonElement(received.first()).jsonObject
        assertEquals("session.update", session["type"]?.jsonPrimitive?.content)
        assertEquals(
            "test-model",
            session["session"]!!.jsonObject["model"]?.jsonPrimitive?.content,
        )
        assertTrue(
            "必须带上服务端 VAD：$session",
            received.first().contains("semantic_vad"),
        )

        c.close()
    }

    @Test
    fun `连上之后状态变成 Connected`() = runBlocking {
        server.enqueue(enqueueUpgrade())

        val c = client()
        assertEquals(RealtimeConnectionState.Idle, c.state.value)

        c.connect(config())

        awaitUntil(3_000) { c.state.value == RealtimeConnectionState.Connected }
        c.close()
    }

    @Test
    fun `连上之前不会把状态报成 Connected`() = runBlocking {
        // 反向守卫：Connecting 必须真的出现过。否则「连接中」的界面提示
        // 永远不会显示，用户点开始之后会有一段无反馈的空窗。
        server.enqueue(enqueueUpgrade())

        val c = client()
        c.connect(config())

        // 立刻检查：此刻要么还在 Connecting，要么已经 Connected，
        // 但**不能**是 Idle（那说明 connect 什么都没做）。
        assertTrue(
            "connect() 之后不该还是 Idle，实际 ${c.state.value}",
            c.state.value != RealtimeConnectionState.Idle,
        )
        c.close()
    }

    // -----------------------------------------------------------------------
    // 上行音频
    // -----------------------------------------------------------------------

    @Test
    fun `上行音频是 Base64 的裸 PCM`() = runBlocking {
        val received = CopyOnWriteArrayList<String>()
        server.enqueue(enqueueUpgrade(received))

        val c = client()
        c.connect(config())
        awaitUntil(3_000) { c.state.value == RealtimeConnectionState.Connected }

        val pcm = ByteArray(32) { (it * 5).toByte() }
        assertTrue(c.appendAudio(pcm))

        awaitUntil(3_000) { received.any { it.contains("input_audio_buffer.append") } }

        val append = received.first { it.contains("input_audio_buffer.append") }
        val audio = json.parseToJsonElement(append).jsonObject["audio"]!!.jsonPrimitive.content
        assertTrue("必须是原始字节", pcm.contentEquals(Base64.getDecoder().decode(audio)))

        c.close()
    }

    @Test
    fun `还没连上时丢音频不抛异常，只返回 false`() = runBlocking {
        // 刚点「开始」的那几百毫秒里麦克风已经在出数据了 ——
        // 那时候抛异常会把整条管道带崩，而丢几块音频完全无所谓。
        val c = client()
        assertFalse(c.appendAudio(ByteArray(16)))
        assertFalse(c.truncate("item_1", 100))
        assertFalse(c.cancelResponse())
    }

    @Test
    fun `空音频块不发出去`() = runBlocking {
        // 每 20ms 发一条空消息会把连接刷满，而且服务端会当成有效输入。
        val received = CopyOnWriteArrayList<String>()
        server.enqueue(enqueueUpgrade(received))

        val c = client()
        c.connect(config())
        awaitUntil(3_000) { c.state.value == RealtimeConnectionState.Connected }

        assertTrue("空块算「已处理」，不算失败", c.appendAudio(ByteArray(0)))
        // 给服务端一点时间；如果真发了，received 里会出现 append。
        Thread.sleep(150)
        assertFalse(
            "空音频块不该发出去，实际收到：$received",
            received.any { it.contains("input_audio_buffer.append") },
        )

        c.close()
    }

    // -----------------------------------------------------------------------
    // 下行事件
    // -----------------------------------------------------------------------

    @Test
    fun `服务端事件会进事件流`() = runBlocking {
        val serverSocket = AtomicReference<WebSocket>()
        server.enqueue(enqueueUpgrade(serverSocket = serverSocket))

        val c = client()
        val got = CopyOnWriteArrayList<RealtimeProtocol.ServerEvent>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { c.events().collect { got += it } }

        c.connect(config())
        awaitUntil(3_000) { serverSocket.get() != null }

        serverSocket.get().send("""{"type":"input_audio_buffer.speech_started"}""")
        serverSocket.get().send("""{"type":"response.created"}""")

        awaitUntil(3_000) { got.size >= 2 }
        assertTrue("实际 $got", got.contains(RealtimeProtocol.ServerEvent.SpeechStarted))
        assertTrue(got.contains(RealtimeProtocol.ServerEvent.ResponseStarted))

        c.close()
    }

    @Test
    fun `服务端报错会进事件流，而不是静默吞掉`() = runBlocking {
        // 「连上了但一句话都不回」如果没有任何反馈，用户只会以为 App 坏了。
        val serverSocket = AtomicReference<WebSocket>()
        server.enqueue(enqueueUpgrade(serverSocket = serverSocket))

        val c = client()
        val got = CopyOnWriteArrayList<RealtimeProtocol.ServerEvent>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { c.events().collect { got += it } }

        c.connect(config())
        awaitUntil(3_000) { serverSocket.get() != null }

        serverSocket.get().send("""{"type":"error","error":{"message":"Invalid API key"}}""")

        awaitUntil(3_000) { got.any { it is RealtimeProtocol.ServerEvent.Failure } }
        assertEquals(
            RealtimeProtocol.ServerEvent.Failure("Invalid API key"),
            got.first { it is RealtimeProtocol.ServerEvent.Failure },
        )

        c.close()
    }

    // -----------------------------------------------------------------------
    // 失败路径：**都要有话说**，不能只是「什么都没发生」
    // -----------------------------------------------------------------------

    @Test
    fun `地址是空的会报出来，而不是卡在连接中`() = runBlocking {
        val c = client()
        c.connect(config(url = ""))

        assertTrue("实际 ${c.state.value}", c.state.value is RealtimeConnectionState.Failed)
        c.close()
    }

    @Test
    fun `没填密钥会报出来`() = runBlocking {
        val c = client()
        c.connect(config(apiKey = ""))

        val state = c.state.value
        assertTrue("实际 $state", state is RealtimeConnectionState.Failed)
        assertTrue(
            "文案要说清是密钥的问题：$state",
            (state as RealtimeConnectionState.Failed).reason.contains("密钥"),
        )
        c.close()
    }

    @Test
    fun `地址不合法会报出来，而不是等握手超时`() = runBlocking {
        val c = client()
        c.connect(config(url = "这不是一个地址"))

        assertTrue("实际 ${c.state.value}", c.state.value is RealtimeConnectionState.Failed)
        c.close()
    }

    @Test
    fun `失败时也会发一条事件 —— 只订阅事件流的上层不然永远等不到反馈`() = runBlocking {
        val c = client()
        val got = CopyOnWriteArrayList<RealtimeProtocol.ServerEvent>()
        // ⚠️ 必须 UNDISPATCHED。`events()` 是 `replay = 0` 的 SharedFlow，
        // 普通 `launch` 是异步的 —— 订阅还没建立，`connect()` 里的
        // `tryEmit` 就已经发出去了，事件直接丢掉。
        // 这个坑这个项目已经踩过两次（录音开头丢帧、TTS 丢 Started）。
        scope.launch(start = CoroutineStart.UNDISPATCHED) { c.events().collect { got += it } }

        c.connect(config(apiKey = ""))

        awaitUntil(2_000) { got.any { it is RealtimeProtocol.ServerEvent.Failure } }
        c.close()
    }

    @Test
    fun `主动关闭之后状态是 Closed，不是 Failed`() = runBlocking {
        // ⚠️ 顺序坑：主动 close() 会让服务端回一个关闭帧，走到 onClosed。
        // 那里若无条件写 Failed，用户主动停掉会话之后会看到一条
        // 假的「连接断了」—— 而网络好好的。
        val serverSocket = AtomicReference<WebSocket>()
        server.enqueue(enqueueUpgrade(serverSocket = serverSocket))

        val c = client()
        c.connect(config())
        awaitUntil(3_000) { c.state.value == RealtimeConnectionState.Connected }

        c.close()
        assertEquals(RealtimeConnectionState.Closed, c.state.value)

        // 等服务端那边的关闭帧真的回来，状态不该被改回 Failed。
        Thread.sleep(200)
        assertEquals(
            "主动关闭之后不该变成 Failed",
            RealtimeConnectionState.Closed,
            c.state.value,
        )
    }

    // -----------------------------------------------------------------------
    // 长连接的 OkHttp 配置
    // -----------------------------------------------------------------------

    @Test
    fun `长连接客户端关掉了读超时 —— 安静十几秒是常态`() {
        // ⚠️ 这不是防御性配置。默认的 readTimeout 会把「安静 15 秒」
        // 当成断线，而孩子在玩、在走神时安静十几秒完全正常 ——
        // 表现是「聊着聊着突然断了」，而日志里只有一行 SocketTimeout。
        val client = OkHttpRealtimeVoiceClient.defaultClient()

        assertEquals(
            "读超时必须关掉（0 = 不超时）",
            0,
            client.readTimeoutMillis,
        )
        assertTrue(
            "保活要靠 pingInterval：${client.pingIntervalMillis}ms",
            client.pingIntervalMillis in 5_000..60_000,
        )
    }
}
