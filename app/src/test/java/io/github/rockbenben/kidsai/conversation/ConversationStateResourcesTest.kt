package io.github.rockbenben.kidsai.conversation

import io.github.rockbenben.kidsai.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 状态 → 文案的映射（方案 §103 要求 5：Notification 显示当前聊天状态）。
 *
 * 这个映射看起来只是「查表」，但它同时被两处使用：对话页的大字提示、
 * 以及前台服务的通知文案。**漏掉任何一个状态**都会让用户看到空白通知，
 * 或者看到一个说不清楚当前在干什么的提示 —— 对儿童产品来说，
 * 「它现在到底有没有在听我说话」是家长最在意的事。
 */
class ConversationStateResourcesTest {

    /** 覆盖全部状态，含同一种状态的多种载荷。 */
    private val allStates = listOf(
        ConversationState.Idle,
        ConversationState.Starting,
        ConversationState.Listening,
        ConversationState.ChildSpeaking(),
        ConversationState.ChildSpeaking("我在学校"),
        ConversationState.WaitingForContinuation("我在学校", 0L),
        ConversationState.Thinking("我在学校"),
        ConversationState.PreparingResponse("我在学校"),
        ConversationState.Speaking("我在学校"),
        ConversationState.Error("网络不可用"),
    )

    /** 每种状态各取一个代表，用于「文案必须两两不同」的断言。 */
    private val onePerStateKind = listOf(
        ConversationState.Idle,
        ConversationState.Starting,
        ConversationState.Listening,
        ConversationState.ChildSpeaking(),
        ConversationState.WaitingForContinuation("我在学校", 0L),
        ConversationState.Thinking("我在学校"),
        ConversationState.PreparingResponse("我在学校"),
        ConversationState.Speaking("我在学校"),
        ConversationState.Error("网络不可用"),
    )

    @Test
    fun `每个状态都能映射到文案资源`() {
        allStates.forEach { state ->
            val res = state.statusTextRes()
            assertNotEquals("$state 没有对应文案", 0, res)
        }
    }

    @Test
    fun `不同状态的文案两两不同`() {
        // 注意只用「每种状态各一个」，同一状态的不同载荷本来就应该共用文案
        val ids = onePerStateKind.map { it.statusTextRes() }

        assertEquals("存在重复的文案资源：$ids", ids.size, ids.toSet().size)
    }

    @Test
    fun `同一状态的不同载荷映射到同一文案`() {
        // ChildSpeaking 带不带 partialText 都只是「孩子在说话」
        assertEquals(
            ConversationState.ChildSpeaking().statusTextRes(),
            ConversationState.ChildSpeaking("随便什么").statusTextRes(),
        )
        // 等待中的 elapsedMs 变化不影响文案
        assertEquals(
            ConversationState.WaitingForContinuation("a", 0L).statusTextRes(),
            ConversationState.WaitingForContinuation("a", 5_000L).statusTextRes(),
        )
    }

    @Test
    fun `空闲状态也有文案`() {
        // 通知在服务刚起来时会先显示 Starting，但 Idle 也要有兜底
        assertTrue(ConversationState.Idle.statusTextRes() != 0)
    }

    @Test
    fun `状态文案资源都在 R 里存在`() {
        val expected = setOf(
            R.string.state_idle,
            R.string.state_starting,
            R.string.state_listening,
            R.string.state_child_speaking,
            R.string.state_waiting_continuation,
            R.string.state_thinking,
            R.string.state_preparing_response,
            R.string.state_speaking,
            R.string.state_error,
        )

        assertEquals(expected, onePerStateKind.map { it.statusTextRes() }.toSet())
    }
}
