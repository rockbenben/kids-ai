package io.github.rockbenben.kidsai.network

import io.github.rockbenben.kidsai.conversation.ConversationMetrics
import io.github.rockbenben.kidsai.conversation.SessionMetricsReport
import io.github.rockbenben.kidsai.testutil.FakeWebSocketClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话指标上报（方案 §58）。
 *
 * 这个文件里最重要的是**隐私那一条**：指标上报是最容易顺手塞进用户内容的地方
 * （「加个 lastUserText 方便排查」），而儿童产品的红线不允许（方案 §55 / §56）。
 * 所以这里直接断言上报的字段集合 —— 加了新字段就会失败，逼人想清楚再改。
 */
class RemoteMetricsReporterTest {

    private val sampleMetrics = ConversationMetrics(
        lastBargeInLatencyMs = 40,
        bargeInCount = 2,
        bargeInBudgetMs = 300,
        lastSpeechToResponseMs = 1_200,
        responseLatencySamples = 8,
        spokenTurns = 8,
        interruptedTurns = 2,
    )

    private fun report() = SessionMetricsReport(
        sessionId = "session_abc",
        durationMs = 60_000,
        turns = 10,
        vadFrames = 3_000,
        metrics = sampleMetrics,
    )

    private fun connectedClient() =
        FakeWebSocketClient(initialNetworkState = NetworkState.CONNECTED)

    @Test
    fun `已连接时会发出 metrics_report`() {
        val client = connectedClient()

        RemoteMetricsReporter(client).report(report())

        val envelope = client.sentEnvelopes.single()
        assertEquals(MessageType.METRICS_REPORT, envelope.type)
        assertEquals("session_abc", envelope.sessionId)
    }

    @Test
    fun `上报里带上全部质量指标`() {
        val client = connectedClient()

        RemoteMetricsReporter(client).report(report())

        val payload = client.sentEnvelopes.single().payload!!
        assertEquals(60_000L, payload.longAt("durationMs"))
        assertEquals(10L, payload.longAt("turns"))
        assertEquals(2L, payload.longAt("bargeInCount"))
        assertEquals(40L, payload.longAt("lastBargeInLatencyMs"))
        assertEquals(1_200L, payload.longAt("lastSpeechToResponseMs"))
        assertEquals(8L, payload.longAt("spokenTurns"))
        assertEquals(2L, payload.longAt("interruptedTurns"))
    }

    // -----------------------------------------------------------------------
    // ★ 隐私：这一组是重点
    // -----------------------------------------------------------------------

    @Test
    fun `上报的字段集合被钉死，加了新字段就会失败`() {
        // 这条断言是刻意「脆」的：它是唯一能挡住「顺手加个用户文本」的机制。
        // 真要加字段时，必须回到这个测试里显式加白名单 —— 那一刻就是评审点。
        val client = connectedClient()

        RemoteMetricsReporter(client).report(report())

        val keys = client.sentEnvelopes.single().payload!!.keys.sorted()
        assertEquals(
            listOf(
                "bargeInBudgetMs",
                "bargeInCount",
                "durationMs",
                "falseTurnEndRate",
                "interruptedTurns",
                "lastBargeInLatencyMs",
                "lastSpeechToResponseMs",
                "responseLatencySamples",
                "spokenTurns",
                "turns",
                "vadFrames",
            ),
            keys,
        )
    }

    @Test
    fun `上报里不包含任何文本内容`() {
        val client = connectedClient()

        RemoteMetricsReporter(client).report(
            report().copy(
                // 就算有人把文本塞进 report 对象，也不该出现在 payload 里 ——
                // 因为 WsCodec 是逐字段构造的，不是把整个对象序列化出去。
                sessionId = "session_abc",
            ),
        )

        val payload = client.sentEnvelopes.single().payload!!.toString()
        assertFalse("payload 里不该出现中文字符", Regex("[\\u4e00-\\u9fa5]").containsMatchIn(payload))
    }

    // -----------------------------------------------------------------------
    // 不能影响对话
    // -----------------------------------------------------------------------

    @Test
    fun `未连接时不发也不抛`() {
        val client = FakeWebSocketClient(initialNetworkState = NetworkState.DISCONNECTED)

        RemoteMetricsReporter(client).report(report())

        assertTrue("连接不可用时应当安静地跳过", client.sentEnvelopes.isEmpty())
    }

    @Test
    fun `发送失败不会抛异常`() {
        val client = connectedClient().apply { sendSucceeds = false }

        // 上报失败绝不能影响对话（方案 §84）
        RemoteMetricsReporter(client).report(report())

        assertTrue(client.sentEnvelopes.isEmpty())
    }

    @Test
    fun `空会话也能安全上报`() {
        val client = connectedClient()

        RemoteMetricsReporter(client).report(
            SessionMetricsReport(
                sessionId = null,
                durationMs = 0,
                turns = 0,
                vadFrames = 0,
                metrics = ConversationMetrics(),
            ),
        )

        assertEquals(MessageType.METRICS_REPORT, client.sentEnvelopes.single().type)
    }
    /** 从 payload 里读一个数值字段。 */
    private fun JsonObject.longAt(key: String): Long =
        this[key]!!.jsonPrimitive.content.toLong()
}
