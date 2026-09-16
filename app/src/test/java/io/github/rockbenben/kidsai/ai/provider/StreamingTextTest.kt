package io.github.rockbenben.kidsai.ai.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 流式返回时的两个纯函数。
 *
 * 它们都**只处理半截数据**，而那正是最容易写错的地方：
 * 错了的表现不是报错，而是「同一句被说了两遍」或者「少了一个字」——
 * 两种都只在真机上偶发。
 */
class StreamingTextTest {

    // -----------------------------------------------------------------------
    // 从半截 JSON 里抠 text
    // -----------------------------------------------------------------------

    @Test
    fun `还没出现 text 键时返回 null —— 和「值是空的」要分得开`() {
        assertNull(StreamingTextExtractor.extract(""))
        assertNull(StreamingTextExtractor.extract("""{"action":"res"""))
        assertNull(StreamingTextExtractor.extract("""{"action":"response","te"""))
    }

    @Test
    fun `值的开引号还没到时返回 null，到了之后返回空串`() {
        // 「键出现了」和「值开始了」是两件事：
        // ```text
        // {"text":        → 值的开引号还没到 → null（什么都别做）
        // {"text":""      → 值开始了但还没内容 → ""（可以开始准备，但没话可说）
        // ```
        assertNull(StreamingTextExtractor.extract("""{"action":"response","text":"""))
        assertNull(StreamingTextExtractor.extract("""{"action":"response","text": """))
        assertEquals("", StreamingTextExtractor.extract("""{"action":"response","text":"""""))
    }

    @Test
    fun `值长到一半也能读出来`() {
        assertEquals("恐龙", StreamingTextExtractor.extract("""{"text":"恐龙"""))
        assertEquals("恐龙很", StreamingTextExtractor.extract("""{"text":"恐龙很"""))
    }

    @Test
    fun `值收尾了就返回完整值`() {
        assertEquals(
            "恐龙很大。",
            StreamingTextExtractor.extract("""{"action":"response","text":"恐龙很大。","x":1}"""),
        )
    }

    @Test
    fun `前缀有 markdown 围栏也不影响 —— 我们不是在解析 JSON`() {
        // 模型经常把 JSON 包在 ```json 里。半截数据里围栏还没闭合，
        // 「补括号再解析」那条路在这里会直接失败。
        val raw = "```json\n{\"action\":\"response\",\"text\":\"恐龙很大。\""
        assertEquals("恐龙很大。", StreamingTextExtractor.extract(raw))
    }

    @Test
    fun `转义字符会还原`() {
        assertEquals("换行\n了", StreamingTextExtractor.extract("""{"text":"换行\n了"""))
        assertEquals("引号\"在", StreamingTextExtractor.extract("""{"text":"引号\"在"""))
        assertEquals("反斜杠\\在", StreamingTextExtractor.extract("""{"text":"反斜杠\\在"""))
        assertEquals("制表\t在", StreamingTextExtractor.extract("""{"text":"制表\t在"""))
    }

    @Test
    fun `unicode 转义会还原成真的字`() {
        assertEquals("恐", StreamingTextExtractor.extract("""{"text":"\u6050"""))
    }

    @Test
    fun `unicode 转义没收全时先原样留着 —— 别吐出一个错字`() {
        // `\u60` 还没收完，此时解出来会是一个完全不同的字。
        // 宁可先原样留着，等下一批数据。
        val partial = StreamingTextExtractor.extract("""{"text":"\u60""")
        assertTrue("实际 '$partial'", partial == "\\u60")
    }

    @Test
    fun `键名后面的冒号还没到时不乱读`() {
        // `"text"` 后面还没跟冒号 —— 这时候往后扫会读到别的东西。
        assertNull(StreamingTextExtractor.extract("""{"text"""))
        assertNull(StreamingTextExtractor.extract("""{"text" :"""))
    }

    @Test
    fun `不会把别的字段误当成 text`() {
        // `"context"` 里也有 `text` 四个字母，但键名是连引号一起找的。
        val raw = """{"context":"一段 context 文字","action":"response"}"""
        assertNull(StreamingTextExtractor.extract(raw))
    }

    // -----------------------------------------------------------------------
    // 按句切分
    // -----------------------------------------------------------------------

    @Test
    fun `句末标点才切句`() {
        val split = SentenceSplitter.split("恐龙很大。它们吃草。")
        assertEquals(listOf("恐龙很大。", "它们吃草。"), split.sentences)
        assertEquals("恐龙很大。它们吃草。".length, split.consumedChars)
    }

    @Test
    fun `逗号不算说完 —— 否则合成出来是收尾的降调`() {
        val split = SentenceSplitter.split("恐龙啊，它们很大。")
        assertEquals(listOf("恐龙啊，它们很大。"), split.sentences)
    }

    @Test
    fun `没标点的尾巴留在 remainder 里，不送出去`() {
        val split = SentenceSplitter.split("恐龙很大。它们")
        assertEquals(listOf("恐龙很大。"), split.sentences)
        assertEquals("恐龙很大。".length, split.consumedChars)
    }

    @Test
    fun `问号感叹号换行都算句末`() {
        // 换行自己切出来的那一句是空的（前后都是换行），会被跳过 —— 所以是 3 不是 4。
        val split = SentenceSplitter.split("恐龙是什么？很大！\n真的吗?")
        assertEquals(listOf("恐龙是什么？", "很大！", "真的吗?"), split.sentences)
    }

    @Test
    fun `太长又没标点的也会切 —— 否则等于没有早启动`() {
        val long = "啊".repeat(50)
        val split = SentenceSplitter.split(long)
        assertTrue("实际 ${split.sentences.map { it.length }}", split.sentences.isNotEmpty())
    }

    // -----------------------------------------------------------------------
    // 有状态切句器：同一句不能被说两遍
    // -----------------------------------------------------------------------

    @Test
    fun `重复喂累积全文时，同一句只出来一次`() {
        // ★ 这条守的是「结巴」：流式的每一批给的都是**累积全文**，
        // 无状态地切的话，第一批切出的「你好。」在第二批还会再出来一次 ——
        // 于是同一句话被送进合成两次。
        val splitter = StreamingSentenceSplitter()

        // ⚠️ 用 `acceptRawJson`，不是 `accept` —— 后者吃的是**已经抠出来的文本**。
        // 这个类的第一版测试就是把原始 JSON 直接喂给了 `accept`，于是切出来的是
        // `{"text":"你好。`（把 JSON 外壳也当成正文了）。断言把它暴露了出来，
        // 而那也说明这个接口很容易被误用 —— 所以补了 `acceptRawJson`。
        assertEquals(emptyList<String>(), splitter.acceptRawJson("""{"text":"你好"""))
        assertEquals(listOf("你好。"), splitter.acceptRawJson("""{"text":"你好。"""))
        assertEquals(
            "第二批给的是累积全文，不该把「你好。」再吐一次",
            emptyList<String>(),
            splitter.acceptRawJson("""{"text":"你好。我在"""),
        )
        assertEquals(listOf("我在听。"), splitter.acceptRawJson("""{"text":"你好。我在听。"""))
    }

    @Test
    fun `长度没增长时什么都不吐`() {
        val splitter = StreamingSentenceSplitter()
        assertEquals(listOf("你好。"), splitter.accept("你好。"))
        assertEquals(emptyList<String>(), splitter.accept("你好。"))
        assertEquals(emptyList<String>(), splitter.accept("你好"))
    }

    @Test
    fun `reset 之后重新开始记 —— 下一轮对话要用`() {
        val splitter = StreamingSentenceSplitter()
        assertEquals(listOf("第一句。"), splitter.accept("第一句。"))

        splitter.reset()

        assertEquals(listOf("第二句。"), splitter.accept("第二句。"))
    }

// -----------------------------------------------------------------------
    // SSE 行解析
    // -----------------------------------------------------------------------

    @Test
    fun `从真实的服务端报文里取出增量`() {
        // 这几行是 OpenAI 兼容接口真实会发的形状 —— 不是我们编的。
        assertEquals(
            "恐",
            SseDeltaParser.deltaOf("""data: {"id":"x","choices":[{"index":0,"delta":{"content":"恐"},"finish_reason":null}]}"""),
        )
        assertEquals(
            "龙",
            SseDeltaParser.deltaOf("""data: {"choices":[{"delta":{"content":"龙"},"index":0}]}"""),
        )
    }

    @Test
    fun `结束标记不当作内容`() {
        // `data: [DONE]` 是流结束。把它当内容解析会抛 —— 而抛了就会被当成
        // 「这一行是坏的」，于是最后一批数据丢掉。
        assertNull(SseDeltaParser.deltaOf("data: [DONE]"))
        assertNull(SseDeltaParser.deltaOf("data:[DONE]"))
    }

    @Test
    fun `空行与心跳不当作内容`() {
        assertNull(SseDeltaParser.deltaOf(""))
        assertNull(SseDeltaParser.deltaOf("   "))
        assertNull(SseDeltaParser.deltaOf("data:"))
        assertNull(SseDeltaParser.deltaOf("data: "))
    }

    @Test
    fun `不是数据行的一律忽略`() {
        // SSE 里还有 `event:` / `id:` / `retry:` 这些行，以及服务端可能发的注释行。
        assertNull(SseDeltaParser.deltaOf("event: message"))
        assertNull(SseDeltaParser.deltaOf(": keep-alive"))
        assertNull(SseDeltaParser.deltaOf("id: 42"))
    }

    @Test
    fun `第一个 chunk 里只有 role 没有 content 时不吐内容`() {
        // ⚠️ 流式的第一块通常是 `{"delta":{"role":"assistant"}}` —— 没有 content。
        // 把它当成「空内容」处理是对的；但要确认不会因此吐出一个空句子。
        assertNull(
            SseDeltaParser.deltaOf("""data: {"choices":[{"delta":{"role":"assistant"}}]}"""),
        )
    }

    @Test
    fun `一条坏行返回 null，而不是抛出去`() {
        // 抛出去的话整段回复都没了 —— 而坏的只是一行。
        assertNull(SseDeltaParser.deltaOf("data: {这不是合法 JSON"))
        assertNull(SseDeltaParser.deltaOf("data: 12345"))
        assertNull(SseDeltaParser.deltaOf("""data: {"choices":[]}"""))
    }

    @Test
    fun `行首有空白也认 —— 有些服务端会带缩进`() {
        assertEquals(
            "好",
            SseDeltaParser.deltaOf("""  data: {"choices":[{"delta":{"content":"好"}}]}"""),
        )
    }

    @Test
    fun `把一整套流喂给「解析 + 切句」能切出完整句子`() {
        // 端到端地把两个纯函数串起来 —— 这是引擎侧真正会走的那条路。
        val lines = listOf(
            """data: {"choices":[{"delta":{"role":"assistant"}}]}""",
            """data: {"choices":[{"delta":{"content":"{\"action\":\"response\","}}]}""",
            """data: {"choices":[{"delta":{"content":"\"text\":\"恐龙很大。它们吃草。\"}"}}]}""",
            "data: [DONE]",
        )

        val splitter = StreamingSentenceSplitter()
        val spoken = mutableListOf<String>()
        val content = StringBuilder()

        for (line in lines) {
            SseDeltaParser.deltaOf(line)?.let {
                content.append(it)
                spoken += splitter.acceptRawJson(content.toString())
            }
        }

        assertEquals(listOf("恐龙很大。", "它们吃草。"), spoken)
        assertEquals("""{"action":"response","text":"恐龙很大。它们吃草。"}""", content.toString())
    }

    @Test
    fun `无标点的本机识别结果不会被子句器吃掉`() {
        // ⚠️ Vosk 不给标点。这时候切句器一个字都不该吐（要等整段），
        // 而**不能**把文本弄丢 —— 全文照样交给上层去解析。
        val splitter = StreamingSentenceSplitter()
        assertEquals(emptyList<String>(), splitter.accept("恐龙是什么"))
        assertEquals(emptyList<String>(), splitter.accept("恐龙是什么呀"))
    }
}
