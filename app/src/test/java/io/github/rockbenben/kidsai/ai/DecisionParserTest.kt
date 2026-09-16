package io.github.rockbenben.kidsai.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解析 LLM 的结构化输出（方案 §29）。
 *
 * 模型经常会「好心」地把 JSON 包在 markdown 代码块里，或者在前面加一句
 * 「好的，这是我的判断：」。这些都必须容错 ——
 * 一次格式抖动就让整轮对话失败，是不可接受的。
 */
class DecisionParserTest {

    // -----------------------------------------------------------------------
    // 正常情况
    // -----------------------------------------------------------------------

    @Test
    fun `标准 JSON 可以解析`() {
        val payload = DecisionParser.parse(
            """{"action":"question","text":"后来呢？","emotion":"curious","should_continue_listening":true}""",
        )

        assertNotNull(payload)
        assertEquals("question", payload!!.action)
        assertEquals("后来呢？", payload.text)
        assertEquals("curious", payload.emotion)
        assertTrue(payload.shouldContinueListening)
    }

    @Test
    fun `silent 不需要 text`() {
        val payload = DecisionParser.parse("""{"action":"silent"}""")

        assertNotNull(payload)
        assertEquals(ResponseAction.SILENT, ResponseAction.fromWire(payload!!.action))
    }

    // -----------------------------------------------------------------------
    // 容错
    // -----------------------------------------------------------------------

    @Test
    fun `markdown 代码块里的 JSON 可以解析`() {
        val raw = """
            好的，这是我的判断：
            ```json
            {"action":"backchannel","text":"嗯嗯。"}
            ```
        """.trimIndent()

        val payload = DecisionParser.parse(raw)

        assertNotNull(payload)
        assertEquals("嗯嗯。", payload!!.text)
    }

    @Test
    fun `没有语言标记的代码块也可以解析`() {
        val raw = "```\n{\"action\":\"backchannel\",\"text\":\"哦～\"}\n```"

        val payload = DecisionParser.parse(raw)

        assertEquals("哦～", payload!!.text)
    }

    @Test
    fun `JSON 前后有解释文字也能解析`() {
        val raw = "我认为应该追问一句。{\"action\":\"question\",\"text\":\"然后呢？\"}就这样。"

        val payload = DecisionParser.parse(raw)

        assertNotNull(payload)
        assertEquals("然后呢？", payload!!.text)
    }

    @Test
    fun `JSON 后面还有带花括号的解释文字时仍能正确截断`() {
        // 用括号配平而不是「最后一个 }」，否则会把解释文字也吃进来
        val raw = """{"action":"question","text":"然后呢？"} 注：{这是解释}"""

        val payload = DecisionParser.parse(raw)

        assertNotNull(payload)
        assertEquals("然后呢？", payload!!.text)
    }

    @Test
    fun `文本里含花括号的字符串不会破坏括号配平`() {
        val raw = """{"action":"response","text":"这个符号 { 叫大括号"}"""

        val payload = DecisionParser.parse(raw)

        assertNotNull(payload)
        assertEquals("这个符号 { 叫大括号", payload!!.text)
    }

    @Test
    fun `文本里含转义引号也能解析`() {
        val raw = "{\"action\":\"response\",\"text\":\"他说\\\"你好\\\"\"}"

        val payload = DecisionParser.parse(raw)

        assertNotNull(payload)
        assertEquals("他说\"你好\"", payload!!.text)
    }

    // -----------------------------------------------------------------------
    // 保守处理
    // -----------------------------------------------------------------------

    @Test
    fun `无法识别的 action 一律当作不回复`() {
        val payload = DecisionParser.parse("""{"action":"explain","text":"恐龙是……"}""")

        assertNotNull(payload)
        assertEquals(ResponseAction.SILENT, ResponseAction.fromWire(payload!!.action))
    }

    @Test
    fun `需要文本但文本为空时降级为不回复`() {
        // 否则会播放一句空话
        val payload = DecisionParser.parse("""{"action":"response","text":"   "}""")

        assertNotNull(payload)
        assertEquals(ResponseAction.SILENT, ResponseAction.fromWire(payload!!.action))
    }

    @Test
    fun `完全不是 JSON 时返回 null`() {
        assertNull(DecisionParser.parse("今天天气不错"))
        assertNull(DecisionParser.parse(""))
        assertNull(DecisionParser.parse("   "))
        assertNull(DecisionParser.parse("{}"))
    }

    @Test
    fun `缺少 action 字段时返回 null`() {
        assertNull(DecisionParser.parse("""{"text":"你好"}"""))
    }

    // -----------------------------------------------------------------------
    // 宽松解析
    // -----------------------------------------------------------------------

    @Test
    fun `action 大小写不敏感`() {
        val payload = DecisionParser.parse("""{"action":"QUESTION","text":"然后呢？"}""")

        assertNotNull(payload)
        assertEquals(ResponseAction.QUESTION, ResponseAction.fromWire(payload!!.action))
    }

    @Test
    fun `should_continue_listening 缺失时默认为 true`() {
        val payload = DecisionParser.parse("""{"action":"backchannel","text":"嗯"}""")

        assertTrue(payload!!.shouldContinueListening)
    }

    @Test
    fun `文本前后空白会被去掉`() {
        val payload = DecisionParser.parse("""{"action":"backchannel","text":"  嗯嗯  "}""")

        assertEquals("嗯嗯", payload!!.text)
    }

    @Test
    fun `未知字段不会导致解析失败`() {
        val payload = DecisionParser.parse(
            """{"action":"question","text":"然后呢？","brand_new_field":123}""",
        )

        assertNotNull(payload)
        assertEquals("然后呢？", payload!!.text)
    }
}
