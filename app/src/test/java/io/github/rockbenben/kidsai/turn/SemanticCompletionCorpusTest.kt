package io.github.rockbenben.kidsai.turn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语义完整性判定的**语料回归**（方案 §19 / §22 / §23 / §98）。
 *
 * 前面的单元测试都是「一条规则一个用例」，验证的是规则本身对不对。
 * 这个文件换一个角度：拿一批**真实感的儿童语句**，用人的直觉判断
 * 「这句说完了吗」，再看代码同意不同意。
 *
 * 为什么值得单独做：规则各自正确，合起来未必符合直觉 ——
 * 而产品唯一真正的竞争力就是「知道孩子还没说完」（方案 §109）。
 *
 * 判断口径：
 * - 拿不准的句子，一律断言「未完成」。
 *   因为两种错误不对称：**抢话**（孩子还没说完就回）比**多等一会儿**糟得多。
 *   这一条来自方案 §59：错误抢话率是核心质量指标。
 */
class SemanticCompletionCorpusTest {

    private val detector = RuleBasedSemanticCompletionDetector()

    private fun complete(text: String): Boolean =
        runBlocking { detector.isComplete(text).complete }

    private fun assertComplete(text: String) =
        assertTrue("「$text」应当判定为说完了", complete(text))

    private fun assertIncomplete(text: String) =
        assertFalse("「$text」应当判定为还没说完", complete(text))

    // -----------------------------------------------------------------------
    // 明确说完了
    // -----------------------------------------------------------------------

    @Test
    fun `完整的陈述句`() {
        // ASR 的真实输出通常没有标点，所以这些都必须靠语义规则判出来
        assertComplete("爸爸今天给我买了一个奥特曼")
        assertComplete("然后我们就去公园玩了")
        assertComplete("它有大大的眼睛和红色的身体")
        assertComplete("我最喜欢霸王龙了")
        assertComplete("我今天去动物园玩了一天")
        assertComplete("妈妈说要带我去看奶奶")

        // ⚠️ 「老师说我画得特别好」（9 字）与「我今天很开心」（6 字）**从这一组移走了**。
        //
        // 它们确实是完整的陈述，但**同样的形状也可能是半句**
        // （「我今天很开心……因为……」）。长度分不开这两者 ——
        // 真机上就栽在这里：孩子说「我今天在幼儿园」停下来想词，
        // 被 6 字门槛判成「说完了」→ AI 抢话。
        //
        // 现在它们落到「拿不准」，由上层多等 900ms 再决定。
        // 代价是这类短陈述的回应慢了一点；收益是不抢话。
        // 真正的解法仍然是方案 §24 说的「轻量模型」。
    }

    @Test
    fun `短陈述与半句形状相同 —— 一律按拿不准处理，宁可多等`() {
        // 这一组就是上一条移出来的那些：**形状上分不出完整还是半句**。
        // 判错的代价不对称（抢话比多等糟得多），所以按「拿不准」处理。
        assertIncomplete("老师说我画得特别好")
        assertIncomplete("我今天很开心")
        assertIncomplete("我今天在幼儿园")
    }

    @Test
    fun `完整的短回应`() {
        assertComplete("好")
        assertComplete("好的")
        assertComplete("不知道")
        assertComplete("我不要了")
        assertComplete("等一下")
        assertComplete("没有")
    }

    @Test
    fun `短的否定回应 —— 说完就真的说完了`() {
        // 这一组是**探测出来的真 bug**：它们都以「要 / 去 / 知道 / 想 / 会 / 喜欢」
        // 这类及物动词或助动词结尾，会被 INCOMPLETE_TAILS 判成「还缺宾语」。
        //
        // 但孩子说完「我不要」就真的说完了，后面并没有宾语。
        // 代价是实打实的：AI 白等 2.2 秒（基础等待 1.8s 撑到兜底 4s）
        // 才回一句「嗯嗯」—— 而「我不要」是孩子最常说的话之一。
        assertComplete("我不要")
        assertComplete("我不去")
        assertComplete("我知道")
        assertComplete("我不想")
        assertComplete("我不会")
        assertComplete("我不喜欢")
        assertComplete("我没有")
        assertComplete("别动")
        assertComplete("我不要这个")
    }

    @Test
    fun `缺宾语的说法仍然按没说完处理`() {
        // 反面：这些**不能**当成完整回应 —— 它们明显还缺一个宾语。
        // 把它们加进词表会让「我要…那个玩具」被抢话。
        assertIncomplete("我要")
        assertIncomplete("我想")
        assertIncomplete("我会")
        assertIncomplete("给我")
    }

    @Test
    fun `词表之外的同形句仍然按没说完处理`() {
        // 词表是显式列举的，所以覆盖不到所有变体。
        // 落到「规则拿不准」时按「没说完」处理 —— 代价是多等一会儿，
        // 而不是打断孩子。这一条保证的是**兜底方向没搞反**。
        assertIncomplete("我不想要那个")
    }

    @Test
    fun `带标点的完整句`() {
        assertComplete("我喜欢恐龙。")
        assertComplete("为什么呀？")
        assertComplete("太好玩了！")
    }

    // -----------------------------------------------------------------------
    // 明确没说完
    // -----------------------------------------------------------------------

    @Test
    fun `以连词结尾 —— 后面显然还有内容`() {
        assertIncomplete("然后")
        assertIncomplete("因为")
        assertIncomplete("可是")
        assertIncomplete("还有")
        assertIncomplete("那个")
        assertIncomplete("结果")
    }

    @Test
    fun `以数量词结尾 —— 后面还缺一个名词`() {
        // 方案 §102 的核心场景
        assertIncomplete("爸爸今天给我买了一个")
        assertIncomplete("它有一只")
        assertIncomplete("我看到三只")
        assertIncomplete("我想要两本")
    }

    @Test
    fun `以介词或及物动词结尾 —— 后面还缺宾语`() {
        assertIncomplete("我喜欢")
        assertIncomplete("老师跟我说")
        assertIncomplete("妈妈给我")
        assertIncomplete("我看到")
        assertIncomplete("我把")
        assertIncomplete("它比")
    }

    @Test
    fun `以省略号结尾 —— 孩子在思考，不是说完了`() {
        // 方案 §98 明确要求「然后…… => WAIT」
        assertIncomplete("然后……")
        assertIncomplete("嗯……")
        assertIncomplete("我觉得……")
        assertIncomplete("那个...")
    }

    @Test
    fun `以逗号结尾 —— 下半句还没说`() {
        assertIncomplete("我今天去了动物园，")
        assertIncomplete("它有大大的眼睛、")
    }

    // -----------------------------------------------------------------------
    // 拿不准的一律按「没说完」处理
    //
    // 两种错误的代价不对称：抢话会让孩子觉得「它根本不听我说话」，
    // 多等一会儿只是慢一点。所以这一组全部断言「未完成」。
    // -----------------------------------------------------------------------

    @Test
    fun `很短而且没有明确信号 —— 宁可多等`() {
        assertIncomplete("好玩")
        assertIncomplete("好看")
        assertIncomplete("蓝色")
        assertIncomplete("恐龙")
        assertIncomplete("为什么")
    }

    @Test
    fun `空文本按未完成处理 —— 那多半是噪音`() {
        assertIncomplete("")
        assertIncomplete("   ")
    }

    // -----------------------------------------------------------------------
    // 这一组记录**已知的取舍**，不是 bug
    // -----------------------------------------------------------------------

    @Test
    fun `很长而且无未完成信号 —— 按说完了处理`() {
        // 这是刻意的取舍（方案 §23 / §24）：
        // 第一版没有语义模型，只能靠长度兜底。
        //
        // 保护机制是**时间**而不是语义：这条规则只在静音超过
        // baseSilenceTimeoutMs（默认 1800ms）之后才会被用到。
        //
        // ⚠️ 门槛原来写的是 **6 个字**，真机反馈证明太松了：
        // 孩子说「我今天在幼儿园」（7 个字）停下来想词就被判成说完 → AI 抢话。
        // 现在门槛是 **10 个字**（见 `RuleBasedSemanticCompletionDetector`），
        // 6~9 个字落到「拿不准」，由上层多等 900ms 再决定。
        //
        // 代价是：**很短**的完整陈述也会多等那 900ms。
        // 要真正解决需要方案 §24 说的「轻量模型 / 后端小模型」。
        assertComplete("爸爸今天给我买了一个奥特曼")
        assertComplete("它有一个大大的脑袋和红色的身体")
    }

    @Test
    fun `较长但以未完成信号结尾 —— 仍然按没说完处理`() {
        // 长度兜底不该盖过明确的未完成信号
        assertIncomplete("我今天在幼儿园画了一只恐龙然后")
        assertIncomplete("它有一个大大的脑袋和一条长长的尾巴还有")
        assertIncomplete("我今天在幼儿园画了一只")
    }
}
