package io.github.rockbenben.kidsai.turn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则型语义完整性判断（方案 §22 / §23 / §102）。
 *
 * 这是「AI 会不会抢话」的第一道闸门，所以规则要一条条钉住。
 *
 * 判错的代价是不对称的：多等一会儿孩子没感觉，抢一次话孩子就不想说了。
 * 因此这里的断言刻意偏向「宁可判成没说完」。
 */
class RuleBasedSemanticCompletionDetectorTest {

    private val detector = RuleBasedSemanticCompletionDetector()

    private fun check(text: String): CompletionResult = runBlocking {
        detector.isComplete(text)
    }

    private fun assertIncomplete(text: String, minConfidence: Float = 0.7f) {
        val result = check(text)
        assertFalse("「$text」应判为未说完，实际：$result", result.complete)
        assertTrue(
            "「$text」的置信度 ${result.confidence} 应 >= $minConfidence（否则上层不会等）",
            result.confidence >= minConfidence,
        )
    }

    private fun assertComplete(text: String) {
        val result = check(text)
        assertTrue("「$text」应判为完整，实际：$result", result.complete)
    }

// -----------------------------------------------------------------------
    // 疑问词结尾（2026-09-18 新增）
    //
    // 真机反馈：「感觉每次问你都要等」。而「问你」正是最该快的场景 ——
    // 孩子问完了，答案就该来。
    //
    // 这一条对本机识别（Vosk）尤其重要：**它不给标点**，
    // 所以「恐龙是什么」不会以「？」结尾，靠标点那条规则永远命中不了。
    // -----------------------------------------------------------------------

    @Test
    fun `以疑问词结尾说明问完了`() {
        for (text in listOf(
            "恐龙是什么",
            "它在哪里",
            "这是谁的",
            "现在几点",
            "我要哪个",
            "你想吃什么",
        )) {
            assertComplete(text)
        }
    }

    @Test
    fun `单字语气词结尾的疑问句也算问完了`() {
        // 「好吗」「是吗」本身就是完整的问题，而且孩子很常说。
        for (text in listOf("好吗", "是吗", "可以吧", "走吧")) {
            assertComplete(text)
        }
    }

    @Test
    fun `只在句首用的疑问词单独出现时算没说完`() {
        // ⚠️ 这条是这条新规则最要紧的反例。
        //
        // 「为什么」恰好以「什么」结尾，而它单独出现时是**没说完** ——
        // 孩子在组织后半句（「为什么……天空是蓝色的」）。
        // 不排除的话，AI 会在他刚要接着说的时候抢话 ——
        // 而那正是上一轮真机反馈里最刺耳的那条。
        for (text in listOf("为什么", "什么", "哪里", "哪儿", "哪个", "多少")) {
            assertIncomplete(text, minConfidence = 0.0f)
        }
    }

    @Test
    fun `疑问词出现在句子中间不算问完了`() {
        // 判据是「**结尾**是疑问词」，不是 contains —— 否则任何提到疑问词的
        // 陈述句都会被当成问完了。
        //
        // ⚠️ 这里用 minConfidence = 0：它落到「拿不准」（0.40）而不是
        // 「明确未完成」（≥0.7）—— 而上层对这两种的处理不同
        // （拿不准会多等一点再决定）。断言「不完整」就够了。
        assertIncomplete("我知道什么恐龙最大", minConfidence = 0.0f)
    }

    // -----------------------------------------------------------------------
    // 方案 §102 的核心场景
    // -----------------------------------------------------------------------

    @Test
    fun `以数量词结尾的句子明显没说完`() {
        // 「爸爸今天给我买了一个」——后面还缺一个名词。
        // 这就是方案 §102 验收标准里那个「停顿 2 秒也不能回复」的例子。
        assertIncomplete("爸爸今天给我买了一个")

        assertIncomplete("这是一只")
        assertIncomplete("我看到两辆")
        assertIncomplete("我吃了三个")
    }

    @Test
    fun `以连词结尾的句子明显没说完`() {
        assertIncomplete("然后")
        assertIncomplete("因为")
        assertIncomplete("可是")
        assertIncomplete("还有")
        assertIncomplete("爸爸今天给我买了一个玩具然后")
        assertIncomplete("我今天在学校就是")
        assertIncomplete("我要那个")
    }

    @Test
    fun `以介词或助动词结尾的句子明显没说完`() {
        assertIncomplete("我把")
        assertIncomplete("我给")
        assertIncomplete("我跟")
        assertIncomplete("我要")
        assertIncomplete("我喜欢")
        assertIncomplete("我告诉")
    }

    @Test
    fun `以逗号结尾的句子明显没说完`() {
        assertIncomplete("爸爸今天给我买了一个，")
        assertIncomplete("我今天在学校、")
    }

    // -----------------------------------------------------------------------
    // 完整的句子
    // -----------------------------------------------------------------------

    @Test
    fun `以句末标点结尾就是完整的`() {
        assertComplete("爸爸今天给我买了一个奥特曼。")
        assertComplete("今天在学校很开心！")
        assertComplete("你在做什么？")
        assertComplete("真的吗?")
    }

    @Test
    fun `以句末语气词结尾倾向于完整`() {
        assertComplete("我今年五岁了")
        assertComplete("然后呢")
        assertComplete("好吧")
        assertComplete("你在干嘛呀")
    }

    @Test
    fun `足够长的陈述即使没有标点也算完整`() {
        // ASR 结果经常没有标点，不能只靠标点判断
        assertComplete("我今天在学校跟小明一起玩")
        assertComplete("妈妈说明天带我去动物园")
    }

    @Test
    fun `六个字左右又没有线索时算「拿不准」，不算完整`() {
        // ⚠️ 门槛原来是 **6 个字**，而真机反馈证明它太松：
        //
        //   孩子：「我今天在幼儿园……」（7 个字，停下来想词约 2 秒）
        //   系统：判成「说完了」→ END → AI 在他刚要接着说的时候抢话
        //
        // 6 个中文字只有两三个词，远远不够说明一个句子说完了 ——
        // 而孩子的话本来就不长。现在 6~9 个字又没有线索时落到「拿不准」，
        // 由上层**多等一点**再决定（`TurnConfig.uncertainExtraWaitMs`）。
        val result = check("我今天在幼儿园")

        assertFalse("7 个字不足以断定说完了，实际：$result", result.complete)
        assertTrue(
            "应当是「拿不准」（低置信度），而不是「有把握地未完成」—— " +
                "两者在上层的等待时长不同。实际置信度 ${result.confidence}",
            result.confidence < 0.7f,
        )
    }

    @Test
    fun `本身就是完整短回应的短语不会被词尾规则误伤`() {
        // 「现在」以介词「在」结尾、「要」以助动词「要」结尾，
        // 但它们整体就是完整的回答。
        assertComplete("现在")
        assertComplete("要")
        assertComplete("好")
        assertComplete("嗯嗯")
        assertComplete("知道了")
        assertComplete("谢谢你")
    }

    // -----------------------------------------------------------------------
    // 不确定
    // -----------------------------------------------------------------------

    @Test
    fun `规则拿不准时给出低置信度而不是硬猜`() {
        val result = check("红色的")

        assertFalse(result.complete)
        assertTrue(
            "置信度应低于阈值，让上层不要让孩子干等：${result.confidence}",
            result.confidence < 0.7f,
        )
    }

    @Test
    fun `空文本给出最低置信度`() {
        val result = check("")

        assertFalse(result.complete)
        assertTrue(result.confidence < 0.5f)
        assertTrue(result.reason.isNotBlank())
    }

    @Test
    fun `纯空白与前后空白都会被处理`() {
        assertFalse(check("   ").complete)
        // 前后空白不应影响判断
        assertComplete("  爸爸今天给我买了一个奥特曼。  ")
        assertIncomplete("  爸爸今天给我买了一个  ")
    }

    // -----------------------------------------------------------------------
    // 回归保护
    // -----------------------------------------------------------------------

    @Test
    fun `每个结果都必须带一个可读的依据`() {
        val samples = listOf(
            "", "好", "现在", "爸爸今天给我买了一个", "然后",
            "爸爸今天给我买了一个奥特曼。", "我今天在学校跟小明一起玩", "红色的",
        )

        samples.forEach { text ->
            val result = check(text)
            assertTrue("「$text」缺少 reason", result.reason.isNotBlank())
            assertTrue("「$text」的置信度越界：${result.confidence}", result.confidence in 0f..1f)
        }
    }

    @Test
    fun `判断是纯函数，重复调用结果一致`() {
        val text = "爸爸今天给我买了一个"

        assertEquals(check(text), check(text))
    }
}
