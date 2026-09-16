package io.github.rockbenben.kidsai.network

import io.github.rockbenben.kidsai.util.Logger
import io.github.rockbenben.kidsai.util.Time
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

/**
 * 与自建 Backend 的长连接（方案 §38 / §39）。
 *
 * 为什么不让 Android 直连多个 AI 服务：
 * ```text
 * Android → 一个 WebSocket → Backend → ASR / LLM / TTS
 * ```
 * 这样才容易换模型、换供应商、隐藏 API Key、做日志、做限流、做成本控制（方案 §45）。
 */
interface WebSocketClient {

    val state: StateFlow<NetworkState>

    /** 建立连接。重复调用是安全的（会先取消正在进行的重连）。 */
    suspend fun connect(sessionId: String)

    /** 发送一条 JSON 协议消息。返回是否成功交给了底层 socket。 */
    fun send(envelope: WsEnvelope): Boolean

    /** 发送一块裸 PCM（Binary Frame，方案 §40）。 */
    fun sendAudio(pcm: ByteArray): Boolean

    /** 主动关闭，并且**不再**自动重连。 */
    suspend fun close()

    /** 收到的帧（JSON 文本 + 二进制音频）。 */
    fun incoming(): Flow<WsFrame>
}

/**
 * 基于 OkHttp 的真实实现。
 *
 * 覆盖方案 §77 / §78 / §79：
 * - **断线重连**：1s → 2s → 4s → 8s，最多 4 次，不无限重连；
 * - **心跳**：交给 OkHttp 的 `pingInterval`（在 [ApiClient.defaultClient] 里设为 20s），
 *   它发的是 WebSocket 协议级 Ping/Pong，比应用层自己发 `{"type":"ping"}` 更省事也更可靠；
 * - **连接稳定后重置退避计数**：只有连接存活超过 [STABLE_CONNECTION_MS] 才认为
 *   「这次是好的连接」，避免「服务端接受连接后立刻关闭」导致的重连风暴。
 *
 * 线程模型：OkHttp 的回调在线程池线程上触发，这里只做 `tryEmit`（非阻塞），
 * 重连的等待放在 [scope] 上，绝不阻塞回调线程。
 */
class OkHttpWebSocketClient(
    /**
     * **运行时**读取服务器地址。
     *
     * 之前这里是构造时就定死的 `serverUrl: String` —— 于是地址只能在
     * 构建时用 `-Pkidsai.serverUrl` 注入，装好的 APK 改不了。
     * 改成读当前设置之后，用户在设置页填一次就能用。
     */
    private val serverUrlProvider: () -> String?,
    private val scope: CoroutineScope,
    private val httpClient: OkHttpClient = ApiClient.defaultClient(),
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    private val autoReconnect: Boolean = true,
    /**
     * 连接存活多久才算「稳定」，从而重置退避计数。
     *
     * 做成参数是为了**测试能确定地控制它** —— 与 `EngineHarness` 里的
     * `FAST_TURN_CONFIG` / `FAST_VAD_CONFIG` 同一个做法。
     *
     * 为什么必须可控：「重试次数用尽」这类用例验的是**退避策略**，
     * 而它会被这个阈值影响。用默认的 5 秒时，机器一卡顿，
     * 从「连上」到「测试把它关掉」就可能超过 5 秒 —— 于是退避被重置，
     * 重试次数永远用不尽，测试卡到超时。
     * 那种失败和「策略写错了」长得一模一样，但根因完全不同。
     */
    private val stableConnectionMs: Long = STABLE_CONNECTION_MS,
) : WebSocketClient {

    private val _state = MutableStateFlow<NetworkState>(NetworkState.DISCONNECTED)

    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    private val frames = MutableSharedFlow<WsFrame>(
        replay = 0,
        extraBufferCapacity = FRAME_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val connectMutex = Mutex()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var currentSessionId: String? = null

    /** 用户主动关闭后，任何回调都不应该再触发重连。 */
    @Volatile
    private var closedByUser = false

    @Volatile
    private var openedAtMs = 0L

    private var reconnectJob: Job? = null

    override fun incoming(): Flow<WsFrame> = frames.asSharedFlow()

    override suspend fun connect(sessionId: String) {
        connectMutex.withLock {
            currentSessionId = sessionId
            closedByUser = false
            reconnectPolicy.reset()
            reconnectJob?.cancel()
            reconnectJob = null
            openSocket(sessionId)
        }
    }

    override fun send(envelope: WsEnvelope): Boolean = sendText(WsCodec.encode(envelope))

    override fun sendAudio(pcm: ByteArray): Boolean {
        if (pcm.isEmpty()) return true
        val socket = webSocket ?: return false
        return try {
            socket.send(pcm.toByteString())
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "发送音频失败" }
            false
        }
    }

    override suspend fun close() {
        closedByUser = true
        reconnectJob?.cancel()
        reconnectJob = null

        val socket = webSocket
        webSocket = null

        try {
            socket?.close(NORMAL_CLOSURE, "client closed")
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "关闭 WebSocket 失败" }
        }
        // close() 只是发出关闭帧；如果对端不回应，需要 cancel() 强制释放。
        try {
            socket?.cancel()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "取消 WebSocket 失败" }
        }

        _state.value = NetworkState.DISCONNECTED
        Logger.i(TAG) { "WebSocket 已由客户端关闭" }
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    private fun sendText(text: String): Boolean {
        val socket = webSocket ?: return false
        return try {
            socket.send(text)
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "发送文本消息失败" }
            false
        }
    }

    private fun openSocket(sessionId: String) {
        val request = try {
            val url = serverUrlProvider()?.takeIf { it.isNotBlank() }
            if (url == null) {
                // 这里必须是 NOT_CONFIGURED 而不是 DISCONNECTED。
                // DISCONNECTED 在界面上等于「正常空闲」，于是「没配后端地址」
                // 会表现成「App 一切正常但说什么都没反应」——
                // 用户只会得出「AI 坏了」这个错误结论。
                Logger.w(TAG) { "未配置服务器地址，无法连接" }
                _state.value = NetworkState.NOT_CONFIGURED
                return
            }
            Request.Builder().url(buildUrl(url, sessionId)).build()
        } catch (t: Throwable) {
            Logger.e(TAG, t) { "服务器地址不合法：${serverUrlProvider()}" }
            _state.value = NetworkState.FAILED
            return
        }

        // 换连接之前先把旧的关掉。
        //
        // 不关的话它会一直开着（服务端那边也留着一条），而且它的回调之后
        // 还会回来 —— 见 [isCurrentSocket] 的说明。
        //
        // 顺序是刻意的：**先把字段置空再关**。`cancel()` 有可能同步触发
        // `onFailure`，那时字段已经是 null，那次回调会被判为「过期」而忽略。
        val previous = webSocket
        webSocket = null
        if (previous != null) {
            Logger.i(TAG) { "替换旧连接" }
            runCatching { previous.close(NORMAL_CLOSURE, "replaced") }
            runCatching { previous.cancel() }
        }

        _state.value = if (reconnectPolicy.attempts == 0) {
            NetworkState.CONNECTING
        } else {
            NetworkState.RECONNECTING
        }

        try {
            webSocket = httpClient.newWebSocket(request, Listener())
        } catch (t: Throwable) {
            Logger.e(TAG, t) { "建立 WebSocket 失败" }
            webSocket = null
            scheduleReconnectOrFail()
        }
    }

    /**
     * 这个回调是不是**当前**那条连接发出来的？
     *
     * OkHttp 的回调在线程池线程上触发，所以「旧连接的回调」完全可能晚于
     * 「新连接已经建好」才回来。不判这一下会有两个后果：
     *
     * ```text
     * webSocket = null        ← 旧连接的回调把**新**连接忘了
     *   → 之后所有 send() / sendAudio() 都返回 false：音频静默丢掉，
     *     而状态还是 CONNECTED，界面上一点异常都看不出来
     * scheduleReconnectOrFail()  ← 又排一次重连，而新连接其实好好的
     *   → 重复连接 / 重连风暴
     * ```
     *
     * 同一个连接的 `onClosed` 与 `onFailure` 都触发时也一样：第二次进来时
     * 字段已经被第一次置空，于是被判为过期 —— 重连预算不会被重复消耗。
     */
    private fun isCurrentSocket(socket: WebSocket): Boolean = webSocket === socket

    private fun scheduleReconnectOrFail() {
        if (closedByUser) {
            _state.value = NetworkState.DISCONNECTED
            return
        }

        val sessionId = currentSessionId
        val delayMs = if (autoReconnect) reconnectPolicy.nextDelayMs() else null

        if (sessionId == null || delayMs == null) {
            Logger.w(TAG) { "重试次数已用尽或未配置会话，停止重连" }
            _state.value = NetworkState.FAILED
            return
        }

        _state.value = NetworkState.RECONNECTING
        Logger.i(TAG) { "第 ${reconnectPolicy.attempts} 次重连将在 ${delayMs}ms 后开始" }

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!closedByUser) openSocket(sessionId)
        }
    }

    /**
     * 连接存活够久才认为它是「稳定的」。
     * 否则「连上就被踢」会一直重置退避计数，变成重连风暴。
     */
    private fun resetBackoffIfStable() {
        val openedAt = openedAtMs
        if (openedAt > 0 && Time.monotonicMs() - openedAt >= stableConnectionMs) {
            reconnectPolicy.reset()
        }
    }

    private inner class Listener : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrentSocket(webSocket)) return
            Logger.i(TAG) { "WebSocket 已连接：${response.request.url}" }
            openedAtMs = Time.monotonicMs()
            _state.value = NetworkState.CONNECTED
            // 这里**不发**任何业务消息。
            // 传输层只负责「连上」，session.start 之类的协议握手由 ASR 层在观察到
            // CONNECTED 之后发出，避免同一个消息被两个地方各发一次。
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrentSocket(webSocket)) return
            val envelope = WsCodec.decode(text)
            if (envelope == null) {
                // 坏消息只忽略 + 记日志，绝不打断会话（方案 §84）。
                Logger.w(TAG) { "收到无法解析的消息，已忽略（长度 ${text.length}）" }
                return
            }
            frames.tryEmit(WsFrame.Text(envelope))
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            if (!isCurrentSocket(webSocket)) return
            frames.tryEmit(WsFrame.Binary(bytes.toByteArray()))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Logger.i(TAG) { "对端请求关闭：code=$code reason=$reason" }
            // 这里用参数上的 socket 回应关闭，不动字段，所以不需要判「是不是当前」。
            webSocket.close(NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!isCurrentSocket(webSocket)) return
            Logger.i(TAG) { "WebSocket 已关闭：code=$code reason=$reason" }
            resetBackoffIfStable()
            this@OkHttpWebSocketClient.webSocket = null
            scheduleReconnectOrFail()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!isCurrentSocket(webSocket)) return
            Logger.w(TAG, t) { "WebSocket 连接失败：${t.message}" }
            resetBackoffIfStable()
            this@OkHttpWebSocketClient.webSocket = null
            scheduleReconnectOrFail()
        }
    }

    companion object {
        private const val TAG = "WebSocket"

        /** 收到但下游来不及处理时最多缓冲多少帧。 */
        private const val FRAME_BUFFER = 64

        /** 连接存活超过这个时长才认为稳定，可以重置退避计数。 */
        /** 默认值。测试可以传一个很大的值来关掉「退避重置」这个变量。 */
        const val STABLE_CONNECTION_MS = 5_000L

        private const val NORMAL_CLOSURE = 1000

        /**
         * 组装连接地址。
         *
         * sessionId 同时放在 query 里，方便后端在收到第一条消息之前就能路由 / 打日志；
         * 协议里也会再带一次（方案 §41）。
         */
        internal fun buildUrl(serverUrl: String, sessionId: String): String {
            val base = serverUrl.trim()
            val separator = if (base.contains('?')) '&' else '?'
            return "$base${separator}sessionId=$sessionId"
        }
    }
}

/**
 * 未配置后端时使用的实现（方案 §84：能力缺失不能让 App 不可用）。
 *
 * 它永远处于 [NetworkState.DISCONNECTED]，不发任何请求。
 * 这样 VAD、状态机、UI 都能正常工作，只是没有识别结果，
 * 调试面板会明确显示「未配置」而不是假装在连接。
 */
class UnavailableWebSocketClient(
    private val reason: String = "未配置后端地址",
) : WebSocketClient {

    private val _state = MutableStateFlow(NetworkState.DISCONNECTED)

    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    override suspend fun connect(sessionId: String) {
        Logger.i(TAG) { "跳过连接：$reason" }
        _state.value = NetworkState.DISCONNECTED
    }

    override fun send(envelope: WsEnvelope): Boolean = false

    override fun sendAudio(pcm: ByteArray): Boolean = false

    override suspend fun close() {
        _state.value = NetworkState.DISCONNECTED
    }

    override fun incoming(): Flow<WsFrame> = emptyFlow()

    private companion object {
        const val TAG = "WebSocket"
    }
}
