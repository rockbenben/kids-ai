package io.github.rockbenben.kidsai.realtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [realtimeFailureText] —— 把服务商的报错归类成中文，**且不回显原文**。
 *
 * ## 为什么这条线要单独守
 *
 * 服务商原文会 1) 红字显示在会话界面上 2) 经 `lastError` 进
 * **「复制诊断信息」**，而那份报告是用户要**贴出去**的。
 * 而服务商的错误里经常回显密钥（OpenAI 的 401 就是
 * 「Incorrect API key provided: sk-proj-…」，还带一条 API keys 链接）。
 *
 * ⚠️ 这个坑在本项目里出现过**三次**，每次都在不同的层：
 * ```text
 * 客户端直连 LLM    DirectOpenAiLlmProvider.failure()  ← 有注释，只进日志 ✓
 * 后端              providers/llm.js 把响应体拼进 message ← 漏了，而且会**过线**
 * 客户端实时        RealtimeConversationEngine 直接把服务商原文当文案 ← 这一条
 * ```
 */
class RealtimeFailureTextTest {

    /**
     * 真实形状的服务商报错。每一句都带一段**必须不能出现**的东西。
     */
    private val upstreamSamples = listOf(
        "Incorrect API key provided: sk-proj-SECRET123456. " +
            "You can find your API key at https://platform.openai.com/account/api-keys.",
        "You exceeded your current quota, please check your plan and billing details. sk-proj-SECRET123456",
        "The model `gpt-4o-realtime-preview` does not exist or you do not have access to it.",
        "连接被拒绝：Failed to connect to /192.168.1.5:8080",
    )

    @Test
    fun `任何一支都不能把服务商原文带出来`() {
        // 穷举**所有**输入 × 所有分支的结果，而不是手挑一个「代表性最强」的
        // —— 只测一支的话，改另一支不会有任何用例变红。
        for (upstream in upstreamSamples) {
            val text = realtimeFailureText(upstream)

            assertFalse("不能回显密钥，输入=$upstream，实际=$text", text.contains("sk-proj"))
            assertFalse("不能回显密钥，输入=$upstream，实际=$text", text.contains("SECRET123456"))
            assertFalse("不能带服务商的链接，输入=$upstream，实际=$text", text.contains("http"))
            assertFalse("不能带内网地址，输入=$upstream，实际=$text", text.contains("192.168"))
            assertFalse("不能整段照抄英文原文，输入=$upstream，实际=$text", text.contains("Incorrect API key"))
            assertFalse("不能整段照抄英文原文，输入=$upstream，实际=$text", text.contains("does not exist"))
        }
    }

    @Test
    fun `每一支都要指到设置里那一栏 —— 只给归因等于没说`() {
        for (upstream in upstreamSamples) {
            val text = realtimeFailureText(upstream)
            assertTrue(
                "要说清去哪儿改，输入=$upstream，实际=$text",
                text.contains("设置") && text.contains("实时语音"),
            )
        }
    }

    @Test
    fun `三类最常见的失败要各自归类，不能都落进兜底那一支`() {
        // 反面：全都返回同一句话也能让上面两条过 ——
        // 而那样用户只知道「出错了」，不知道是密钥、额度还是模型名。
        assertTrue(
            realtimeFailureText("Incorrect API key provided: sk-xxx").contains("密钥"),
        )
        assertTrue(
            realtimeFailureText("You exceeded your current quota").contains("额度"),
        )
        assertTrue(
            realtimeFailureText("The model `foo` does not exist").contains("模型"),
        )
    }

    @Test
    fun `认不出来时给通用文案，而不是把原文塞回去`() {
        val text = realtimeFailureText("某家特有的奇怪报错 xyzzy")

        assertTrue("兜底也要指路，实际：$text", text.contains("实时语音"))
        assertFalse("兜底更不能回显原文，实际：$text", text.contains("xyzzy"))
    }
}
