package io.github.rockbenben.kidsai.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * LLM 结构化输出的**解析语料回归**（方案 §29）。
 *
 * `DecisionParserTest` 是「一种格式一个用例」，验证的是已知格式处理得对。
 * 这个文件换角度：拿**真实模型会吐出来的各种抖动**去撞它。
 *
 * 为什么这个模块值得单独做：
 * ```text
 * 解析失败 → 客户端保守地当作 silent → **AI 直接沉默**
 * ```
 * 而且不会有任何报错。联调时看到的现象只是「AI 突然不说话了」，
 * 排查成本极高 —— 所以宁可在这里把格式抖动穷举一遍。
 *
 * 判断口径：
 * - 能救回来的（模型确实给出了合法意图）→ 必须解析出来；
 * - 救不回来的（截断、真的没有 JSON）→ 必须**安全地**返回 null，而不是猜。
 */
class DecisionParserCorpusTest {

    private fun parse(raw: String) = DecisionParser.parse(raw)

    private fun actionOf(raw: String): String? = parse(raw)?.action

    // -----------------------------------------------------------------------
    // 一、模型「多说了几句」—— 最常见的一类
    // -----------------------------------------------------------------------

    @Test
    fun `纯 JSON`() {
        assertEquals("question", actionOf("""{"action":"question","text":"后来呢？"}"""))
    }

    @Test
    fun `markdown 代码块带语言标记`() {
        val raw = """
            ```json
            {"action":"question","text":"后来呢？"}
            ```
        """.trimIndent()
        assertEquals("question", actionOf(raw))
    }

    @Test
    fun `markdown 代码块不带语言标记`() {
        val raw = """
            ```
            {"action":"silent"}
            ```
        """.trimIndent()
        assertEquals("silent", actionOf(raw))
    }

    @Test
    fun `代码块和 JSON 写在同一行`() {
        assertEquals("silent", actionOf("""```json {"action":"silent"} ```"""))
    }

    @Test
    fun `JSON 前面有一句解释`() {
        val raw = """好的，我的判断是：{"action":"question","text":"后来呢？"}"""
        assertEquals("question", actionOf(raw))
    }

    @Test
    fun `JSON 后面还有一句话`() {
        val raw = """{"action":"question","text":"后来呢？"} 希望对孩子有帮助。"""
        assertEquals("question", actionOf(raw))
    }

    @Test
    fun `前后都有废话`() {
        val raw = """让我想想。{"action":"backchannel","text":"嗯嗯。"} 就这样。"""
        assertEquals("backchannel", actionOf(raw))
    }

    @Test
    fun `JSON 里有换行和缩进`() {
        val raw = """
            {
              "action" : "question" ,
              "text"   : "后来呢？"
            }
        """.trimIndent()
        assertEquals("question", actionOf(raw))
    }

    // -----------------------------------------------------------------------
    // 二、字段值本身的抖动
    // -----------------------------------------------------------------------

    @Test
    fun `action 是大写`() {
        assertEquals("question", actionOf("""{"action":"QUESTION","text":"后来呢？"}"""))
    }

    @Test
    fun `action 前后有空格`() {
        assertEquals("question", actionOf("""{"action":"  question  ","text":"后来呢？"}"""))
    }

    @Test
    fun `多给了不认识的字段`() {
        val raw = """{"action":"question","text":"后来呢？","confidence":0.9,"note":"x"}"""
        assertEquals("question", actionOf(raw))
    }

    @Test
    fun `should_continue_listening 写成字符串`() {
        val raw = """{"action":"question","text":"后来呢？","should_continue_listening":"true"}"""
        assertEquals(true, parse(raw)?.shouldContinueListening)
    }

    @Test
    fun `没有 should_continue_listening —— 默认继续听`() {
        assertEquals(true, parse("""{"action":"question","text":"后来呢？"}""")?.shouldContinueListening)
    }

    // -----------------------------------------------------------------------
    // 三、text 里带着会干扰「找 JSON」的字符
    // -----------------------------------------------------------------------

    @Test
    fun `text 里有大括号`() {
        val raw = """{"action":"response","text":"用 { } 表示一个集合"}"""
        assertEquals("用 { } 表示一个集合", parse(raw)?.text)
    }

    @Test
    fun `text 里只有一个左大括号`() {
        val raw = """{"action":"response","text":"用 { 表示开始"}"""
        assertEquals("用 { 表示开始", parse(raw)?.text)
    }

    @Test
    fun `text 里有转义引号`() {
        val raw = """{"action":"response","text":"他说\"你好\"然后走了"}"""
        assertEquals("""他说"你好"然后走了""", parse(raw)?.text)
    }

    @Test
    fun `text 里有 JSON 样子的内容`() {
        val raw = """{"action":"response","text":"就像 {\"a\":1} 这样"}"""
        assertEquals("""就像 {"a":1} 这样""", parse(raw)?.text)
    }

    @Test
    fun `text 里有换行`() {
        val raw = """{"action":"response","text":"第一行\n第二行"}"""
        assertNotNull(parse(raw))
    }

    // -----------------------------------------------------------------------
    // 四、解析不了的情况 —— 必须**安全地**返回 null，不许猜
    // -----------------------------------------------------------------------

    @Test
    fun `被截断的 JSON —— 不能猜`() {
        // 模型因为 token 上限被截断。这时候任何猜测都可能把半句话播出去。
        assertNull(parse("""{"action":"question","text":"后来呢"""))
    }

    @Test
    fun `完全没有 JSON`() {
        assertNull(parse("后来呢？"))
        assertNull(parse(""))
        assertNull(parse("   "))
    }

    @Test
    fun `缺少 action`() {
        assertNull(parse("""{"text":"后来呢？"}"""))
    }

    @Test
    fun `action 是 null`() {
        assertNull(parse("""{"action":null,"text":"后来呢？"}"""))
    }

    // -----------------------------------------------------------------------
    // 五、模型给了合法 JSON，但内容不合规 —— 由 normalized 兜底
    // -----------------------------------------------------------------------

    @Test
    fun `不认识的 action 会被保守地当成 silent`() {
        assertEquals("silent", actionOf("""{"action":"explain","text":"恐龙是……"}"""))
    }

    @Test
    fun `需要文本但文本为空 —— 降级为 silent，避免播一句空话`() {
        assertEquals("silent", actionOf("""{"action":"question","text":""}"""))
        assertEquals("silent", actionOf("""{"action":"response","text":"   "}"""))
    }

    @Test
    fun `silent 本来就不需要文本`() {
        assertEquals("silent", actionOf("""{"action":"silent","text":""}"""))
        assertEquals("silent", actionOf("""{"action":"silent"}"""))
    }

    @Test
    fun `四种 action 都能被识别`() {
        assertEquals("silent", actionOf("""{"action":"silent"}"""))
        assertEquals("backchannel", actionOf("""{"action":"backchannel","text":"嗯嗯。"}"""))
        assertEquals("question", actionOf("""{"action":"question","text":"后来呢？"}"""))
        assertEquals("response", actionOf("""{"action":"response","text":"恐龙很酷。"}"""))
    }

    // -----------------------------------------------------------------------
    // 六、已知的取舍（记录在案，不是 bug）
    // -----------------------------------------------------------------------

    @Test
    fun `模型无视格式要求、只回了一句人话 —— 只能丢掉`() {
        // 设计上选择「宁可沉默也不猜」：
        // 从一句人话里推断 action 需要语义判断，猜错会让 AI 在不该说话时说话。
        // 代价是这一轮白花了，但不会伤到体验。
        //
        // 想降低这类损失应该靠 prompt（要求严格 JSON）+ 后端 response_format，
        // 而不是在客户端加启发式。
        assertNull(parse("后来呢？"))
    }

    @Test
    fun `JSON 里带尾随逗号`() {
        // 有些模型（尤其是没开 response_format 时）会吐出尾随逗号。
        // 这**不是**合法 JSON，解析器必须安全返回 null 而不是崩。
        // 至于要不要「救回来」是取舍：救它意味着要写一个宽容的 JSON 修复器，
        // 而宽容的修复器本身很容易把截断的内容也「修」成合法 —— 那更危险。
        assertNull(parse("""{"action":"question","text":"后来呢？",}"""))
    }

    @Test
    fun `用了中文全角引号`() {
        // 中文语境下模型偶尔会吐全角引号。同样选择不救：
        // 全角/半角混在一起时，边界判断很容易出错。
        assertNull(parse("""{“action”:“question”,“text”:“后来呢？”}"""))
    }

    @Test
    fun `前面带了 BOM`() {
        // 有些网关会在响应前面加 BOM。这属于「能救就该救」的一类。
        assertEquals("silent", actionOf("\uFEFF" + """{"action":"silent"}"""))
    }

    @Test
    fun `模型输出了两个 JSON —— 取第一个`() {
        // 模型自我纠正时可能出现。取第一个是刻意的：
        // 第一个通常是它的直接判断，后面的是补充说明。
        val raw = """{"action":"silent"} 或者也许 {"action":"question","text":"后来呢？"}"""
        assertEquals("silent", actionOf(raw))
    }

    @Test
    fun `嵌套在别的字段里 —— 不猜`() {
        // 模型把结果包了一层。理论上可以下钻，但那等于在客户端猜模型的结构，
        // 不同模型包法还不一样。这里选择不猜。
        assertNull(parse("""{"result":{"action":"question","text":"后来呢？"}}"""))
    }
}
