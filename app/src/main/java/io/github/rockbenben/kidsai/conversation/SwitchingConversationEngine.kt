package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.ChatMessage
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 按设置**切换**底层引擎（批式 ⇄ 实时）。
 *
 * ## 为什么需要它
 *
 * `AppContainer` 只建一次，而用户会随时改「用哪种模式」——
 * 直接把某一种引擎在容器里定死的话，改完设置必须重启 App，
 * 而**不会有任何提示**（这个项目已经踩过一次同类坑：`WebSocketClient.serverUrl`
 * 曾是构造时定死，装好的 APK 改不了地址）。
 *
 * ## 它自己持有三个 flow，而不是直接转发
 *
 * UI 只 `collect` 一次。直接转发「当前引擎的 flow」的话，
 * 切换引擎之后 UI 还在订阅**旧引擎**的状态 —— 界面就此静止，
 * 而且没有任何报错。所以这里自己持有 `MutableStateFlow`，
 * 把当前引擎的状态**镜像**进来。
 *
 * ## 切换发生在 `start()`，不在设置改变的那一刻
 *
 * 会话跑到一半换引擎的话，麦克风、播放器、连接都要换手 ——
 * 而那会在用户说话说到一半时发生。所以规则是：
 * **设置改了立刻记下，下一次 `start()` 生效**。
 */
class SwitchingConversationEngine(
    /** 按当前设置造一个批式引擎。 */
    private val batchEngineFactory: () -> ConversationEngine,
    /** 按当前设置造一个实时引擎。 */
    private val realtimeEngineFactory: () -> ConversationEngine,
    /**
     * 现在该用哪种模式。
     *
     * 每次 `start()` 读一次 —— 不要构造时快照，见类注释。
     */
    private val useRealtime: () -> Boolean,
    private val scope: CoroutineScope,
) : ConversationEngine {

    private val _state = MutableStateFlow<ConversationState>(ConversationState.Idle)
    private val _debug = MutableStateFlow(ConversationDebugState())
    private val _transcript = MutableStateFlow<List<ChatMessage>>(emptyList())

    override fun observeState(): StateFlow<ConversationState> = _state.asStateFlow()
    override fun observeDebugState(): StateFlow<ConversationDebugState> = _debug.asStateFlow()
    override fun observeTranscript(): StateFlow<List<ChatMessage>> = _transcript.asStateFlow()

    /** 当前正在跑的引擎。没在跑时为 null。 */
    private var active: ConversationEngine? = null
    private var mirrorJobs: List<Job> = emptyList()

    /** 当前跑的是不是实时模式（调试面板与日志用）。 */
    @Volatile
    var isRealtime: Boolean = false
        private set

    override fun start() {
        val wantRealtime = useRealtime()

        if (active != null && wantRealtime == isRealtime) {
            // ⚠️ **交给引擎自己**，不要在这里 return。
            //
            // 第一版写的是「模式没变就直接 return」，注释还写着「且正在运行」——
            // 而它**没有检查在不在运行**。于是：
            // ```text
            // start() → 建引擎、开跑
            // stop()  → 引擎停了（active 留着，这样不用重建）
            // start() → 直接 return ✗ 再也起不来
            // ```
            // 表现是「点了开始没反应」—— 而这个项目最忌讳的就是这个。
            //
            // 底层引擎自己都有「重复调用是安全的」语义（在跑就忽略，
            // 不在跑就重新起），所以直接转发即可。
            active!!.start()
            return
        }

        // 换模式：先把旧的收掉。
        if (active != null) {
            Logger.i(TAG) { "切换模式：${modeName()} → ${if (wantRealtime) "实时" else "批式"}" }
            stopActive()
        }

        isRealtime = wantRealtime
        val engine = try {
            if (wantRealtime) realtimeEngineFactory() else batchEngineFactory()
        } catch (t: Throwable) {
            // 造不出来（比如实时那条路的依赖没装配好）不能崩 ——
            // 状态机必须是可恢复的（方案 §84）。
            Logger.e(TAG, t) { "创建${modeName()}引擎失败" }
            // ⚠️ 这里**不能拼 `t.message`**。
            //
            // 它原来写的是「启动失败：${t.message ?: 类名}」，而这句话会
            // 1) 以红字显示在会话界面上；2) 经 `lastError` 进「复制诊断信息」
            // —— 后者是要**贴出去**的。而 `t.message` 可能是 OkHttp 的
            // 「Failed to connect to /192.168.1.5:8080」之类，
            // 既不是中文，还可能带上内网地址（方案 §55 / §56）。
            //
            // 只留**类名**：不含内容，却是从用户手机上唯一能拿到的线索。
            _state.value = ConversationState.Error(
                "启动失败（${t::class.java.simpleName}）—— 去「设置」里看看这一栏配好了没有",
            )
            return
        }

        active = engine
        mirror(engine)
        engine.start()
    }

    override fun stop() {
        // 不置 `active = null`：留着它，这样「再点一次开始」不会白白重建 ——
        // 而模式变了的话 `start()` 自己会收掉它。
        active?.stop()
        _state.value = ConversationState.Idle
    }

    override fun interrupt() {
        active?.interrupt()
    }

    override fun release() {
        stopActive()
    }

    private fun stopActive() {
        mirrorJobs.forEach { it.cancel() }
        mirrorJobs = emptyList()
        active?.stop()
        active?.release()
        active = null
        _state.value = ConversationState.Idle
        _debug.value = ConversationDebugState()
        _transcript.value = emptyList()
    }

    /**
     * 把某个引擎的三个状态镜像进来。
     *
     * ⚠️ 用 `UNDISPATCHED`：`launch` 默认是异步的，而 `StateFlow` 有当前值 ——
     * 晚一拍订阅的后果是「切过去之后第一帧状态没镜像过来」，
     * 界面会短暂停在旧状态。这个坑这个项目已经踩过三次。
     */
    private fun mirror(engine: ConversationEngine) {
        mirrorJobs = listOf(
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.observeState().collect { _state.value = it }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.observeDebugState().collect { _debug.value = it }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.observeTranscript().collect { _transcript.value = it }
            },
        )
    }

    private fun modeName(): String = if (isRealtime) "实时" else "批式"

    companion object {
        private const val TAG = "EngineSwitch"
    }
}
