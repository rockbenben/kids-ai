package io.github.rockbenben.kidsai.ai

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「填了密钥走直连，否则走自建后端」的选路。
 *
 * 这一层的意义是：**判断放在每次调用里，而不是构造时快照**。
 * 快照的话，用户在设置页填完密钥必须重启 App 才生效 ——
 * 而那是他完全看不到的一件事，只会觉得「我填了但没用」。
 */
class SwitchingLlmProviderTest {

    /** 记录被调用了几次的假 provider。 */
    private class Spy(val label: String, val result: LlmResult = LlmResult.Unavailable) : LlmProvider {
        override val name: String = label
        var calls = 0
            private set

        override suspend fun decide(request: LlmRequest, onDelta: (String) -> Unit): LlmResult {
            calls++
            return result
        }
    }

    private fun request() = LlmRequest("s1", "system", "user", 1)

    @Test
    fun `开关为真时走直连`() = runBlocking {
        val direct = Spy("direct")
        val backend = Spy("backend")
        val provider = SwitchingLlmProvider(direct, backend) { true }

        provider.decide(request())

        assertEquals(1, direct.calls)
        assertEquals("不该碰后端", 0, backend.calls)
    }

    @Test
    fun `开关为假时走后端`() = runBlocking {
        val direct = Spy("direct")
        val backend = Spy("backend")
        val provider = SwitchingLlmProvider(direct, backend) { false }

        provider.decide(request())

        assertEquals(0, direct.calls)
        assertEquals(1, backend.calls)
    }

    @Test
    fun `配置改了立刻生效，不需要重建 provider`() = runBlocking {
        // 这是整个类存在的理由。用构造时快照的话这条会失败。
        val direct = Spy("direct")
        val backend = Spy("backend")
        var useDirect = false
        val provider = SwitchingLlmProvider(direct, backend) { useDirect }

        provider.decide(request())
        assertEquals(1, backend.calls)

        useDirect = true
        provider.decide(request())

        assertEquals("改成直连之后应当立刻生效", 1, direct.calls)
        assertEquals("不该再多调一次后端", 1, backend.calls)
    }

    @Test
    fun `name 跟着当前选路走，方便调试面板显示`() {
        var useDirect = false
        val provider = SwitchingLlmProvider(Spy("direct"), Spy("backend")) { useDirect }

        assertEquals("backend", provider.name)

        useDirect = true
        assertEquals("direct", provider.name)
    }

    @Test
    fun `两条路的结果原样透传`() = runBlocking {
        val payload = LlmDecisionPayload(action = "question", text = "后来呢？")
        val direct = Spy("direct", LlmResult.Success(payload))
        val provider = SwitchingLlmProvider(direct, Spy("backend")) { true }

        val result = provider.decide(request())

        assertTrue(result is LlmResult.Success)
        assertEquals(payload, (result as LlmResult.Success).payload)
    }

    @Test
    fun `两条路都没配时返回 Unavailable，而不是失败`() = runBlocking {
        // 「还没配」和「配了但坏了」是两件事：前者是正常状态，
        // 本地 VAD / TurnDetector 照常工作，只是 AI 不开口。
        val provider = SwitchingLlmProvider(Spy("direct"), Spy("backend")) { false }

        assertEquals(LlmResult.Unavailable, provider.decide(request()))
    }

    @Test
    fun `onDelta 会传给被选中的那一路`() = runBlocking {
        val deltas = mutableListOf<String>()
        val direct = object : LlmProvider {
            override val name = "direct"
            override suspend fun decide(request: LlmRequest, onDelta: (String) -> Unit): LlmResult {
                onDelta("流式片段")
                return LlmResult.Unavailable
            }
        }
        val provider = SwitchingLlmProvider(direct, Spy("backend")) { true }

        provider.decide(request()) { deltas += it }

        assertEquals(listOf("流式片段"), deltas)
    }
}
