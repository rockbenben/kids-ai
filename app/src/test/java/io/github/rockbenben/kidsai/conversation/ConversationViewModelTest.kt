package io.github.rockbenben.kidsai.conversation

import java.util.concurrent.CopyOnWriteArrayList
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.testutil.FakeConversationEngine
import io.github.rockbenben.kidsai.testutil.FakeConversationSessionLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * UI 与引擎之间的边界（方案 §69 / §103）。
 *
 * 这里守的是两件很容易被改坏的事：
 *
 * 1. **启停必须走前台服务**，不能直接调引擎。
 *    直接调会绕过前台服务，切后台后麦克风被系统切断，而且不报错 ——
 *    只是孩子说话再也没人回应。
 * 2. **打断不走服务**。它不需要改变前台服务状态，走引擎更直接。
 *
 * 另外守一条**性能契约**（见 `每帧遥测不会让降级流发射`）：
 * 界面吃的是窄流 `degradations`，不是那个每帧都变的完整调试状态。
 * 吃错了的后果不是「慢一点」，而是**音频被丢**。
 *
 * ⚠️ 用 Robolectric：`degradations` 是 `stateIn(viewModelScope, …)`，
 * 而 `viewModelScope` 跑在 `Dispatchers.Main` 上 —— 纯 JVM 测试里没有主线程。
 */
@RunWith(AndroidJUnit4::class)
class ConversationViewModelTest {

    private val engine = FakeConversationEngine()
    private val session = FakeConversationSessionLauncher()
    private val viewModel = ConversationViewModel(engine, session)

    @Test
    fun `开始聊天走前台服务而不是直接启动引擎`() {
        viewModel.start()

        assertEquals("必须经由服务启动", 1, session.startCount)
        assertEquals("不能绕过前台服务直接启动引擎", 0, engine.startCount)
    }

    @Test
    fun `结束聊天走前台服务`() {
        viewModel.stop()

        assertEquals(1, session.stopCount)
        assertEquals("不能绕过服务直接停引擎", 0, engine.stopCount)
    }

    @Test
    fun `打断直接走引擎`() {
        // 打断不需要改变前台服务状态，走服务反而多一次跨进程往返
        viewModel.interrupt()

        assertEquals(1, engine.interruptCount)
        assertEquals("打断不该惊动前台服务", 0, session.stopCount)
        assertEquals(0, session.startCount)
    }

    @Test
    fun `状态来自引擎而不是本地缓存`() {
        engine.emitState(ConversationState.Listening)

        assertEquals(ConversationState.Listening, viewModel.state.value)
    }

    @Test
    fun `调试状态来自引擎`() {
        assertEquals(0L, viewModel.debugState.value.eventsProcessed)
    }

    @Test
    fun `多次启停都会被如实转发`() {
        viewModel.start()
        viewModel.stop()
        viewModel.start()

        assertEquals(2, session.startCount)
        assertEquals(1, session.stopCount)
    }

    // -----------------------------------------------------------------------
    // 性能契约：界面不能吃那个「每帧都在变」的状态
    // -----------------------------------------------------------------------

    @Test
    fun `每帧遥测不会让降级流发射`() = runBlocking {
        // ## 这条守的是什么
        //
        // 引擎在音频路径上**每 32ms 一帧**就更新一次调试状态（VAD 帧数、电平、
        // 静音时长…），说话时还要再写一次「已送字节数」。
        //
        // 而 `ConversationDebugState` 里带 `List`，Compose 判它**不稳定** ——
        // 拿它当参数的界面**不可跳过**，于是整个对话页每帧重组（30~60 次/秒）。
        // 后果不只是费电：**音频消费端跟不上生产端**，而 `AudioChunkBus` 的缓冲
        // 只有 8 块（160ms），一满就丢音频 —— 孩子说的话会漏字。
        // （真机反馈原话：「本地识别下有很多音频片段被丢失了」。）
        //
        // 所以横幅吃的是这条窄流：遥测再怎么变，只要降级项没变，就不该发射。
        //
        // ## ⚠️ 变异验证的结论（别误以为这条守住了 `distinctUntilChanged`）
        //
        // 实测：删掉 `.distinctUntilChanged()`，**这条测试照样绿** ——
        // 因为 `stateIn` 产出的本身就是 `StateFlow`，而 `StateFlow`
        // **按值相等去重**是它的定义。那一行是给「万一终端算子被换掉」留的保险。
        //
        // 试过把 `stateIn` 换成 `shareIn`（那会每个上游值都重发）——
        // **编译不过**：属性声明的是 `StateFlow<List<String>>`，而 `shareIn`
        // 给的是 `SharedFlow`。也就是说这个错误被**类型系统**挡住了。
        //
        // 所以这条测试真正守的是：**「窄流 + 去重」这个组合还在**。
        // 谁要是把类型放宽成 `Flow`、或者改成某个会重发的实现，它会变红。
        val seen = CopyOnWriteArrayList<List<String>>()
        val job = launch(Dispatchers.Unconfined) {
            viewModel.degradations.collect { seen += it }
        }

        // 模拟 30 帧遥测 —— 只有 vadFrames 在变
        repeat(30) { frame ->
            engine.emitDebug(ConversationDebugState(vadFrames = frame + 1L))
        }

        assertEquals(
            "遥测变化不该唤醒界面（唤醒一次 = 一次全屏重组）",
            1,
            seen.size,
        )

        // 反向：降级项真的变了时必须发射，否则横幅就成了哑的。
        engine.emitDebug(ConversationDebugState(degradations = listOf("未配置服务器地址")))
        assertEquals("降级项变了必须发射", 2, seen.size)
        assertEquals(listOf("未配置服务器地址"), seen.last())

        job.cancel()
    }
}
