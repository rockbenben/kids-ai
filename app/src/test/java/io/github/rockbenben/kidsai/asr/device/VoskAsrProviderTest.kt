package io.github.rockbenben.kidsai.asr.device

import io.github.rockbenben.kidsai.asr.AsrState
import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 端侧识别 provider 的**逻辑**（用假的识别器驱动，跑在 JVM 上）。
 *
 * ## 为什么需要这一组
 *
 * `org.vosk.Recognizer` 是 JNI 包装，构造它会加载原生库 —— 在 JVM 上必然失败。
 * 所以这个 provider 里那些**真正会出错的时序逻辑**以前一行都测不到：
 * 复位、中间结果限流、最终结果什么时候推出去。
 *
 * 而真机刚给过一次教训（端侧识别一个字都没有）。那次根因在别处，
 * 但它暴露了「只能靠真机验证」的代价 —— **出了问题没法用测试把范围缩小**，
 * 只能靠猜。所以把原生调用收进 [VoskEngine]，用假实现把逻辑跑一遍。
 *
 * 这一组里最关键的是「最终结果必须被推出去」：孩子说了话、
 * 屏幕上却一个字都没有 —— 那正是真机上报的现象。
 *
 * ## 为什么是 runBlocking 而不是 runTest
 *
 * 结果流是 `replay = 0` 的 SharedFlow，**必须先订阅再触发**。
 * 订阅发生在另一个线程上，用 `runTest` 的虚拟时间没法可靠地表达
 * 「订阅已经建立」这件事 —— 于是只能睡一个估算时长，而那种写法
 * 在机器快慢不同时会偶发失败。这里用真实线程 + `awaitUntil`
 * （等一个**真实条件**，而不是等一个猜出来的时长）。
 */
class VoskAsrProviderTest {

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
     * 假的识别器：记录调用，并按脚本返回 partial / final。
     *
     * 它**刻意不模拟 Vosk 的识别能力**（那要真模型），只模拟「返回什么字符串」——
     * 而被测的正是「拿到字符串之后做了什么」。
     */
    private class FakeEngine(
        var partial: String = "",
        var final: String = "",
    ) : VoskEngine {
        val calls = mutableListOf<String>()
        var acceptedBytes = 0

        override fun acceptWaveForm(audio: ByteArray, length: Int) {
            calls += "accept($length)"
            acceptedBytes += length
        }

        override fun partialResult(): String {
            calls += "partial"
            return partial
        }

        override fun finalResult(): String {
            calls += "final"
            return final
        }

        override fun reset() {
            calls += "reset"
        }

        override fun close() {
            calls += "close"
        }
    }

    /** 一个永远准备不出识别器的 provider —— 走的是模型缺失那条真实路径。 */
    private fun provider() = VoskAsrProvider(prepareEngine = { null })

    private fun providerWith(engine: VoskEngine?) = VoskAsrProvider(prepareEngine = { engine })

    /**
     * 收集到的识别文字。
     *
     * 用线程安全的实现：收集发生在 `Dispatchers.Default` 的线程上，
     * 而断言在测试线程上读 —— 普通 `ArrayList` 在这种跨线程读写下
     * 靠的是运气（没有 happens-before 保证），偶尔会「读不到刚加进去的元素」。
     */
    private val collected = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** 与 [collected] 一一对应的置信度（null = 这条路给不出）。 */
    private val confidences = java.util.concurrent.CopyOnWriteArrayList<Float?>()

    /**
     * 开始收集识别结果，**同步**建立订阅。
     *
     * ⚠️ `CoroutineStart.UNDISPATCHED` 是必须的，不是优化。
     *
     * `results()` 是 **replay = 0** 的 SharedFlow：普通 `launch` 是异步的，
     * 订阅晚于第一次推送就会把它丢掉。这个坑在本项目里踩过一次，
     * 一次修掉了 19 个用例。
     *
     * 我在这里又踩了一次，而且踩得更绕：第一版是「先喂一块音频、收到它
     * 就说明订阅建好了」—— 但那个试探本身就在同一个竞态里，
     * 于是测试偶发失败，报错还是「订阅没有建立」。
     * 用 UNDISPATCHED 让订阅**在 launch 返回前就建立**，这个竞态就不存在了。
     */
    private fun startCollecting(p: VoskAsrProvider) {
        collected.clear()
        confidences.clear()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            p.results().collect {
                collected += it.text
                confidences += it.confidence
            }
        }
    }

    // -----------------------------------------------------------------------
    // 降级路径（识别器拿不到）
    // -----------------------------------------------------------------------

    @Test
    fun `模型加载不了时报 Failed —— 必须是「坏」而不是「没配」`() = runBlocking {
        // 两个状态都不是 `Idle`（它在界面上等于「正常空闲」），但
        // **Failed 与 NotConfigured 的区别是真机上踩出来的**：
        //
        //     NotConfigured -> 对话页**不会**弹横幅 -> 界面一声不响
        //     Failed        -> 横幅说出「本机识别模型加载失败，可以换一家云端」
        //
        // 而本机识别这条路根本没有「配置」可言 —— 拿不到识别器就是坏了。
        val p = provider()

        p.open("s1")

        val state = p.state.value
        assertTrue("应当是 Failed，实际是 $state", state is AsrState.Failed)
        assertTrue(
            "消息要可照做 —— 只说「失败」的话用户只能卸载重装。实际：" +
                (state as AsrState.Failed).message,
            state.message.contains("设置"),
        )
    }

    @Test
    fun `模型加载不了时，整条生命周期都不能抛`() = runBlocking {
        // 从 open 到 close 走一遍，每一步都必须安全地什么都不做。
        val p = provider()

        p.open("s1")
        p.beginUtterance()
        p.sendAudio(ByteArray(320))
        p.endUtterance()
        p.close()

        assertEquals(AsrState.Idle, p.state.value)
    }

    @Test
    fun `没开会话就直接喂音频 —— 不能抛，也不能产出结果`() = runBlocking {
        // 真实可能发生：`RoutingAsrProvider` 在路由切换的瞬间，
        // 音频可能落在一个还没 `open()` 的 provider 上。
        val p = provider()

        p.beginUtterance()
        p.sendAudio(ByteArray(320))
        p.endUtterance()

        assertEquals(
            "没有识别器时不该产出任何结果",
            null,
            withTimeoutOrNull(200) { p.results().first() },
        )
    }

    @Test
    fun `一次 open 只准备一次识别器 —— 构造它要几百毫秒`() = runBlocking {
        var preparations = 0
        val p = VoskAsrProvider(
            prepareEngine = {
                preparations++
                FakeEngine()
            },
        )

        p.open("s1")
        p.open("s1")
        p.open("s2")

        assertEquals("同一进程里只该准备一次", 1, preparations)
    }

    @Test
    fun `close 不释放原生识别器 —— 用户随时会再点一次开始`() = runBlocking {
        // 释放了的话，下一次会话要重新加载解码图（几百毫秒），
        // 而本机识别是默认那条路 —— 每次都付这个代价没有意义。
        val engine = FakeEngine()
        val p = providerWith(engine)

        p.open("s1")
        p.close()

        assertTrue("不该 close 原生识别器，实际调用：${engine.calls}", "close" !in engine.calls)

        p.open("s2")
        assertEquals("再开一次仍然就绪", AsrState.Ready, p.state.value)
    }

    @Test
    fun `名字是稳定的 —— 调试面板与指标上报都靠它区分是哪条路`() = runBlocking {
        assertEquals("vosk-on-device", provider().name)
        assertEquals(VoskAsrProvider.NAME, provider().name)
    }

    // -----------------------------------------------------------------------
    // 正常路径：孩子说了话，文字必须出来
    // -----------------------------------------------------------------------

    @Test
    fun `最终结果会被推出去 —— 「一个字都没有」的反面`() = runBlocking {
        // 这一条是整个端侧链路最要紧的断言：孩子说了一句话，屏幕上必须有字。
        val engine = FakeEngine()
        val p = providerWith(engine)
        p.open("s1")
        startCollecting(p)

        engine.final = """{"text" : "爸爸今天给我买了一个奥特曼"}"""
        p.beginUtterance()
        p.sendAudio(ByteArray(1024))
        p.endUtterance()

        awaitUntil(timeoutMs = 2_000, message = "孩子说了话却没有任何结果 —— 真机上报的正是这个现象") {
            collected.contains("爸爸今天给我买了一个奥特曼")
        }
    }

    @Test
    fun `中间结果会推出去，而且文字没变时不重复推`() = runBlocking {
        val engine = FakeEngine()
        val p = providerWith(engine)
        p.open("s1")
        // ⚠️ 必须先建立订阅。第一块音频推出去的那次如果没人听，
        // 会被 replay=0 的 SharedFlow 直接丢掉 —— 而丢掉的后果是
        // **后面 4 块全被「文字没变」的过滤拦下**，于是永远等不到结果。
        // （这个坑我在写这一条时就踩了一次。）
        startCollecting(p)

        engine.partial = """{"partial" : "爸爸今天"}"""
        p.beginUtterance()
        repeat(5) { p.sendAudio(ByteArray(1024)) }

        awaitUntil(timeoutMs = 2_000) { collected.isNotEmpty() }
        // 再给一点时间让「重复推送」有机会发生（如果代码写错的话）
        Thread.sleep(100)

        assertEquals(
            "文字没变时重复推送会把上游的状态机刷爆（音频每秒来 50 块）",
            listOf("爸爸今天"),
            collected,
        )
    }

    @Test
    fun `最终结果带上 Vosk 算出来的真实置信度`() = runBlocking {
        // 本机识别是三条路里**唯一**能给出真实置信度的（Vosk 的最终结果带逐词 conf）。
        // 原来这里填的是写死的 0.85 —— 那个数字会被调试面板当成测量结果显示出来，
        // 而方案 §20 又要求 TurnDetector 考虑置信度：拿编出来的数参与判断更糟。
        val engine = FakeEngine()
        val p = providerWith(engine)
        p.open("s1")
        startCollecting(p)

        engine.final = """{"text":"你好","result":[{"conf":0.8},{"conf":0.6}]}"""
        p.beginUtterance()
        p.sendAudio(ByteArray(1024))
        p.endUtterance()

        awaitUntil(timeoutMs = 2_000) { collected.isNotEmpty() }
        assertEquals(0.7f, confidences.last()!!, 0.001f)
    }

    @Test
    fun `中间结果的置信度是 null —— 不编一个数`() = runBlocking {
        // Vosk 的中间结果里根本没有 conf 字段。填 0.5 的话，调试面板上会出现一个
        // 「看起来是测量结果」的常数；而填 0f 更糟 —— 会被下游当成「置信度极低」。
        val engine = FakeEngine()
        val p = providerWith(engine)
        p.open("s1")
        startCollecting(p)

        engine.partial = """{"partial" : "你好"}"""
        p.beginUtterance()
        p.sendAudio(ByteArray(1024))

        awaitUntil(timeoutMs = 2_000) { collected.isNotEmpty() }
        assertNull("中间结果给不出置信度，应当是 null", confidences.last())
    }

    @Test
    fun `beginUtterance 会复位识别器 —— 免得上一句混进这一句`() = runBlocking {
        // 复位这一步必须在：barge-in 那条路径上 `endUtterance` 可能没被调到。
        val engine = FakeEngine()
        val p = providerWith(engine)
        p.open("s1")

        p.beginUtterance()

        assertTrue("必须复位，实际调用：${engine.calls}", "reset" in engine.calls)
    }

    @Test
    fun `最终结果是空白时不推 —— 不要往屏幕上打空字符串`() = runBlocking {
        val engine = FakeEngine()
        val p = providerWith(engine)
        p.open("s1")
        startCollecting(p)

        engine.final = """{"text" : "   "}"""
        p.beginUtterance()
        p.sendAudio(ByteArray(1024))
        p.endUtterance()

        // 等一小会儿确认它**没有**推出来。这里用睡眠是对的：
        // 要断言的是「什么都没发生」，而「什么都没发生」没有可等的条件。
        Thread.sleep(200)
        assertEquals("空白结果不该推出去", emptyList<String>(), collected)
    }

    @Test
    fun `空音频块直接忽略`() = runBlocking {
        val engine = FakeEngine()
        val p = providerWith(engine)
        p.open("s1")

        p.beginUtterance()
        p.sendAudio(ByteArray(0))

        assertEquals(
            "空块不该喂给原生（Vosk 对 0 长度的行为没有保证）",
            0,
            engine.acceptedBytes,
        )
    }

    @Test
    fun `音频会被原样喂给原生，长度不错`() = runBlocking {
        val engine = FakeEngine()
        val p = providerWith(engine)
        p.open("s1")

        p.beginUtterance()
        p.sendAudio(ByteArray(1024))
        p.sendAudio(ByteArray(512))

        assertEquals(1536, engine.acceptedBytes)
    }
}
