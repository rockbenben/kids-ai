package io.github.rockbenben.kidsai.realtime

import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/** 连上实时语音服务所需的一切。 */
data class RealtimeConnectionConfig(
    /**
     * 完整的 WebSocket 地址（**含** `?model=` 那一段）。
     *
     * 由供应商目录给出，而不是在这里拼 —— 各家路径不同
     * （OpenAI 是 `/v1/realtime`，DashScope 兼容模式是 `/api-ws/v1/realtime`），
     * 拼错的表现是握手 404，而日志里只有一行 HTTP 状态码。
     */
    val url: String,
    val apiKey: String,
    val session: RealtimeProtocol.SessionConfig,
)

/** 连接状态。与 `NetworkState` 分开：那是自建后端那条路的。 */
sealed interface RealtimeConnectionState {
    data object Idle : RealtimeConnectionState
    data object Connecting : RealtimeConnectionState
    data object Connected : RealtimeConnectionState

    /**
     * 连不上或断了。
     *
     * ⚠️ **不会自动重连** —— 见 [RealtimeVoiceClient] 的类注释。
     */
    data class Failed(val reason: String) : RealtimeConnectionState
    data object Closed : RealtimeConnectionState
}

/**
 * 实时语音的长连接（OpenAI Realtime 协议）。
 *
 * ## ⚠️ 这里**刻意不做自动重连**
 *
 * 自建后端那条路（`WebSocketClient`）有 1s→2s→4s→8s 的重连策略 ——
 * 因为那边断线重连只是「继续收发」，上下文在服务端存着。
 *
 * 而实时语音不一样：**会话上下文在连接里**。悄悄重连等于开一场新对话，
 * 服务端什么都不记得 —— 表现是「AI 突然失忆」，
 * 而用户看到的是「网络明明好好的，它怎么变笨了」。
 *
 * 所以断线就如实报 [RealtimeConnectionState.Failed]，
 * 由上层决定是「提示用户」还是「整场重开」。
 */
interface RealtimeVoiceClient {

    val state: StateFlow<RealtimeConnectionState>

    /** 建立连接。重复调用会先关掉上一条。 */
    suspend fun connect(config: RealtimeConnectionConfig)

    /** 送一块麦克风 PCM（16-bit）。内部会 Base64 后放进 `input_audio_buffer.append`。 */
    fun appendAudio(pcm: ByteArray): Boolean

    /** 告诉服务端「上一句孩子只听到这里」。见 `encodeTruncate` 的说明。 */
    fun truncate(itemId: String, audioEndMs: Long): Boolean

    /** 主动取消进行中的回复。 */
    fun cancelResponse(): Boolean

    /** 服务端事件流。 */
    fun events(): Flow<RealtimeProtocol.ServerEvent>

    suspend fun close()
}

/**
 * 基于 OkHttp 的实现。
 *
 * 为什么不用 `ApiClient.defaultClient()`：那个客户端设了
 * `readTimeout(15s)` —— 对「请求-响应」是对的，对长连接是错的
 * （安静 15 秒就会被判定超时断掉，而安静正是对话里的常态）。
 * 所以这里单独建一个把读超时关掉的客户端。
 */
class OkHttpRealtimeVoiceClient(
    private val httpClient: OkHttpClient = defaultClient(),
) : RealtimeVoiceClient {

    private val _state = MutableStateFlow<RealtimeConnectionState>(RealtimeConnectionState.Idle)
    override val state: StateFlow<RealtimeConnectionState> = _state.asStateFlow()

    /**
     * 事件流。
     *
     * `replay = 0` + `DROP_OLDEST`：实时音频**宁可丢一块也不能堆积** ——
     * 堆积会让声音越来越滞后（听起来像卡带），而丢一块只是「咔」一下。
     * 缓冲给 64 是给「网络抖动 + 主线程忙」留余量。
     */
    private val _events = MutableSharedFlow<RealtimeProtocol.ServerEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override fun events(): Flow<RealtimeProtocol.ServerEvent> = _events.asSharedFlow()

    private var socket: WebSocket? = null

    /**
     * 是不是我们**主动**在关。
     *
     * ## ⚠️ 这个标记不是防御性编程，是必须的
     *
     * `close()` 里要 `dispatcher.cancelAll()` 才能真正放掉连接
     * （见那里的说明），而**取消会让 OkHttp 回调 `onFailure`** ——
     * 于是顺序变成：
     * ```text
     * close() → 状态写 Closed
     *        → 取消触发 onFailure → 状态被改回 Failed（"连接断了"）
     * ```
     * 用户看到的是：自己主动停掉会话，界面上却报「连接断了」——
     * 而网络好好的。（测试里就是这么抓到的：那条用例先断言 Closed，
     * 睡 200ms 再断言一次，第二次变成 Failed。）
     */
    @Volatile
    private var closing = false

    override suspend fun connect(config: RealtimeConnectionConfig) {
        close()
        closing = false

        if (config.url.isBlank()) {
            fail("实时语音的地址是空的")
            return
        }
        if (config.apiKey.isBlank()) {
            fail("还没填实时语音的密钥")
            return
        }

        _state.value = RealtimeConnectionState.Connecting

        val request = try {
            Request.Builder()
                .url(config.url)
                .header("Authorization", "Bearer ${config.apiKey}")
                .build()
        } catch (t: Throwable) {
            // 地址不合法（少了 wss://、多了空格）在这里就会抛 —— 早报比等握手超时好。
            fail("实时语音地址不合法：${t.message}")
            return
        }

        socket = httpClient.newWebSocket(request, Listener(config.session))
    }

    override fun appendAudio(pcm: ByteArray): Boolean {
        if (pcm.isEmpty()) return true
        return send(RealtimeProtocol.encodeAudioAppend(pcm))
    }

    override fun truncate(itemId: String, audioEndMs: Long): Boolean =
        send(RealtimeProtocol.encodeTruncate(itemId, audioEndMs))

    override fun cancelResponse(): Boolean = send(RealtimeProtocol.encodeResponseCancel())

    private fun send(text: String): Boolean {
        val ws = socket
        if (ws == null) {
            // 还没连上就丢音频是正常的（刚启动的那几百毫秒）—— 记 d 级，
            // 不然日志会被刷屏。
            Logger.d(TAG) { "还没连上，丢弃一条消息" }
            return false
        }
        return ws.send(text)
    }

    /**
     * 关闭连接。
     *
     * ⚠️ **光发关闭帧是不够的**。只调 `socket.close()` 的话：
     * ```text
     * · OkHttp 的连接池里还留着那条 TCP 连接（默认保活 5 分钟）
     * · 服务端那边看到的连接也还挂着
     * ```
     * 后果分两种，都不轻：
     * ```text
     * 真机     关掉会话之后，那条连接一直占着 —— 再开会话会多一条
     * 测试     MockWebServer.shutdown() 会一直等队列排空，
     *          报「Gave up waiting for queue to shut down」
     * ```
     * （后者就是这么发现的：6 条用例全挂在这一行上，
     *  而失败信息指向 tearDown，看起来像测试写错了。）
     */
    override suspend fun close() {
        closing = true
        val ws = socket
        socket = null

        try {
            ws?.close(NORMAL_CLOSURE, "client closing")
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "发送关闭帧失败" }
        }

        // ⚠️ `close()` 之后**立刻** `cancel()`，中间不等。
        //
        // 与自建后端那条路（`OkHttpWebSocketClient.close()`）保持同一个写法 ——
        // 那里已经踩过并写下了结论：
        // > close() 只是发出关闭帧；如果对端不回应，需要 cancel() 强制释放。
        //
        // 为什么**不能**只 `close()`：
        // ```text
        // · connectionPool.evictAll() 只清**空闲**连接，而 WebSocket 是活跃的
        //   → 它不会被清掉，socket 一直开着
        // · 后果（测试里才看得见）：MockWebServer 的 dispatcher 阻塞在对这条
        //   连接的读上，shutdown() 一直等它退出 →
        //   「Gave up waiting for queue to shut down」，而失败信息指向 tearDown
        // ```
        // 为什么**不能**「等关闭握手再 cancel」：对端不回应时每次 close 都要
        // 白等满超时。实测那样写会让 13 条里挂 8 条（现在是 0 条）。
        try {
            ws?.cancel()
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "强制释放连接失败" }
        }

        // 取消在飞的请求 + 清掉空闲连接。
        httpClient.dispatcher.cancelAll()
        httpClient.connectionPool.evictAll()
        _state.value = RealtimeConnectionState.Closed
    }

    private fun fail(reason: String) {
        Logger.w(TAG) { "实时语音连接失败：$reason" }
        _state.value = RealtimeConnectionState.Failed(reason)
        // 也发一条事件 —— 上层只订阅事件流的话，不然它永远等不到反馈。
        _events.tryEmit(RealtimeProtocol.ServerEvent.Failure(reason))
    }

    private inner class Listener(
        private val session: RealtimeProtocol.SessionConfig,
    ) : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            Logger.i(TAG) { "实时语音已连接" }
            _state.value = RealtimeConnectionState.Connected
            // ⚠️ 连上之后**第一件事**就是发 session.update。
            // 不发的话用的是服务端默认值：没有系统提示词、没有服务端 VAD ——
            // 而「没有服务端 VAD」正是「又回到批式」的意思。
            webSocket.send(RealtimeProtocol.encodeSessionUpdate(session))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = RealtimeProtocol.decode(text) ?: return

            if (event is RealtimeProtocol.ServerEvent.Failure) {
                Logger.w(TAG) { "服务端报错：${event.message}" }
            }
            // `tryEmit`：缓冲满了就丢最旧的。见 `_events` 的说明。
            _events.tryEmit(event)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Logger.i(TAG) { "服务端要关闭连接：$code $reason" }
            webSocket.close(NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Logger.i(TAG) { "实时语音已关闭：$code $reason" }
            // 主动 close 也会走到这里，那时状态已经是 Closed，不要覆盖成 Failed。
            if (_state.value !is RealtimeConnectionState.Closed) {
                _state.value = RealtimeConnectionState.Closed
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            // 我们自己关的时候 `cancelAll()` 也会走到这里 —— 那不是故障，
            // 见 `closing` 的说明。不排除的话，主动停止会被报成「连接断了」。
            if (closing) {
                Logger.d(TAG) { "连接已主动关闭，忽略取消回调" }
                return
            }
            val detail = response?.code?.let { "HTTP $it" } ?: (t.message ?: t::class.java.simpleName)
            fail("连接断了（$detail）")
        }
    }

    companion object {
        private const val TAG = "RealtimeVoice"

        /** WebSocket 正常关闭码（RFC 6455）。 */
        const val NORMAL_CLOSURE = 1000


        /**
         * 给长连接用的 OkHttp 客户端。
         *
         * ⚠️ `readTimeout(0)` 是**必须的**：默认超时会把「安静 15 秒」当成断线，
         * 而对话里安静十几秒完全正常（孩子在玩、在走神）。
         * 保活靠 `pingInterval`。
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
