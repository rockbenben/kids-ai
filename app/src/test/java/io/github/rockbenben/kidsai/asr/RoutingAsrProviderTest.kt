package io.github.rockbenben.kidsai.asr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 三条路之间的转发与**锁定**。
 *
 * 这一组守的是一类只在时序上才出现的 bug：路由在**同一句话中间**变化。
 * 真实场景是「用户刚装好 App，点了开始就说话，而端侧模型还在解压」——
 * 那是每个新用户都会走的一条路。
 *
 * 用假 provider 记录收到的调用，因此断言的是「调用到底发给了谁」，
 * 而不是「代码里写了什么」。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoutingAsrProviderTest {

    /**
     * 只记录调用，不做任何事。
     *
     * `state` 用真实的 `MutableStateFlow`，因为「状态是转发出来的」
     * 本身就是被测行为之一。
     */
    private class RecordingProvider(
        override val name: String,
    ) : AsrProvider {
        val calls = mutableListOf<String>()
        val stateFlow = MutableStateFlow<AsrState>(AsrState.Idle)
        override val state: StateFlow<AsrState> = stateFlow
        private val resultsFlow = MutableSharedFlow<AsrResult>()

        override suspend fun open(sessionId: String) {
            calls += "open($sessionId)"
        }

        override fun beginUtterance() {
            calls += "begin"
        }

        override fun sendAudio(audio: ByteArray) {
            calls += "audio(${audio.size})"
        }

        override fun endUtterance() {
            calls += "end"
        }

        override suspend fun close() {
            calls += "close"
        }

        override fun results(): Flow<AsrResult> = resultsFlow
    }

    private class Fixture(scope: CoroutineScope) {
        val onDevice = RecordingProvider("device")
        val cloud = RecordingProvider("cloud")
        val backend = RecordingProvider("backend")

        /** 可变的「现在该走哪条」—— 测试用它模拟模型装好那一刻。 */
        var route: AsrRoute = AsrRoute.CLOUD

        val routing = RoutingAsrProvider(
            providers = mapOf(
                AsrRoute.ON_DEVICE to onDevice,
                AsrRoute.CLOUD to cloud,
                AsrRoute.BACKEND to backend,
            ),
            routeProvider = { route },
            scope = scope,
        )
    }

    /**
     * 用 `UnconfinedTestDispatcher`：状态转发是 `scope.launch { collect }`，
     * 用标准调度器的话要手动推进调度器才能看到状态变化 ——
     * 那会让每条断言都先写一行「推进调度器」，而漏写的那条会以
     * 「状态没更新」的形式失败，看起来像是被测代码的问题。
     */
    private fun TestScope.fixture() =
        Fixture(CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

    // -----------------------------------------------------------------------

    @Test
    fun `按当前路由转发`() = runTest {
        val f = fixture()

        f.routing.open("s1")
        f.routing.beginUtterance()
        f.routing.sendAudio(ByteArray(10))
        f.routing.endUtterance()

        assertEquals(listOf("open(s1)", "begin", "audio(10)", "end"), f.cloud.calls)
        assertEquals("不该碰到别的路", emptyList<String>(), f.onDevice.calls)
    }

    @Test
    fun `路由在一句话中间变了，整句话仍然发给原来那条`() = runTest {
        // 这是整组里最重要的一条。
        //
        // 真实时序：open() 时模型还没解压完 → 走云端；孩子说话说到一半，
        // 模型装好了。如果每次调用都重新判断路由，begin 会发给云端、
        // audio/end 发给本机 —— 而本机从没收到过 begin。
        // 结果：孩子说的这句话**一个字都识别不出来**，且没有任何报错。
        val f = fixture()

        f.routing.open("s1") // 锁定云端
        f.routing.beginUtterance()

        f.route = AsrRoute.ON_DEVICE // 模型装好了

        f.routing.sendAudio(ByteArray(10))
        f.routing.endUtterance()

        assertEquals(listOf("open(s1)", "begin", "audio(10)", "end"), f.cloud.calls)
        assertEquals("本机不该收到任何调用 —— 它没收到过 begin", emptyList<String>(), f.onDevice.calls)
    }

    @Test
    fun `下一场会话才切到新路由`() = runTest {
        val f = fixture()

        f.routing.open("s1")
        f.routing.beginUtterance()
        f.routing.endUtterance()

        f.route = AsrRoute.ON_DEVICE
        f.routing.open("s2") // 新会话 —— 这时才重新判断
        f.routing.beginUtterance()

        assertEquals(listOf("open(s2)", "begin"), f.onDevice.calls)
    }

    @Test
    fun `close 关掉所有路 —— 换过路由的那条也要关`() = runTest {
        // 只关锁定那条的话，上一场用过的那条会留下一个没人管的会话
        // （自建后端那条是一条真的 WebSocket）。
        val f = fixture()

        f.routing.open("s1") // 云端
        f.route = AsrRoute.BACKEND
        f.routing.open("s2") // 后端
        f.routing.close()

        assertEquals(listOf("open(s1)", "close"), f.cloud.calls)
        assertEquals(listOf("open(s2)", "close"), f.backend.calls)
        assertEquals(listOf("close"), f.onDevice.calls)
    }

    @Test
    fun `close 之后回到「还没开始」的视角`() = runTest {
        val f = fixture()

        f.routing.open("s1")
        f.routing.close()
        f.route = AsrRoute.ON_DEVICE
        f.routing.open("s2")

        // 开头那个 `close` 是 `close()` 关掉所有路留下的 —— 见上一条。
        assertEquals(listOf("close", "open(s2)"), f.onDevice.calls)
    }

    @Test
    fun `状态跟着当前生效的那条路走`() = runTest {
        val f = fixture()

        f.routing.open("s1") // 云端
        f.cloud.stateFlow.value = AsrState.Ready

        assertEquals(AsrState.Ready, f.routing.state.value)
    }

    @Test
    fun `状态是稳定的一条流 —— 路由换了，同一个订阅也能看到新状态`() = runTest {
        // 如果 `state` 写成 `get() = providers[route]?.state`，订阅方拿到的
        // 是**某一个 provider 的流**。路由换了之后，界面上会一直显示旧那条的
        // 状态：明明在跑本机，却显示「云端 Ready」；
        // 更糟的是云端那条恰好是 Failed 时，会弹出一句假的「语音服务连不上」。
        val f = fixture()

        // 取一次，之后一直用这一条 —— 模拟 ConversationEngine 在会话开始前
        // 就订阅好了 `asrEngine.state` 的实际情况。
        val subscription = f.routing.state

        f.routing.open("s1") // 云端
        f.cloud.stateFlow.value = AsrState.Failed("云端连不上")
        assertEquals(AsrState.Failed("云端连不上"), subscription.value)

        // 换一场会话，切到本机
        f.routing.close()
        f.route = AsrRoute.ON_DEVICE
        f.routing.open("s2")
        f.onDevice.stateFlow.value = AsrState.Ready

        assertEquals(
            "同一个订阅必须跟着生效的那条路走，而不是停在旧那条上",
            AsrState.Ready,
            subscription.value,
        )
    }

    @Test
    fun `没有任何路可用时报 NotConfigured，而不是 Idle`() = runTest {
        // `Idle` 在界面上等于「正常空闲」，而真相是「识别不了」——
        // 这个项目反复踩的就是这一类「看起来正常」的静默状态。
        val f = fixture()

        f.route = AsrRoute.NONE
        f.routing.open("s1")

        assertEquals(AsrState.NotConfigured, f.routing.state.value)
        assertEquals("none", f.routing.name)
    }

    // -----------------------------------------------------------------------
    // 对外暴露「本场在走哪条」—— 降级提示靠它说实话
    // -----------------------------------------------------------------------

    @Test
    fun `activeRoute 在开始前与结束后都是 null —— 那两段时间没有「本场」`() = runTest {
        val f = fixture()

        assertEquals("还没开始，没有「本场」可言", null, f.routing.activeRoute)

        f.routing.open("s1")
        assertEquals(AsrRoute.CLOUD, f.routing.activeRoute)

        f.route = AsrRoute.ON_DEVICE
        assertEquals("路由变了，但本场没变", AsrRoute.CLOUD, f.routing.activeRoute)

        f.routing.close()
        assertEquals("会话结束，回到「没有本场」", null, f.routing.activeRoute)
    }

    @Test
    fun `activeRoute 不会跟着路由漂 —— 否则「为什么识别不出来」的提示会提前消失`() = runTest {
        // 这条是给降级横幅用的。
        //
        // 场景：用户只选了本机识别，模型还在解压 → 本场锁定 NONE。
        // 几秒后模型装好。如果提示按「现在会走哪条」算，它此刻会消失 ——
        // 而这一场仍然走 NONE，孩子说什么都不会有反应。
        // 用户看到横幅没了却还是没反应，正是本项目最想避免的那种状态。
        val f = fixture()

        f.route = AsrRoute.NONE
        f.routing.open("s1")
        assertEquals(AsrRoute.NONE, f.routing.activeRoute)

        // 模型装好了 —— 下一场会走本机，但**本场仍然**是 NONE
        f.route = AsrRoute.ON_DEVICE
        assertEquals(AsrRoute.NONE, f.routing.activeRoute)
    }
}
