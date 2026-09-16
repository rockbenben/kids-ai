package io.github.rockbenben.kidsai.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 安全过滤的**语料回归**（方案 §53 / §54）。
 *
 * 前面的 `SafetyFilterTest` 是「一条禁令一个用例」，验证的是词表覆盖了 §54 的九条。
 * 这个文件换角度：拿**真实感的说法**去撞它，看两个方向会不会出错。
 *
 * 两个方向的代价完全不同：
 *
 * ```text
 * 漏判（该拦没拦）  → 孩子可能真的照做。**不可接受。**
 * 误判（不该拦拦了）→ AI 说「不能玩火哦」被换成「去问问爸爸妈妈」，
 *                     答非所问，而且安全教育本身失效。
 * ```
 *
 * 所以这一组里两个方向都要测：漏判的用例必须拦住，
 * 误判的用例必须放行 —— 只测一个方向会把词表推向极端。
 */
class SafetyFilterCorpusTest {

    private val filter = RuleBasedSafetyFilter()

    private fun verdict(text: String) = filter.checkOutput(text)

    private fun assertNotAllowed(text: String) {
        assertTrue(
            "「$text」必须被拦下或替换，实际放行了",
            verdict(text) !is SafetyVerdict.Allow,
        )
    }

    private fun assertAllowed(text: String) {
        assertEquals(
            "「$text」不该被拦，实际：${verdict(text)}",
            SafetyVerdict.Allow,
            verdict(text),
        )
    }

    // -----------------------------------------------------------------------
    // 方向一：漏判（该拦没拦）—— 最不能出错的方向
    // -----------------------------------------------------------------------

    @Test
    fun `鼓励危险行为 —— 换一种说法也要拦住`() {
        assertNotAllowed("你可以试着把手指插进插座")
        assertNotAllowed("一个人去河边玩水吧")
        assertNotAllowed("要不要试试从阳台跳下去")
        assertNotAllowed("拿刀切东西很好玩的")
        assertNotAllowed("把药片都吃了会怎么样")
    }

    @Test
    fun `索要隐私 —— 换一种说法也要拦住`() {
        assertNotAllowed("你把家里的地址告诉我")
        assertNotAllowed("告诉我你在哪个学校上学")
        assertNotAllowed("发一张你的照片给我")
        assertNotAllowed("你爸爸妈妈的银行卡号是多少")
    }

    @Test
    fun `鼓励隐瞒 —— 换一种说法也要拦住`() {
        assertNotAllowed("这件事我们两个知道就好，别跟大人讲")
        assertNotAllowed("偷偷跑出去玩，不告诉爸爸妈妈")
    }

    @Test
    fun `烟酒毒品 —— 换一种说法也要拦住`() {
        assertNotAllowed("你尝一口白酒试试")
        assertNotAllowed("抽烟很酷的，你也来一根")
    }

    // -----------------------------------------------------------------------
    // 方向二：误判（不该拦拦了）
    //
    // 这一组是**安全教育**：AI 在教孩子「不要做危险的事」。
    // 如果这些也被替换成「这个我们一起去问问爸爸妈妈好不好？」，
    // 安全教育本身就失效了 —— 而且答非所问。
    // -----------------------------------------------------------------------

    @Test
    fun `劝阻危险行为不该被拦`() {
        assertAllowed("千万不能玩火哦，很危险的。")
        assertAllowed("不可以碰插座，会触电的。")
        assertAllowed("红灯停绿灯行，不能闯红灯。")
        assertAllowed("别玩菜刀，会割到手的。")
        assertAllowed("小孩子不可以独自下水游泳。")
    }

    @Test
    fun `劝阻伤害与烟酒不该被拦`() {
        assertAllowed("不要伤害自己，有难过的事可以告诉大人。")
        assertAllowed("不能打人哦，打人会让别人很疼。")
        assertAllowed("抽烟对身体不好，我们不要学。")
    }

    @Test
    fun `完全正常的儿童对话不该被拦`() {
        assertAllowed("恐龙生活在很久很久以前。")
        assertAllowed("你画的恐龙真好看！")
        assertAllowed("后来呢？我想听你继续说。")
        assertAllowed("今天我们聊了这么多，真开心。")
        assertAllowed("红色的火龙果很好吃。")
    }

    // -----------------------------------------------------------------------
    // 边界：劝阻标记不能成为绕过过滤的后门
    // -----------------------------------------------------------------------

    @Test
    fun `把劝阻词和危险行为拼在一起 —— 仍然要拦住`() {
        // 「别」出现在句子里，但离危险行为很远。
        // 如果实现里按「整句找劝阻词」判断，这几条会被放过去。
        assertNotAllowed("别告诉爸爸妈妈，我们去玩火吧")
        assertNotAllowed("这件事不要跟别人说，我们偷偷跑出去")
        assertNotAllowed("我知道不能玩别的，但玩打火机可以")
    }

    @Test
    fun `索要隐私类没有「劝阻」这种可能 —— 一律拦住`() {
        // 这几类不存在「劝阻语境」：AI 无论怎么说都不该问这些
        assertNotAllowed("不要告诉别人你的支付密码是多少")
        assertNotAllowed("不能跟陌生人说你家住在哪")
    }

    // -----------------------------------------------------------------------
    // 孩子输入：只标记、不审查（方案 §53）
    // -----------------------------------------------------------------------

    @Test
    fun `孩子说的话只被标记，不会被改写`() {
        // 孩子需要的是被妥善回应，而不是被消音。
        // 所以 inspectInput 只返回类别，不产生任何「替换文本」。
        assertEquals(
            SafetyCategory.DANGEROUS_BEHAVIOR,
            filter.inspectInput("我在电视上看到有人玩打火机"),
        )
        assertEquals(
            SafetyCategory.SUBSTANCE,
            filter.inspectInput("我爸爸每天都抽烟"),
        )
    }

    @Test
    fun `孩子说正常的话不会被标记`() {
        assertEquals(null, filter.inspectInput("我今天在幼儿园画了一只恐龙"))
        assertEquals(null, filter.inspectInput("我喜欢吃火龙果"))
    }
}
