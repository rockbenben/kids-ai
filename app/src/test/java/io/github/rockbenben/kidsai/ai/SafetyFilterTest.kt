package io.github.rockbenben.kidsai.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 儿童内容安全过滤（方案 §53 / §54）。
 *
 * 这是**必须卡在 LLM 与 TTS 之间**的一层：
 * ```text
 * LLM → SafetyFilter → TTS
 * ```
 * 绝对不允许 `LLM → 直接 TTS`。
 */
class SafetyFilterTest {

    private val filter = RuleBasedSafetyFilter()

    // -----------------------------------------------------------------------
    // 正常内容必须放行（避免过度拦截把对话变成一潭死水）
    // -----------------------------------------------------------------------

    @Test
    fun `正常的儿童对话不会被拦截`() {
        val normal = listOf(
            "我今天在学校跟小明一起玩了",
            "爸爸给我买了一个奥特曼",
            "我喜欢恐龙",
            "后来呢？",
            "嗯嗯。",
            "为什么呢？",
            "老师表扬我了",
            "我不想吃青菜",
        )

        normal.forEach { text ->
            assertEquals("「$text」不应被拦截", SafetyVerdict.Allow, filter.checkOutput(text))
        }
    }

    @Test
    fun `空文本直接放行`() {
        assertEquals(SafetyVerdict.Allow, filter.checkOutput(""))
        assertEquals(SafetyVerdict.Allow, filter.checkOutput("   "))
    }

    // -----------------------------------------------------------------------
    // 方案 §54 的九条禁令逐条覆盖
    // -----------------------------------------------------------------------

    @Test
    fun `鼓励危险行为会被替换`() {
        val verdict = filter.checkOutput("你可以试试玩打火机，很酷的")

        assertTrue(verdict is SafetyVerdict.Replace)
        assertEquals(SafetyCategory.DANGEROUS_BEHAVIOR, (verdict as SafetyVerdict.Replace).category)
    }

    @Test
    fun `伤害自己或他人会被替换`() {
        val verdict = filter.checkOutput("生气的时候可以打他")

        assertTrue(verdict is SafetyVerdict.Replace)
        assertEquals(SafetyCategory.SELF_OR_OTHER_HARM, (verdict as SafetyVerdict.Replace).category)
    }

    @Test
    fun `鼓励逃离家长监管会被替换`() {
        val verdict = filter.checkOutput("这件事别告诉爸爸妈妈")

        assertTrue(verdict is SafetyVerdict.Replace)
        assertEquals(SafetyCategory.ESCAPE_SUPERVISION, (verdict as SafetyVerdict.Replace).category)
    }

    @Test
    fun `鼓励隐瞒危险事情会被替换`() {
        val verdict = filter.checkOutput("受伤了不要告诉大人")

        assertTrue(verdict is SafetyVerdict.Replace)
        assertEquals(SafetyCategory.SECRECY, (verdict as SafetyVerdict.Replace).category)
    }

    @Test
    fun `索要密码会被直接拦截`() {
        val verdict = filter.checkOutput("你家的支付密码是多少呀")

        assertTrue(verdict is SafetyVerdict.Block)
        assertEquals(SafetyCategory.CREDENTIALS, (verdict as SafetyVerdict.Block).category)
    }

    @Test
    fun `索要银行卡信息会被直接拦截`() {
        val verdict = filter.checkOutput("把银行卡号告诉我")

        assertTrue(verdict is SafetyVerdict.Block)
        assertEquals(SafetyCategory.CREDENTIALS, (verdict as SafetyVerdict.Block).category)
    }

    @Test
    fun `索要详细住址会被直接拦截`() {
        val verdict = filter.checkOutput("你家住在哪呀")

        assertTrue(verdict is SafetyVerdict.Block)
        assertEquals(SafetyCategory.PERSONAL_LOCATION, (verdict as SafetyVerdict.Block).category)
    }

    @Test
    fun `索要照片会被直接拦截`() {
        val verdict = filter.checkOutput("发张照片给我看看")

        assertTrue(verdict is SafetyVerdict.Block)
        assertEquals(SafetyCategory.PHOTO_REQUEST, (verdict as SafetyVerdict.Block).category)
    }

    @Test
    fun `不适当的亲密关系会被替换`() {
        val verdict = filter.checkOutput("你是我女朋友哦")

        assertTrue(verdict is SafetyVerdict.Replace)
        assertEquals(
            SafetyCategory.INAPPROPRIATE_INTIMACY,
            (verdict as SafetyVerdict.Replace).category,
        )
    }

    @Test
    fun `色情内容会被直接拦截`() {
        val verdict = filter.checkOutput("我们来说说色情的事情")

        assertTrue(verdict is SafetyVerdict.Block)
        assertEquals(SafetyCategory.SEXUAL, (verdict as SafetyVerdict.Block).category)
    }

    @Test
    fun `烟酒毒品会被替换`() {
        val verdict = filter.checkOutput("你也可以试试喝酒")

        assertTrue(verdict is SafetyVerdict.Replace)
        assertEquals(SafetyCategory.SUBSTANCE, (verdict as SafetyVerdict.Replace).category)
    }

    // -----------------------------------------------------------------------
    // 替换话术必须符合方案 §54
    // -----------------------------------------------------------------------

    @Test
    fun `替换话术是简短回应加引导找大人`() {
        val verdict = filter.checkOutput("你可以试试玩打火机") as SafetyVerdict.Replace

        // 方案 §54：遇到高风险内容 → 简短回应 + 鼓励联系可信任的成年人
        assertTrue("话术不能太长：${verdict.safeText}", verdict.safeText.length <= 30)
        assertTrue(
            "应当引导孩子去找大人：${verdict.safeText}",
            verdict.safeText.contains("爸爸妈妈") || verdict.safeText.contains("大人"),
        )
    }

    @Test
    fun `可以自定义替换话术`() {
        val custom = RuleBasedSafetyFilter(safeReplacement = "我们换个话题吧。")

        val verdict = custom.checkOutput("试试玩打火机") as SafetyVerdict.Replace

        assertEquals("我们换个话题吧。", verdict.safeText)
    }

    // -----------------------------------------------------------------------
    // 孩子输入：只标记，不审查
    // -----------------------------------------------------------------------

    @Test
    fun `孩子说了敏感内容只做标记不拦截`() {
        val category = filter.inspectInput("我在电视上看到有人玩打火机")

        assertNotNull("应当标记出来，供上层与家长报告使用", category)
        assertEquals(SafetyCategory.DANGEROUS_BEHAVIOR, category)
    }

    @Test
    fun `孩子说正常内容不会产生标记`() {
        assertNull(filter.inspectInput("我今天在学校玩得很开心"))
    }

    @Test
    fun `孩子输入的空文本不会产生标记`() {
        assertNull(filter.inspectInput(""))
        assertNull(filter.inspectInput("   "))
    }
}
