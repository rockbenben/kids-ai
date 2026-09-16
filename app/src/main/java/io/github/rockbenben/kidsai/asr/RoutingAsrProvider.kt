package io.github.rockbenben.kidsai.asr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * 按当前路由把调用转给对应的 provider。
 *
 * 三条路：**本机（Vosk）/ 云端（用户自己的密钥）/ 自建后端**。
 *
 * ## 路由在会话开始时锁定，中途不改
 *
 * [AsrRouting.decide] 回答的是「现在该走哪条路」，但它**只在 [open] 时求值一次**，
 * 之后整场会话都用那一条。
 *
 * 这不是偷懒，是必须的。路由是**会变的**：端侧模型要解压 44MB，
 * 装好之前 `deviceModelReady` 是 false。于是真实场景是 ——
 *
 * ```text
 * t=0.0s  用户点了「开始」
 * t=0.2s  open()  → 模型还没装好 → 走云端
 * t=0.5s  孩子开始说话 → beginUtterance() / sendAudio()...
 * t=3.0s  模型装好了 → 如果每次调用都重新判断，这一刻路由会翻到本机
 * t=3.1s  sendAudio() 发给 Vosk —— 而它从没收到过 beginUtterance
 * t=4.0s  endUtterance() 也发给 Vosk
 * ```
 *
 * 结果是**孩子说的第一句话一个字都识别不出来**，而且没有任何报错。
 * 而「第一次打开 App 就试」恰恰是每个新用户都会做的事。
 *
 * 所以锁定到会话级：本场用云端，下一场自动换成本机。代价是用户要重新点一次
 * 「开始」才用上本机识别 —— 设置页里写明了这一点（`settings_asr_device_ready`）。
 *
 * 另一种做法是「换路时补一次 `open()`」，但那要异步补、还要处理补失败，
 * 而且三条路的 `open()` 代价差得很远（自建后端会真的连一条 WebSocket）。
 * 用一场会话的时延换掉这一整类竞态，是划算的。
 *
 * ## 状态是**转发**出来的，不是转发 getter
 *
 * `AsrProvider.state` 是一个 `StateFlow`。如果这里写成
 * `get() = providers[routeProvider()]?.state ?: fallback`，那么**订阅方拿到的是
 * 某一个具体 provider 的流**，而路由之后可能换掉 —— 于是调试面板上会一直显示
 * 「云端 Ready」，实际上跑的是本机。
 *
 * 更糟的一种：订阅发生在路由翻转前后各一次，云端那条恰好是 `Failed`，
 * 界面上就会弹出一句「语音服务连不上」—— 而孩子说的话其实走本机好好的。
 *
 * 所以这里自己维护一个稳定的 `_state`，路由变化时把转发任务指向新的 provider。
 *
 * ## 另外两个必须小心的细节
 *
 * 1. **`close()` 要关掉所有路**。只关锁定那条的话，上一场会话用过的那条
 *    会留下一个没人管的会话。
 * 2. **`results()` 要合并所有路**。结果可能来自任意一条（比如上一场是云端、
 *    这一场是本机），而「一段话的结果丢了」比「多收一个结果」严重得多。
 */
class RoutingAsrProvider(
    private val providers: Map<AsrRoute, AsrProvider>,
    private val routeProvider: () -> AsrRoute,
    private val scope: CoroutineScope,
) : AsrProvider {

    /**
     * 本场会话锁定的路由。null 表示还没 [open]（或已经 [close]）——
     * 此时对外仍然按当前判断报告，好让「还没开始就已经知道会走哪条」。
     */
    private var latchedRoute: AsrRoute? = null

    /**
     * 本场会话**实际在用的**那条路；还没开始是 null。
     *
     * 暴露出来是为了让「为什么识别不出来」的提示能说实话 ——
     * 提示如果按「现在会走哪条」算，就会在模型装好那一刻消失，
     * 而这一场仍然跑在锁定的那条旧路上：用户看到横幅没了，
     * 却还是一个字都识别不出来，那正是本项目最想避免的那种状态。
     */
    val activeRoute: AsrRoute? get() = latchedRoute

    private var stateJob: Job? = null

    /** 一条路都没有时的状态（`AsrRoute.NONE`，或路由指向了一个没装配的路）。 */
    private val noRouteState = MutableStateFlow<AsrState>(AsrState.NotConfigured)

    private val _state = MutableStateFlow<AsrState>(AsrState.NotConfigured)

    /** 稳定的状态流：路由变了内容会变，但**订阅关系不变**。 */
    override val state: StateFlow<AsrState> = _state.asStateFlow()

    private fun active(): AsrProvider? = providers[latchedRoute ?: routeProvider()]

    override val name: String
        get() = active()?.name ?: "none"

    /**
     * 把状态转发任务指向当前生效的那条路。
     *
     * 不用 `flatMapLatest` + `stateIn`：那样要额外引入一个 `SharingStarted`
     * 策略，而这里「谁在生效」是显式事件（open / close），用显式的任务切换
     * 更好读，也不会因为 `SharingStarted` 的延迟启动而漏掉开头的状态。
     */
    private fun bindState() {
        stateJob?.cancel()
        stateJob = null

        val provider = active()
        if (provider == null) {
            // 一条路都没有 —— 用 `NotConfigured` 而不是 `Idle`：
            // 后者在界面上等于「正常空闲」，而那正是这个项目反复踩的坑
            // （见 `NetworkState.NOT_CONFIGURED` 的注释）。
            _state.value = AsrState.NotConfigured
            return
        }

        _state.value = provider.state.value
        stateJob = scope.launch {
            provider.state.collect { _state.value = it }
        }
    }

    override suspend fun open(sessionId: String) {
        // 求值一次，锁定整场。
        latchedRoute = routeProvider()
        bindState()
        active()?.open(sessionId)
    }

    override fun beginUtterance() {
        active()?.beginUtterance()
    }

    override fun sendAudio(audio: ByteArray) {
        active()?.sendAudio(audio)
    }

    override fun endUtterance() {
        active()?.endUtterance()
    }

    override suspend fun close() {
        stateJob?.cancel()
        stateJob = null
        latchedRoute = null

        // 全部关掉：中途换过路由的话，另一条可能还开着。
        for (provider in providers.values) {
            runCatching { provider.close() }
        }

        // 回到「还没开始」的视角：这时显示的是**下一次**会走哪条。
        bindState()
    }

    override fun results(): Flow<AsrResult> =
        merge(*providers.values.map { it.results() }.toTypedArray())
}
