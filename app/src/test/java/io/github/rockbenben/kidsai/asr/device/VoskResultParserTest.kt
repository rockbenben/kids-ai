package io.github.rockbenben.kidsai.asr.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 解析 Vosk 的输出。
 *
 * 这一步决定「识别结果到底有没有解析对」，而它出错的表现是
 * 「说了话但什么都没出现」—— 和「模型没装」长得一模一样。
 * 所以它必须是纯函数、必须被测试覆盖。
 */
class VoskResultParserTest {

    @Test
    fun `最终结果取 text 键`() {
        assertEquals(
            "爸爸今天给我买了一个奥特曼",
            VoskResultParser.text("""{"text": "爸爸今天给我买了一个奥特曼"}""", "text"),
        )
    }

    @Test
    fun `中间结果取 partial 键`() {
        assertEquals(
            "爸爸今天给我",
            VoskResultParser.text("""{"partial": "爸爸今天给我"}""", "partial"),
        )
    }

    @Test
    fun `取错键时返回 null，而不是拿到另一半`() {
        // 中间结果用 partial、最终结果用 text。用错键的话会拿到 null
        // （而不是错误的内容）—— 这是安全的失败方向。
        assertNull(VoskResultParser.text("""{"partial": "爸爸今天"}""", "text"))
        assertNull(VoskResultParser.text("""{"text": "爸爸今天"}""", "partial"))
    }

    @Test
    fun `空文本当作没有内容`() {
        // Vosk 在静音段会返回 {"text": ""}。那不该被当成一句识别结果 ——
        // 否则孩子什么都没说，AI 也会回应一句。
        assertNull(VoskResultParser.text("""{"text": ""}""", "text"))
        assertNull(VoskResultParser.text("""{"text": "   "}""", "text"))
        assertNull(VoskResultParser.text("""{"partial": ""}""", "partial"))
    }

    @Test
    fun `首尾空白会被去掉`() {
        assertEquals("你好", VoskResultParser.text("""{"text": "  你好  "}""", "text"))
    }

    @Test
    fun `坏 JSON 返回 null 而不是抛异常`() {
        // 一次解析失败不该打断整段识别 —— 上层会当作「这一段没有文本」。
        assertNull(VoskResultParser.text("这不是 JSON", "text"))
        assertNull(VoskResultParser.text("", "text"))
        assertNull(VoskResultParser.text("""{"text": """, "text"))
    }

    @Test
    fun `顶层不是对象时返回 null`() {
        assertNull(VoskResultParser.text("[1,2,3]", "text"))
        assertNull(VoskResultParser.text("\"纯字符串\"", "text"))
    }

    @Test
    fun `非字符串的值不会被当成文本`() {
        // 防御性：万一某个版本的 Vosk 返回 {"text": 123}，
        // 拿 "123" 当成识别结果会很莫名其妙。
        assertNull(VoskResultParser.text("""{"text": 123}""", "text"))
        assertNull(VoskResultParser.text("""{"text": null}""", "text"))
    }

    @Test
    fun `多余的字段被忽略`() {
        // Vosk 会带 result / confidence 之类的字段，多出来不该导致失败。
        assertEquals(
            "你好",
            VoskResultParser.text("""{"text": "你好", "result": [], "extra": {"a": 1}}""", "text"),
        )
    }

    // -----------------------------------------------------------------------
    // 平均置信度
    // -----------------------------------------------------------------------

    @Test
    fun `逐词 conf 取平均`() {
        // Vosk 的最终结果里每个词都带 conf —— 这是唯一一条能给出**真实**置信度的路。
        // 用它算平均，而不是写死一个常数（那会变成「看起来是测量结果」的假数字）。
        val json = """{"text":"你好世界","result":[
            {"conf":0.9,"start":0.0,"end":0.5,"word":"你好"},
            {"conf":0.7,"start":0.5,"end":1.0,"word":"世界"}]}"""

        assertEquals(0.8f, VoskResultParser.averageConfidence(json)!!, 0.001f)
    }

    @Test
    fun `只有一个词时就是那个词的置信度`() {
        val json = """{"text":"你好","result":[{"conf":0.42,"start":0.0,"end":0.5,"word":"你好"}]}"""

        assertEquals(0.42f, VoskResultParser.averageConfidence(json)!!, 0.001f)
    }

    @Test
    fun `拿不到置信度时返回 null，而不是编一个默认值`() {
        // 这一条是重点：返回 0f 会被下游当成「置信度极低」，
        // 而真相是「这条路给不出」。null 强迫调用方显式处理这个区别。
        //
        // 注意第一种输入 `{"text":"你好"}` —— **那正是 Vosk 在
        // `setWords(false)`（它的默认值）时的最终结果形态**。
        // 所以这条断言同时钉住了那个前提：创建识别器时必须 `setWords(true)`，
        // 否则置信度永远拿不到（面板上一直显示 `-`）。
        assertNull(VoskResultParser.averageConfidence("""{"text":"你好"}"""))
        assertNull(VoskResultParser.averageConfidence("""{"text":"你好","result":[]}"""))
        assertNull(VoskResultParser.averageConfidence("""{"text":"你好","result":[{"word":"你好"}]}"""))
        assertNull(VoskResultParser.averageConfidence(""))
    }

    @Test
    fun `中间结果里没有置信度 —— 它只有 partial 字段`() {
        assertNull(VoskResultParser.averageConfidence("""{"partial" : "你好"}"""))
    }

    @Test
    fun `形状不对时不崩，返回 null`() {
        // 真实数据里出过一次的坑：`isString` 的 content 会把 JSON 的 null
        // 变成字面量 "null"。这里一并把「字符串形式的数字」也挡在外面。
        assertNull(VoskResultParser.averageConfidence("""{"result":"不是数组"}"""))
        assertNull(VoskResultParser.averageConfidence("""{"result":[{"conf":"0.9"}]}"""))
        assertNull(VoskResultParser.averageConfidence("""{"result":[{"conf":null}]}"""))
        assertNull(VoskResultParser.averageConfidence("这不是 JSON"))
    }

    @Test
    fun `部分词缺 conf 时只用有值的那些`() {
        val json = """{"result":[{"conf":0.9},{"word":"x"},{"conf":0.5}]}"""

        assertEquals(0.7f, VoskResultParser.averageConfidence(json)!!, 0.001f)
    }
}
