package io.github.rockbenben.kidsai.ui.component

import io.github.rockbenben.kidsai.classifier.RuleBasedSpeechClassifier
import io.github.rockbenben.kidsai.conversation.BARGE_IN_IGNORE
import io.github.rockbenben.kidsai.conversation.BARGE_IN_INTERRUPT
import io.github.rockbenben.kidsai.conversation.BARGE_IN_PENDING
import io.github.rockbenben.kidsai.conversation.BargeInJudge
import io.github.rockbenben.kidsai.conversation.BargeInVerdict
import io.github.rockbenben.kidsai.conversation.ConversationDebugState
import io.github.rockbenben.kidsai.conversation.ConversationState
import io.github.rockbenben.kidsai.conversation.ConversationMetrics
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「复制出去的诊断报告里不能有孩子说的话」—— 这条红线的**专项守卫**。
 *
 * ## 为什么单独一个文件
 *
 * 报告里有好几个「依据 / 原因」字段，它们各自住在一个类里：
 * ```text
 * speechClassReason   ← RuleBasedSpeechClassifier
 * bargeInReason       ← BargeInJudge + ConversationEngineImpl
 * turnSemanticReason  ← RuleBasedSemanticCompletionDetector
 * ```
 * 每个字段单独看都很无辜 —— 「给个依据方便排查嘛」。而它们**都会被复制出去**。
 * 所以这条规矩必须在**报告这一层**被守，而不是指望每个生产者自己记得。
 *
 * ## 判据是 4-gram，不是整句
 *
 * 只断言「报告里没有整句原话」是**抓不到**的：理由里往往只截前 20 个字，
 * 而整句有 15 个字以上时两者不相等。实测就是这样漏过去的 ——
 * 第一版 `BargeInJudge.explain` 写的是「「我今天在幼儿园把午饭全吃完了」是…」，
 * 而 `DebugPanelTest` 那条只查整句，照样绿。
 *
 * 所以这里把原话切成**所有 4 字片段**逐个查。孩子的一句话只要有一处
 * 被带出去，就一定会有某个片段命中。
 *
 * ## ⚠️ 反方向也要测
 *
 * 「报告里什么都没有」也能让上面那条过。所以第二条断言要求报告**确实
 * 给出了长度** —— 那是替代原话的信息，缺了它排查就瞎了。
 */
class DiagnosticsPrivacyTest {

    private val classifier = RuleBasedSpeechClassifier()
    private val judge = BargeInJudge()

    /** 一句有辨识度的话：4-gram 不可能在标签文字里偶然出现。 */
    private val childSaid = "我今天在幼儿园把午饭全吃完了"

    private fun report(debug: ConversationDebugState) = diagnosticsReport(debug, "0.1.0 (1)")

    private fun classifyReason(text: String): String = runBlocking {
        classifier.classify(text, asrConfidence = 0.92f, speechDurationMs = 2_000).reason
    }

    /**
     * 分类器**三条**有文本的分支。
     *
     * ⚠️ 三条都要过一遍 —— 只测 `CHILD_SPEECH` 那一支的话，
     * 「把原文嵌回咳嗽/笑声那两支」不会有任何用例变红
     * （实测就是这么发现的，见下面 `bargeInReasons` 的注释）。
     */
    private val classifyReasons: List<String>
        get() = listOf(
            classifyReason(childSaid), // CHILD_SPEECH
            classifyReason("咳咳"), // COUGH
            classifyReason("哈哈哈"), // LAUGHTER
        )

    /**
     * 打断依据的**两个** verdict。
     *
     * ⚠️ 两个都要 —— 只测 `INTERRUPT` 的话，「把原文嵌回 `IGNORE` 那一支」
     * 会**全绿**。这正是变异验证抓到的：第一版这里只调了 `INTERRUPT`，
     * 而变异改的恰好是 `IGNORE` 那一行。
     */
    private val bargeInReasons: List<String>
        get() = BargeInVerdict.entries.map { judge.explain(childSaid, it) }

    private fun assertNoChildWords(text: String, what: String) {
        childSaid.windowed(4).forEach { gram ->
            assertFalse(
                "$what 里出现了孩子原话的片段「$gram」—— 它会离开这台设备。实际：\n$text",
                text.contains(gram),
            )
        }
    }

    @Test
    fun `每一个「依据」字段本身都不能带原文`() {
        // 先用真实的生产者把**所有**分支都过一遍。
        // 这一条比下面那条更早失败，也更容易定位是哪个类的问题。
        classifyReasons.forEach { assertNoChildWords(it, "RuleBasedSpeechClassifier.reason") }
        bargeInReasons.forEach { assertNoChildWords(it, "BargeInJudge.explain") }
    }

    @Test
    fun `报告里不能出现孩子原话的任何一个片段`() {
        // 再在**报告那一层**验一次：字段干净不等于拼起来干净
        // （将来有人往报告里加一行「原话前 10 个字」，只有这一层能拦住）。
        //
        // 组合着来：分类依据 3 支 × 打断依据 2 支，每一对都拼一份报告。
        classifyReasons.forEach { classifyReason ->
            bargeInReasons.forEach { bargeInReason ->
                val text = report(
                    ConversationDebugState(
                        state = ConversationState.Listening,
                        // 面板上本来就显示原文（本机、临时），报告里必须只剩长度
                        asrPartialText = childSaid,
                        asrFinalText = childSaid,
                        chatText = childSaid,
                        speechClass = "CHILD_SPEECH",
                        speechClassReason = classifyReason,
                        bargeInDecision = BARGE_IN_INTERRUPT,
                        bargeInReason = bargeInReason,
                        turnSemanticReason = "有疑问词，按完整处理",
                        metrics = ConversationMetrics(bargeInCount = 1, lastBargeInLatencyMs = 620),
                        ignoredBargeInCount = 3,
                    ),
                )

                assertNoChildWords(text, "诊断报告")
            }
        }
    }

    @Test
    fun `报告仍然要说清长度与判定，否则排查就瞎了`() {
        // 反面：把上面那些字段全删掉也能让第一条过 —— 那样等于什么都没报。
        val text = report(
            ConversationDebugState(
                state = ConversationState.Listening,
                asrFinalText = childSaid,
                speechClass = "COUGH",
                speechClassReason = runBlocking {
                    classifier.classify("咳咳", 0.85f, 400).reason
                },
                bargeInDecision = BARGE_IN_IGNORE,
                bargeInReason = judge.explain("嗯", BargeInVerdict.IGNORE),
                ignoredBargeInCount = 3,
                metrics = ConversationMetrics(bargeInCount = 1, lastBargeInLatencyMs = 620),
            ),
        )

        // 长度：替代原话的那条信息
        assertTrue("要给原话的长度，实际：\n$text", text.contains("${childSaid.length} 字"))
        // 伪双工那一节：判定、依据、被忽略的次数都要在
        assertTrue("要有打断判定，实际：\n$text", text.contains(BARGE_IN_IGNORE))
        assertTrue("要有依据，实际：\n$text", text.contains("填充"))
        assertTrue("要有被忽略的次数，实际：\n$text", text.contains("3"))
        // 声音分类那一节
        assertTrue("要有声音分类，实际：\n$text", text.contains("COUGH"))
        assertTrue("分类依据也要在，实际：\n$text", text.contains("咳嗽"))
    }

    @Test
    fun `待定状态的判定也要能看出来`() {
        // `PENDING` 是「AI 还在说，判定还没做」—— 卡在这个状态
        // 说明识别一直没给文本，那正是排查时最需要看到的。
        val text = report(
            ConversationDebugState(
                bargeInDecision = BARGE_IN_PENDING,
                bargeInReason = "AI 正在出声，孩子开口了 512ms —— 等识别出内容再决定要不要停",
            ),
        )

        assertTrue(text.contains(BARGE_IN_PENDING))
        assertTrue(text.contains("512ms"))
    }
}
