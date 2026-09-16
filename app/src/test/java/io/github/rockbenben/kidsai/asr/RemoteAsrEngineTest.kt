package io.github.rockbenben.kidsai.asr

import java.util.concurrent.CopyOnWriteArrayList
import io.github.rockbenben.kidsai.testutil.FakeAsrProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASR 会话编排。
 *
 * 这里最值得守的是**顺序**（方案 §89）：
 * `begin → pre-roll → 正式音频 → end`。
 * 顺序错了，现象是「孩子开头的第一个字总是听不到」，
 * 而且因为 VAD 看起来一切正常，非常难定位。
 */
class RemoteAsrEngineTest {

    private fun bytes(size: Int, value: Byte = 1): ByteArray = ByteArray(size) { value }

    @Test
    fun `start 会创建会话 ID 并打开 provider`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)

        engine.start()

        assertEquals(1, provider.openedSessions.size)
        assertTrue("sessionId 应形如 session_yyyyMMdd_xxxxxxxx",
            provider.openedSessions[0].startsWith("session_"))
        assertEquals(AsrState.Ready, engine.state.value)
    }

    @Test
    fun `stop 之后再次 start 会使用新的会话 ID`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)

        engine.start()
        engine.stop()
        engine.start()

        assertEquals(2, provider.openedSessions.size)
        assertNotEquals(provider.openedSessions[0], provider.openedSessions[1])
        assertTrue(provider.calls.contains("close"))
    }

    @Test
    fun `pre-roll 必须先于正式音频送出`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)

        engine.start()
        provider.calls.clear()

        engine.beginUtterance(bytes(100))
        engine.sendAudio(bytes(32))

        assertEquals(
            listOf("begin", "audio:100", "audio:32"),
            provider.calls,
        )
    }

    @Test
    fun `pre-roll 的内容会被完整保留`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)
        engine.start()

        val preRoll = ByteArray(50) { it.toByte() }
        engine.beginUtterance(preRoll)

        assertEquals(1, provider.audioChunks.size)
        assertEquals(50, provider.audioChunks[0].size)
        assertEquals(0.toByte(), provider.audioChunks[0][0])
        assertEquals(49.toByte(), provider.audioChunks[0][49])
    }

    @Test
    fun `没有 pre-roll 时不会发送空音频`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)
        engine.start()
        provider.calls.clear()

        engine.beginUtterance(ByteArray(0))

        assertEquals(listOf("begin"), provider.calls)
    }

    @Test
    fun `pre-roll 超过上限会被切块`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider, AsrConfig(maxChunkBytes = 4))
        engine.start()

        engine.beginUtterance(bytes(10))

        assertEquals(listOf(4, 4, 2), provider.audioChunks.map { it.size })
    }

    @Test
    fun `不在语音段内时音频会被忽略`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)
        engine.start()
        provider.calls.clear()

        engine.sendAudio(bytes(32))

        assertTrue("未 begin 之前不应送出音频", provider.calls.isEmpty())
    }

    @Test
    fun `end 之后不再转发音频`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)
        engine.start()
        engine.beginUtterance()
        engine.sendAudio(bytes(32))
        engine.endUtterance()
        provider.calls.clear()

        engine.sendAudio(bytes(32))

        assertTrue("end 之后不应再送音频", provider.calls.isEmpty())
    }

    @Test
    fun `重复 begin 不会重复开一段`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)
        engine.start()
        provider.calls.clear()

        engine.beginUtterance()
        engine.beginUtterance()
        engine.beginUtterance()

        assertEquals(listOf("begin"), provider.calls)
    }

    @Test
    fun `重复 end 不会重复关闭`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)
        engine.start()
        engine.beginUtterance()
        provider.calls.clear()

        engine.endUtterance()
        engine.endUtterance()

        assertEquals(listOf("end"), provider.calls)
    }

    @Test
    fun `provider 打开失败不会冒泡成异常`() = runBlocking {
        val provider = FakeAsrProvider().apply {
            openFailure = IllegalStateException("网络不可用")
        }
        val engine = RemoteAsrEngine(provider)

        // 方案 §84：这里绝对不能抛出去打断整场会话
        engine.start()

        assertEquals(AsrState.Idle, engine.state.value)
    }

    @Test
    fun `provider 关闭失败不会冒泡成异常`() = runBlocking {
        val provider = FakeAsrProvider().apply {
            closeFailure = IllegalStateException("关闭失败")
        }
        val engine = RemoteAsrEngine(provider)
        engine.start()

        // 不抛异常即为通过
        engine.stop()

        // ⚠️ 但**光「不抛异常」是不够的**。
        //
        // 如果 `stop()` 压根没去调 `close()`（比如有人把那段 try/catch 删了），
        // 这条用例**照样绿** —— 它验的是「没抛」，而不是「试过了」。
        // 这是「空对空永远相等」的亲戚：断言的方向对，但**没盯住那条路真的走了**。
        assertTrue(
            "必须真的尝试过关闭 provider，实际调用：${provider.calls}",
            provider.calls.contains("close"),
        )
    }

    @Test
    fun `结果流直接来自 provider`() = runBlocking {
        val provider = FakeAsrProvider()
        val engine = RemoteAsrEngine(provider)
        engine.start()

        val collected = CopyOnWriteArrayList<AsrResult>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val job = scope.launch { engine.results().collect { collected += it } }

        Thread.sleep(50)
        provider.emit(AsrResult("我", false, 0.4f, 0, 0))
        Thread.sleep(50)
        job.cancel()
        scope.cancel()

        assertEquals(1, collected.size)
        assertEquals("我", collected[0].text)
    }
}
