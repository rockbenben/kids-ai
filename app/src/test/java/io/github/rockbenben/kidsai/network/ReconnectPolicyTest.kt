package io.github.rockbenben.kidsai.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 断线重连退避（方案 §77）。
 *
 * 两个必须守住的点：
 * - 序列必须是 1s → 2s → 4s → 8s，不能变成「越试越快」把服务端打爆；
 * - **必须会停**。无限重连在儿童产品上是不可接受的（一直转圈、耗电、耗流量）。
 */
class ReconnectPolicyTest {

    @Test
    fun `默认序列是 1s 2s 4s 8s`() {
        val policy = ReconnectPolicy()

        assertEquals(1_000L, policy.nextDelayMs())
        assertEquals(2_000L, policy.nextDelayMs())
        assertEquals(4_000L, policy.nextDelayMs())
        assertEquals(8_000L, policy.nextDelayMs())
    }

    @Test
    fun `用尽之后返回 null 而不是无限重连`() {
        val policy = ReconnectPolicy()

        repeat(4) { policy.nextDelayMs() }

        assertTrue(policy.isExhausted)
        assertNull(policy.nextDelayMs())
        assertNull("再调一次也还是 null", policy.nextDelayMs())
    }

    @Test
    fun `attempts 会随调用递增`() {
        val policy = ReconnectPolicy()

        assertEquals(0, policy.attempts)
        policy.nextDelayMs()
        assertEquals(1, policy.attempts)
        policy.nextDelayMs()
        assertEquals(2, policy.attempts)
    }

    @Test
    fun `reset 之后重新拥有完整的重试预算`() {
        val policy = ReconnectPolicy()
        repeat(3) { policy.nextDelayMs() }
        assertEquals(3, policy.attempts)

        policy.reset()

        assertEquals(0, policy.attempts)
        assertFalse(policy.isExhausted)
        assertEquals(1_000L, policy.nextDelayMs())
    }

    @Test
    fun `序列用尽后继续沿用最后一个间隔`() {
        // 自定义成 3 次机会、只有 2 个间隔：第 3 次应该复用最后一个间隔
        val policy = ReconnectPolicy(delaysMs = listOf(100L, 200L), maxAttempts = 3)

        assertEquals(100L, policy.nextDelayMs())
        assertEquals(200L, policy.nextDelayMs())
        assertEquals(200L, policy.nextDelayMs())
        assertNull(policy.nextDelayMs())
    }

    @Test
    fun `可以构造更短的序列用于测试`() {
        val policy = ReconnectPolicy(delaysMs = listOf(10L, 20L))

        assertEquals(2, policy.maxAttempts)
        assertEquals(10L, policy.nextDelayMs())
        assertEquals(20L, policy.nextDelayMs())
        assertNull(policy.nextDelayMs())
    }

    @Test
    fun `非法配置会被直接拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            ReconnectPolicy(delaysMs = emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReconnectPolicy(delaysMs = listOf(1_000L), maxAttempts = 0)
        }
    }
}
