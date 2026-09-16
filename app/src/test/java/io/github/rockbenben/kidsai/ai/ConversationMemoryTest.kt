package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.data.conversation.InMemoryConversationHistoryRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话记忆（方案 §30 / §32 / §55）。
 *
 * 重点守住「不要无限发送聊天历史」这条 —— 它同时关系到成本、延迟和隐私。
 */
class ConversationMemoryTest {

    private val history = InMemoryConversationHistoryRepository()
    private val config = ChatConfig(maxRecentMessages = 3)
    private val memory = ConversationMemory(history, config) { 1_000L }

    @Test
    fun `孩子与 AI 的消息都会被记录`() = runBlocking {
        memory.recordChildUtterance("我喜欢恐龙")
        memory.recordAiResponse("恐龙很酷呢")

        val recent = history.recent(10)

        assertEquals(2, recent.size)
        assertEquals(Role.CHILD, recent[0].role)
        assertEquals("我喜欢恐龙", recent[0].text)
        assertEquals(Role.AI, recent[1].role)
    }

    @Test
    fun `空文本不会被记录`() = runBlocking {
        memory.recordChildUtterance("")
        memory.recordChildUtterance("   ")
        memory.recordAiResponse("")

        assertTrue(history.recent(10).isEmpty())
    }

    @Test
    fun `上下文只带最近 N 条，不会无限增长`() = runBlocking {
        repeat(10) { index -> memory.recordChildUtterance("第 $index 句") }

        val context = memory.buildContext(sessionId = "s1", currentText = "现在这句")

        assertEquals("最多只带 ${config.maxRecentMessages} 条", 3, context.recentMessages.size)
        assertEquals("第 7 句", context.recentMessages.first().text)
        assertEquals("第 9 句", context.recentMessages.last().text)
    }

    @Test
    fun `上下文里带上当前这句与会话 ID`() = runBlocking {
        val context = memory.buildContext(sessionId = "session_abc", currentText = "我喜欢恐龙")

        assertEquals("session_abc", context.sessionId)
        assertEquals("我喜欢恐龙", context.currentText)
        assertEquals(1_000L, context.timestamp)
    }

    @Test
    fun `会话 ID 可以为空`() = runBlocking {
        val context = memory.buildContext(sessionId = null, currentText = "你好")

        assertEquals(null, context.sessionId)
    }

    @Test
    fun `清空会删掉全部记录`() = runBlocking {
        memory.recordChildUtterance("我喜欢恐龙")
        memory.recordChildUtterance("我喜欢奥特曼")

        memory.clear()

        assertTrue(history.recent(10).isEmpty())
    }

    // -----------------------------------------------------------------------
    // saveHistory（方案 §71）
    // -----------------------------------------------------------------------

    @Test
    fun `关掉保存历史后不再累积上下文`() = runBlocking {
        memory.saveHistoryEnabled = false

        memory.recordChildUtterance("我喜欢恐龙")
        memory.recordAiResponse("恐龙很酷呢")

        assertTrue("关掉之后不该留下任何记录", history.recent(10).isEmpty())
    }

    @Test
    fun `关掉之后仍然能组装上下文，只是历史为空`() = runBlocking {
        memory.recordChildUtterance("之前说的话")
        memory.saveHistoryEnabled = false
        memory.recordChildUtterance("关掉之后说的话")

        val context = memory.buildContext(sessionId = "s1", currentText = "现在这句")

        assertEquals("只应保留关掉之前的那条", 1, context.recentMessages.size)
        assertEquals("之前说的话", context.recentMessages.first().text)
    }

    @Test
    fun `重新打开之后又能记录`() = runBlocking {
        memory.saveHistoryEnabled = false
        memory.recordChildUtterance("不该记的")
        memory.saveHistoryEnabled = true
        memory.recordChildUtterance("该记的")

        val recent = history.recent(10)
        assertEquals(1, recent.size)
        assertEquals("该记的", recent.first().text)
    }

    @Test
    fun `默认是开启的`() {
        assertTrue(memory.saveHistoryEnabled)
    }

    @Test
    fun `调试摘要不包含文本内容`() = runBlocking {
        // 方案 §56：日志与调试信息里不写完整文本
        val context = memory.buildContext(sessionId = "s1", currentText = "我喜欢恐龙")

        assertTrue(context.summaryForDebug.contains("textLength=5"))
        assertTrue("摘要里不应出现原文", !context.summaryForDebug.contains("恐龙"))
    }

    @Test
    fun `调试摘要会显示长期摘要的有无 —— 让缺口在界面上看得见`() = runBlocking {
        // `summary=` 这一段是刻意加进摘要字符串的。
        //
        // 方案 §32 要求「最近 10~20 轮 + 长期摘要」，而长期摘要**还没实现** ——
        // 于是这一栏永远是 `none`。把「没有」显示出来，比只在注释里写一句
        // 更有效：注释读的人少，而界面上一个永远不变的 `none` 会被人注意到。
        val withoutSummary = memory.buildContext(sessionId = "s1", currentText = "你好")
        assertTrue(
            "没传摘要时应当显示 none，实际 ${withoutSummary.summaryForDebug}",
            withoutSummary.summaryForDebug.contains("summary=none"),
        )

        // 反向：真的给了摘要时它必须显示 yes。
        // 缺了这一半的话，把 summary 写死成 "none" 也能过 ——
        // 而那会让「摘要接上了没有」这件事永远看不出来。
        val withSummary = memory.buildContext(
            sessionId = "s1",
            currentText = "你好",
            sessionSummary = "孩子喜欢恐龙",
        )
        assertTrue(
            "给了摘要时应当显示 yes，实际 ${withSummary.summaryForDebug}",
            withSummary.summaryForDebug.contains("summary=yes"),
        )
        assertTrue(
            "摘要内容本身也不该出现在调试摘要里",
            !withSummary.summaryForDebug.contains("恐龙"),
        )
    }
}
