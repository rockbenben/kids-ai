package io.github.rockbenben.kidsai.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 伪双工的判据：孩子插话时说的到底是**一句话**，还是**一声附和**。
 *
 * ## 这条判据为什么值得单独一个测试文件
 *
 * 它决定「AI 会不会被吞掉孩子的话」—— 两种误判的代价不对称：
 * ```text
 * 该停而没停（把「不对！」当成填充词） → 孩子的话被吞掉，他得再说一遍
 * 该忽略而停了（把「嗯」当成一句话）   → 多停一次，AI 少说半句
 * ```
 * 前者更糟，所以判据是**黑名单**：只有明确认出是填充词才忽略。
 * 下面每一组用例都在钉住这条线的**位置**。
 */
class BargeInJudgeTest {

    private val judge = BargeInJudge()

    // -----------------------------------------------------------------------
    // 忽略：纯粹的感叹 / 语气词
    // -----------------------------------------------------------------------

    @Test
    fun `纯粹的感叹词算附和，不该打断`() {
        listOf("嗯", "嗯嗯", "哦", "噢", "喔", "呃", "诶", "唉", "哎", "啊").forEach { text ->
            assertEquals(
                "「$text」是语气词，不该打断 AI",
                BargeInVerdict.IGNORE,
                judge.judge(text),
            )
        }
    }

    @Test
    fun `带标点的语气词照样算附和`() {
        // ASR 不会规规矩矩只吐一个字：一次「嗯」常常写成「嗯。」「嗯，」
        // 「嗯 嗯」。不归一化的话这些会落到「有内容」那一侧，
        // 于是伪双工对**真实**的识别输出完全失效 —— 而单元测试全绿。
        listOf("嗯。", "嗯，", "嗯 嗯", "哦！", "啊…", "呃、").forEach { text ->
            assertEquals(
                "「$text」归一化之后是语气词，不该打断 AI",
                BargeInVerdict.IGNORE,
                judge.judge(text),
            )
        }
    }

    @Test
    fun `同一个语气字重复很多次也算附和`() {
        // 「嗯嗯嗯嗯」没被逐个收进词表（那样词表会无限膨胀），
        // 靠「同一个填充字重复」这条规则兜住。
        assertEquals(BargeInVerdict.IGNORE, judge.judge("嗯嗯嗯嗯嗯"))
        assertEquals(BargeInVerdict.IGNORE, judge.judge("哦哦哦哦"))
    }

    @Test
    fun `空文本按忽略处理`() {
        assertEquals(BargeInVerdict.IGNORE, judge.judge(""))
        assertEquals(BargeInVerdict.IGNORE, judge.judge("   "))
        assertEquals(BargeInVerdict.IGNORE, judge.judge("，。！"))
    }

    // -----------------------------------------------------------------------
    // ★ 不忽略：这些词**同时是附和词和回答**
    //
    // 这一组是整条判据里最容易「顺手加进去」的地方，所以逐个钉住。
    // -----------------------------------------------------------------------

    @Test
    fun `可能是回答的词一律不忽略`() {
        // 「要不要听恐龙的故事？」→「好」「要」「对」都是**回答**。
        // 规则版分不出「附和」和「回答」这两种语境，而分不出时
        // 按那条不对称取舍就该**放行** —— 所以它们全部不在词表里。
        //
        // ⚠️ 有人想把它们加进词表时，这条用例会红。
        // 那时请先回答：孩子回答「好」被吞掉，谁负责？
        listOf("对", "好", "是", "行", "要", "不", "别", "停", "嗯好").forEach { text ->
            assertEquals(
                "「$text」可能是回答，忽略它会丢掉孩子真正说的话",
                BargeInVerdict.INTERRUPT,
                judge.judge(text),
            )
        }
    }

    @Test
    fun `「好好好」不算重复的语气字`() {
        // 「嗯嗯嗯」是附和，「好好好」是连着答应三次 ——
        // 判据是「同一个**填充字**重复」，而「好」不是填充字。
        assertEquals(BargeInVerdict.INTERRUPT, judge.judge("好好好"))
        assertEquals(BargeInVerdict.INTERRUPT, judge.judge("对对对"))
    }

    // -----------------------------------------------------------------------
    // 打断：有实质内容
    // -----------------------------------------------------------------------

    @Test
    fun `有实质内容的话要停下来`() {
        listOf("不是", "恐龙有多大", "我不想听这个", "等一下").forEach { text ->
            assertEquals(
                "「$text」是内容，AI 必须停下来",
                BargeInVerdict.INTERRUPT,
                judge.judge(text),
            )
        }
    }

    @Test
    fun `先附和再反驳的整句算内容`() {
        // 「嗯，我觉得不是」归一化后是「嗯我觉得不是」，整串不相等 →
        // 判成内容。这是对的：孩子已经说到正题了。
        assertEquals(BargeInVerdict.INTERRUPT, judge.judge("嗯，我觉得不是"))
        assertEquals(BargeInVerdict.INTERRUPT, judge.judge("哦对了我还想问"))
    }

    // -----------------------------------------------------------------------
    // 词表自洽
    // -----------------------------------------------------------------------

    @Test
    fun `词表里的单字词都出现在重复字表里`() {
        // 两张表要一起改：加了「咦」到词表却忘了加进重复字表的话，
        // 「咦咦咦」会被判成内容 —— 一个只有长一点的附和才会踩到的漏洞。
        // 这条断言会逼着两处同步。
        val singleCharWords = BargeInJudge.DEFAULT_FILLER_WORDS.filter { it.length == 1 }
        assertTrue("词表里应当有单字词", singleCharWords.isNotEmpty())
        singleCharWords.forEach { word ->
            assertTrue(
                "「$word」在词表里，却没进重复字表 —— 「${word}${word}${word}」会被判成内容",
                word[0] in BargeInJudge.DEFAULT_FILLER_CHARS,
            )
        }
    }

    @Test
    fun `重复字表里没有多余的字`() {
        // 反方向：重复字表里的每个字都应该有一个对应的单字词。
        // 只有「唉」在字表里而词表里是「唉」…… 两边必须严格对应，
        // 否则「哪张表说了算」会变成一个只有读代码才知道的问题。
        val words = BargeInJudge.DEFAULT_FILLER_WORDS
        BargeInJudge.DEFAULT_FILLER_CHARS.forEach { char ->
            assertTrue(
                "「$char」在重复字表里，却没有对应的单字词 —— 两张表对不上",
                char.toString() in words,
            )
        }
    }

    // -----------------------------------------------------------------------
    // 依据文案
    // -----------------------------------------------------------------------

    @Test
    fun `依据文案要说清是哪一种判定`() {
        // 判错了要能看出来是**哪一步**错了。只报一个 INTERRUPT 的话，
        // 「为什么它又被打断了」只能靠猜 —— 见 BargeInJudge.explain。
        val ignore = judge.explain("嗯", BargeInVerdict.IGNORE)
        val interrupt = judge.explain("不是", BargeInVerdict.INTERRUPT)

        assertTrue("忽略那一条要说清是「忽略」：$ignore", ignore.contains("忽略"))
        assertTrue("打断那一条要说清是「停下来」：$interrupt", interrupt.contains("停下来"))
        assertTrue(
            "要给长度 —— 长度对不上就说明是词表没收录：$ignore",
            ignore.contains("1 字"),
        )
    }

    @Test
    fun `依据里不能出现孩子说的话`() {
        // ⚠️ 这条依据经 `ConversationDebugState.bargeInReason` 一路走到
        // 调试面板底部的「复制诊断信息」，而那份报告是要**贴出去**的
        // （离开这台设备）。方案 §7 / §56：只给长度、不给内容。
        //
        // 实测破过一次：第一版写的是「「嗯」是填充/附和词…」，
        // 于是孩子说的前 20 个字跟着报告一起被复制走了。
        val childSaid = "我今天在幼儿园把午饭全吃完了"

        listOf(BargeInVerdict.IGNORE, BargeInVerdict.INTERRUPT).forEach { verdict ->
            val reason = judge.explain(childSaid, verdict)
            childSaid.windowed(4).forEach { gram ->
                assertFalse(
                    "依据里出现了孩子原话的片段「$gram」，实际：$reason",
                    reason.contains(gram),
                )
            }
        }
    }
}
