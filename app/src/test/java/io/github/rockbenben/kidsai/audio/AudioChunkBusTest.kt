package io.github.rockbenben.kidsai.audio

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音频广播与**丢弃计数**。
 *
 * ## 这一组守的是一个「永远为 0 的计数器」
 *
 * 原来的代码是：
 * ```kotlin
 * if (!flow.tryEmit(chunk)) droppedChunks += 1
 * ```
 * 而流配的是 `onBufferOverflow = BufferOverflow.DROP_OLDEST` —— 那种策略下
 * `tryEmit` **永远返回 true**（它靠悄悄丢掉最旧的一块来腾位置）。
 * 于是丢弃计数一次都不会累加。
 *
 * 危害不是「少一个指标」，而是调试面板上那个 `dropped chunks: 0` 是一句
 * **假保证**：用户看到它以为音频没丢，而音频正在被静默丢掉 ——
 * 表现就是孩子说的话漏字。
 *
 * 所以这里断言的是**用户可见的后果**（「推不进去会真的计数」），
 * 而不是「策略等于某个常量」。
 */
class AudioChunkBusTest {

    /**
     * 用 `Unconfined` 启动收集者：`launch` 会在当前线程一直执行到第一个挂起点，
     * 而 `collect` 在订阅之后才挂起 —— 所以 `launch` 返回时订阅**一定**已经建立。
     *
     * 不能靠 `delay` 猜：没有订阅者时 `tryEmit` 也返回 true（replay = 0 时
     * 值被直接丢掉），于是这个测试会「通过」而什么都没验证到。
     */
    private fun collectSlowly(bus: AudioChunkBus, scope: CoroutineScope) {
        scope.launch(Dispatchers.Unconfined) {
            bus.asFlow().collect { delay(200) }
        }
    }

    @Test
    fun `下游跟不上时会真的计数 —— 这个计数器曾经永远是 0`() = runBlocking {
        val bus = AudioChunkBus(bufferChunks = 2)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            collectSlowly(bus, scope)

            val accepted = (1..10).count { bus.offer(ByteArray(4)) }

            assertTrue(
                "容量 2、消费者每次睡 200ms、连推 10 块 —— 不可能全塞下。实际塞进去 $accepted 块",
                accepted < 10,
            )
            assertEquals(
                "丢弃数必须等于推失败的次数。若这里恒为 0，说明流的溢出策略又被改成" +
                    "允许静默丢弃了（见 AudioChunkBus 的类注释）",
                (10 - accepted).toLong(),
                bus.dropCount.value,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `offer 的返回值与计数必须一致`() = runBlocking {
        val bus = AudioChunkBus(bufferChunks = 1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            collectSlowly(bus, scope)

            var failures = 0L
            repeat(8) {
                if (!bus.offer(ByteArray(4))) failures += 1
            }

            assertEquals(
                "返回 false 的次数就是丢弃数 —— 两者不一致的话，调用方无法判断这一块到底有没有送出去",
                failures,
                bus.dropCount.value,
            )
            assertTrue("至少该丢一块（容量只有 1）", failures > 0)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `消费者跟得上时不会误报`() = runBlocking {
        // 反向验证：拦得太松会把正常的音频也当成「丢了」。
        val bus = AudioChunkBus(bufferChunks = 8)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var received = 0
            scope.launch(Dispatchers.Unconfined) {
                bus.asFlow().collect { received++ }
            }

            repeat(5) { assertTrue("消费者是同步的，不该丢", bus.offer(ByteArray(4))) }

            assertEquals(0L, bus.dropCount.value)
            assertEquals(5, received)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `reset 之后计数从头开始 —— 指标的含义是「本次对话」`() = runBlocking {
        val bus = AudioChunkBus(bufferChunks = 1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            collectSlowly(bus, scope)
            repeat(6) { bus.offer(ByteArray(4)) }
            assertTrue("先确认它真的计上了", bus.dropCount.value > 0)

            bus.resetDropCount()

            assertEquals(
                "不清零的话这个数会跨会话一直涨，涨到说明不了任何事",
                0L,
                bus.dropCount.value,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `没人在听的时候推不进去也不算丢 —— replay=0 的流本来就会直接丢掉`() {
        // 这不是缺陷，是一条**使用前提**：引擎必须先订阅 `audioFlow()`
        // 再启动录音（`startPipeline()` 在 `audioRecorder.start()` 之前），
        // 否则开头几帧会被静默丢掉。这条在 MEMORY 里记着。
        val bus = AudioChunkBus(bufferChunks = 1)

        assertTrue(bus.offer(ByteArray(4)))
        assertEquals(0L, bus.dropCount.value)
    }

    @Test
    fun `音频块内容原样透传，不会被改写`() = runBlocking {
        val bus = AudioChunkBus(bufferChunks = 4)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val received = CopyOnWriteArrayList<ByteArray>()
            scope.launch(Dispatchers.Unconfined) {
                bus.asFlow().collect { received += it }
            }

            val chunk = byteArrayOf(1, 2, 3, 4)
            bus.offer(chunk)

            assertEquals(1, received.size)
            assertArrayEquals("这一层只转发，不该改动音频数据", chunk, received[0])
        } finally {
            scope.cancel()
        }
    }
}
