package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.ai.ChatMessage
import io.github.rockbenben.kidsai.ai.Role
import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 按设置切换引擎的那一层。
 *
 * ## 为什么值得单独测
 *
 * 它夹在「用户点的开始/结束」和「真正干活的引擎」之间，而**它的 bug
 * 全部表现为「界面不动」**：
 * ```text
 * 该转发的没转发   → 点了开始没反应
 * 该重建的没重建   → 改了设置还是走老路
 * 该收掉的没收掉   → 两个引擎抢麦克风
 * ```
 * 三种都没有报错，只有沉默。
 */
class SwitchingConversationEngineTest {

    private lateinit var scope: CoroutineScope

    /** 记录被调用的次数，用来断言「有没有真的转发下去」。 */
    private class FakeEngine(
        private val name: String,
        private val calls: MutableList<String>,
    ) : ConversationEngine {

        private val _state = MutableStateFlow<ConversationState>(ConversationState.Idle)
        private val _debug = MutableStateFlow(ConversationDebugState())
        private val _transcript = MutableStateFlow<List<ChatMessage>>(emptyList())

        override fun observeState(): StateFlow<ConversationState> = _state.asStateFlow()
        override fun observeDebugState(): StateFlow<ConversationDebugState> = _debug.asStateFlow()
        override fun observeTranscript(): StateFlow<List<ChatMessage>> = _transcript.asStateFlow()

        override fun start() {
            calls += "$name.start"
            _state.value = ConversationState.Listening
        }

        override fun stop() {
            calls += "$name.stop"
            _state.value = ConversationState.Idle
        }

        override fun interrupt() {
            calls += "$name.interrupt"
        }

        override fun release() {
            calls += "$name.release"
        }

        /** 模拟引擎自己报的状态（用来验证镜像）。 */
        fun emitState(state: ConversationState) {
            _state.value = state
        }

        fun emitDebug(debug: ConversationDebugState) {
            _debug.value = debug
        }

        fun emitTranscript(messages: List<ChatMessage>) {
            _transcript.value = messages
        }
    }

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val calls = mutableListOf<String>()
    private var useRealtime = false

    /** 最近造出来的批式引擎。用来制造「上一场的痕迹」。 */
    private var batchEngine: FakeEngine? = null

    /** 工厂被调用的次数 —— 也就是「造过几个引擎」。 */
    private var builtCount = 0

    private fun engine() = SwitchingConversationEngine(
        batchEngineFactory = {
            builtCount++
            FakeEngine("batch", calls).also { batchEngine = it }
        },
        realtimeEngineFactory = {
            builtCount++
            FakeEngine("realtime", calls)
        },
        useRealtime = { useRealtime },
        scope = scope,
    )

    // -----------------------------------------------------------------------
    // 路由
    // -----------------------------------------------------------------------

    @Test
    fun `默认走批式那条路`() {
        val switching = engine()
        switching.start()

        assertEquals(listOf("batch.start"), calls)
        assertFalse(switching.isRealtime)
    }

    @Test
    fun `设置打开实时之后就走实时`() {
        useRealtime = true

        val switching = engine()
        switching.start()

        assertEquals(listOf("realtime.start"), calls)
        assertTrue(switching.isRealtime)
    }

    // -----------------------------------------------------------------------
    // ★ 这条守的是「点了开始没反应」
    // -----------------------------------------------------------------------

    @Test
    fun `停下来之后还能再开始 —— 而且用的是同一个引擎`() {
        // ## 这条守的是一个真 bug
        //
        // 第一版 `start()` 里写的是「模式没变就直接 return」，注释还写着
        // 「且正在运行」—— 而它**没有检查在不在运行**。于是：
        // ```text
        // start() → 建引擎、开跑
        // stop()  → 引擎停了（active 留着）
        // start() → 直接 return ✗ 再也起不来
        // ```
        // 表现是「点了开始没反应」—— 而这个项目最忌讳的就是这个。
        val switching = engine()

        switching.start()
        switching.stop()
        switching.start()

        assertEquals(
            "第二次开始必须真的转发下去；而且要复用同一个引擎（不重建）",
            listOf("batch.start", "batch.stop", "batch.start"),
            calls,
        )
    }

    @Test
    fun `模式没变时不会重建引擎`() {
        // 重建会把麦克风与连接全部换手，而用户只是又点了一次「开始」。
        val switching = engine()

        switching.start()
        switching.stop()
        switching.start()

        // ⚠️ 数的是**工厂被调用几次**，不是 `start` 出现几次 ——
        // 同一个引擎会被 start 两次（停完再开始），那是正常的。
        // 第一版这里写的是 `calls.count { it == "batch.start" } == 1`，
        // 于是把「复用同一个引擎」这个正确的行为判成了失败。
        assertEquals("只应该造过一个引擎", 1, builtCount)
    }

    @Test
    fun `换了模式会把旧引擎收掉，再建新的`() {
        val switching = engine()
        switching.start()

        useRealtime = true
        switching.start()

        assertEquals(
            "旧引擎必须 stop + release（否则两个引擎抢麦克风），然后才建新的",
            listOf("batch.start", "batch.stop", "batch.release", "realtime.start"),
            calls,
        )
        assertTrue(switching.isRealtime)
    }

    @Test
    fun `换回批式也能收干净`() {
        useRealtime = true
        val switching = engine()
        switching.start()

        useRealtime = false
        switching.start()

        assertEquals(
            listOf("realtime.start", "realtime.stop", "realtime.release", "batch.start"),
            calls,
        )
        assertFalse(switching.isRealtime)
    }

    // -----------------------------------------------------------------------
    // 转发
    // -----------------------------------------------------------------------

    @Test
    fun `打断会转发给当前那个引擎`() {
        val switching = engine()
        switching.start()

        switching.interrupt()

        assertEquals(listOf("batch.start", "batch.interrupt"), calls)
    }

    @Test
    fun `停下来会转发给当前那个引擎`() {
        val switching = engine()
        switching.start()
        switching.stop()

        assertEquals(listOf("batch.start", "batch.stop"), calls)
        assertEquals(ConversationState.Idle, switching.observeState().value)
    }

    // -----------------------------------------------------------------------
    // 镜像 —— UI 只 collect 一次，所以这一层必须自己持有状态
    // -----------------------------------------------------------------------

    @Test
    fun `当前引擎的状态会被镜像出来`() = runBlocking {
        // ⚠️ 不能直接转发「当前引擎的 flow」：切换之后 UI 还订阅着**旧引擎**，
        // 界面就此静止，而且没有任何报错。
        val switching = engine()
        val batch = FakeEngine("batch", calls)
        val realtime = FakeEngine("realtime", calls)
        val s = SwitchingConversationEngine(
            batchEngineFactory = { batch },
            realtimeEngineFactory = { realtime },
            useRealtime = { useRealtime },
            scope = scope,
        )
        s.start()

        batch.emitState(ConversationState.ChildSpeaking())
        awaitUntil(2_000) { s.observeState().value is ConversationState.ChildSpeaking }

        batch.emitDebug(ConversationDebugState(realtimeProvider = "x"))
        awaitUntil(2_000) { s.observeDebugState().value.realtimeProvider == "x" }

        batch.emitTranscript(listOf(ChatMessage(Role.CHILD, "恐龙是什么", 0L)))
        awaitUntil(2_000) { s.observeTranscript().value.size == 1 }

        // 切换之后，镜像必须跟到新引擎上 —— 这条才是关键。
        useRealtime = true
        s.start()
        realtime.emitState(ConversationState.Speaking("你好"))

        awaitUntil(2_000) { s.observeState().value is ConversationState.Speaking }
    }

    @Test
    fun `切换时会把上一场的痕迹清掉，不留给下一场`() = runBlocking {
        // 不清的话：切到实时模式之后，界面上还挂着上一场批式对话的字 ——
        // 而那一场已经结束了。
        val switching = engine()
        switching.start()

        // 先让上一场留下痕迹，否则「有没有清掉」是测不出来的（空对空永远相等）
        batchEngine!!.emitTranscript(
            listOf(ChatMessage(Role.CHILD, "上一场说的话", 1L)),
        )
        awaitUntil(3_000) { switching.observeTranscript().value.isNotEmpty() }

        useRealtime = true
        switching.start()

        // ⚠️ 这里**不能**断言状态是 `Idle`。
        //
        // `start()` 会立刻把新引擎起起来，而假引擎的 `start()` 是**同步**
        // 把状态置成 `Listening` 的 —— `stopActive()` 里那句
        // `_state.value = Idle` 只是**瞬时**的，镜像协程随后就把新引擎的
        // `Listening` 写进来了。
        //
        // 原来断言 `Idle`，只在「镜像协程恰好还没跑」时成立 —— 一处**竞态**。
        // 实测全量跑时偶发：`expected:<Idle> but was:<Listening>`。
        // 而这条用例真正要守的是「**上一场的痕迹不留给下一场**」：
        assertTrue(
            "旧引擎必须被停掉并释放，否则两个引擎会抢麦克风。实际：$calls",
            calls.contains("batch.stop") && calls.contains("batch.release"),
        )
        assertTrue("新引擎必须被起起来。实际：$calls", calls.contains("realtime.start"))

        // 转录必须真的被清掉（这一条现在有内容可清，所以不再是空对空）
        awaitUntil(3_000) { switching.observeTranscript().value.isEmpty() }
        // 状态最终是新引擎的，而不是上一场遗留的
        awaitUntil(3_000) {
            switching.observeState().value is ConversationState.Listening
        }
    }

    // -----------------------------------------------------------------------
    // 失败路径
    // -----------------------------------------------------------------------

    @Test
    fun `引擎造不出来时进可恢复的错误，而不是崩`() {
        // 状态机必须是可恢复的（方案 §84）。这里模拟「实时那条路的依赖
        // 没装配好」—— 用户会看到一句话，而不是闪退。
        val switching = SwitchingConversationEngine(
            batchEngineFactory = { error("批式引擎造不出来") },
            realtimeEngineFactory = { error("不该走到这里") },
            useRealtime = { false },
            scope = scope,
        )

        switching.start()

        val state = switching.observeState().value
        assertTrue("实际 $state", state is ConversationState.Error)

        val message = (state as ConversationState.Error).message

        // ## ⚠️ 下面这段断言 2026-09-19 **反过来了**
        //
        // 它原来断言的是「错误里要带上原因」（`message.contains("造不出来")`）——
        // 也就是把 `t.message` 拼进这句话里。而那句话有两个去处：
        // ```text
        // 1. 会话界面上以红字显示 —— 给家长 / 孩子看的
        // 2. lastError → 「复制诊断信息」—— 那份报告是要**贴出去**的
        // ```
        // `t.message` 可能是 OkHttp 的「Failed to connect to /192.168.1.5:8080」
        // 之类：既不是中文，还可能带上内网地址（方案 §55 / §56）。
        assertTrue("界面上不能出现异常原文，实际：$message", !message.contains("造不出来"))
        assertTrue("要是中文，实际：$message", message.contains("启动失败"))
        assertTrue(
            "要留下类名 —— 原文进了日志，类名是从用户手机上唯一能拿到的线索，实际：$message",
            message.contains("IllegalStateException"),
        )
        assertTrue(
            "要给出路而不是只报失败，实际：$message",
            message.contains("设置"),
        )
    }
}
