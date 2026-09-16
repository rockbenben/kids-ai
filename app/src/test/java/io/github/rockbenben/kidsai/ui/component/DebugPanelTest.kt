package io.github.rockbenben.kidsai.ui.component

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.conversation.ConversationDebugState
import io.github.rockbenben.kidsai.conversation.ConversationState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 调试面板的「一键复制诊断」。
 *
 * ## 为什么要有它
 *
 * 真机上的问题（丢音频、识别不出、AI 被打断）都发生在**别人的手机上**，
 * 排查只能靠对方把现象说清楚。而面板有四十多行，手打不现实 ——
 * 实测对方能给出的往往只有一句「有很多音频片段被丢失了」，
 * 于是每一轮排查都得先猜「是丢块？是 VAD？是识别？是模型没加载？」。
 *
 * ## ⚠️ 这一组里最重要的那条是隐私守卫
 *
 * 面板上显示 partial / final 文本是刻意的（本机、临时、只在眼前），
 * 但**复制出去贴进聊天窗口**是另一回事 —— 它会离开这台设备。
 * 所以报告只给长度、不给内容（方案 §7 / §56）。
 */
@RunWith(AndroidJUnit4::class)
class DebugPanelTest {

    @get:Rule
    val compose = createComposeRule()

    private fun report(debug: ConversationDebugState) = diagnosticsReport(debug, "0.1.0 (1)")

    // -----------------------------------------------------------------------
    // 纯函数：报告内容
    // -----------------------------------------------------------------------

    @Test
    fun `报告带上排查真正要看的那些字段`() {
        val text = report(
            ConversationDebugState(
                state = ConversationState.Listening,
                droppedChunks = 37,
                chunkMs = 20,
                vadFrames = 4567,
                vadProvider = "silero",
                asrProvider = "vosk",
                chatProvider = "direct:deepseek · deepseek-v4-pro",
                degradations = listOf("设备有点跟不上：本次对话已经丢掉 37 块音频"),
            ),
        )

        // 版本：报告离开这台设备之后，只有它能说明「你测的是哪一版」
        assertTrue("要带版本号，实际：$text", text.contains("0.1.0 (1)"))
        // 丢块：这一轮两条真机反馈的第一条就是它
        assertTrue("要带丢块数与换算出的毫秒", text.contains("37 块") && text.contains("740ms"))
        // provider：判断「是哪条路在跑」全靠它
        assertTrue(text.contains("silero"))
        assertTrue(text.contains("vosk"))
        assertTrue("模型名也要在（用户能覆盖它）", text.contains("deepseek-v4-pro"))
        // 降级项：用户看到的那句横幅必须原样带出来
        assertTrue(text.contains("设备有点跟不上"))
        assertTrue("帧数要如实（它曾经会被节流成「刷新次数」）", text.contains("4567"))
    }

    @Test
    fun `诊断报告不含孩子说的原话，只给长度`() {
        // ⚠️ 这一组里最重要的一条。
        //
        // 面板上显示原话是刻意的（方案 §86：本机、临时）；但报告会被**贴出去**。
        // 谁要是为了「方便排查」把原话加回来，这条立刻变红。
        val childSaid = "我今天在幼儿园把午饭全吃完了"
        val aiSaid = "哇，那一定很棒"

        val text = report(
            ConversationDebugState(
                asrFinalText = childSaid,
                asrPartialText = childSaid,
                chatText = aiSaid,
            ),
        )

        assertFalse("孩子的原话不能出现在报告里，实际：$text", text.contains(childSaid))
        assertFalse("AI 说的话同理", text.contains(aiSaid))
        // 但长度要给 —— 否则「识别出几个字」这个关键信息就没了
        assertTrue("要给长度，实际：$text", text.contains("${childSaid.length} 字"))
    }

    @Test
    fun `没有降级项时也明说「无」而不是留空`() {
        // 留空的话，读的人分不清「没有降级」和「这一节忘了填」。
        val text = report(ConversationDebugState(degradations = emptyList()))

        assertTrue(text.contains("-- 降级提示 --"))
        assertTrue("要明说「无」", text.contains("（无）"))
    }

    // -----------------------------------------------------------------------
    // 界面：按钮真的把报告放进剪贴板
    // -----------------------------------------------------------------------

    @Test
    fun `点「复制诊断信息」会把报告放进剪贴板`() {
        val debug = ConversationDebugState(
            state = ConversationState.Listening,
            droppedChunks = 37,
            chunkMs = 20,
        )
        // 面板很长，按钮在最下面 —— 放进可滚动容器才滚得到。
        compose.setContent {
            Column(modifier = androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
                DebugPanel(debug = debug)
            }
        }

        compose.onNodeWithTag(COPY_DIAGNOSTICS_TAG).performScrollTo().performClick()

        val clipboard = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()

        assertTrue(
            "剪贴板里应当是诊断报告，实际：$copied",
            copied.contains("=== AI 小伙伴 · 诊断信息 ==="),
        )
        assertTrue("报告要带上丢块数，实际：$copied", copied.contains("37 块"))
    }
}
