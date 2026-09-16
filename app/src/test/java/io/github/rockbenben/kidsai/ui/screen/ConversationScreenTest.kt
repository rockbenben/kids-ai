package io.github.rockbenben.kidsai.ui.screen

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.ai.ChatMessage
import io.github.rockbenben.kidsai.ai.Role
import io.github.rockbenben.kidsai.conversation.ConversationDebugState
import io.github.rockbenben.kidsai.conversation.ConversationState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 对话页的**界面**测试（Robolectric，跑在 JVM 上）。
 *
 * 守两件事，都是「用户遇到问题时的唯一线索来源」：
 *
 * 1. **降级横幅** —— 「我说话它不理我」时，界面上有没有一句话告诉他为什么。
 *    没有的话，用户只能得出「App 坏了」这个错误结论。
 * 2. **对话记录** —— 孩子说完一句，屏幕上有没有出现他说的字。
 *    没有的话，他会以为「我说的话没被听到」。
 *
 * 这两块都曾经**不存在**：`ConversationDebugState.degradations` 有字段、
 * `ChatMessage` 有类型、引擎也会填，但界面上一片空白。
 */
@RunWith(AndroidJUnit4::class)
class ConversationScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(
        state: ConversationState = ConversationState.Listening,
        transcript: List<ChatMessage> = emptyList(),
        /** 横幅吃的那一条（窄流）。**和 [debugState] 分开传** —— 见界面里的说明。 */
        degradations: List<String> = emptyList(),
        debugState: ConversationDebugState = ConversationDebugState(),
        showDebugPanel: Boolean = false,
    ) {
        compose.setContent {
            ConversationScreen(
                state = state,
                transcript = transcript,
                degradations = degradations,
                debugState = debugState,
                showDebugPanel = showDebugPanel,
                onStopChat = {},
                onInterrupt = {},
            )
        }
    }

    // -----------------------------------------------------------------------
    // 降级横幅
    // -----------------------------------------------------------------------

    @Test
    fun `没有降级时不显示横幅`() {
        // 一切正常时不该无中生有地吓唬用户。
        render(degradations = emptyList())

        compose.onNodeWithText("当前有功能没在正常工作").assertDoesNotExist()
    }

    @Test
    fun `未配置后端时会显示横幅，并且写明原因`() {
        val reason = "未配置服务器地址 —— 语音识别、AI 回复、云端语音全都不可用。" +
            "请到「设置」里填写自建 Backend 的地址"

        render(degradations = listOf(reason))

        compose.onNodeWithText("当前有功能没在正常工作").assertIsDisplayed()
        // 文案必须一路显示到界面上，而不是只躺在调试面板里。
        // 用户不会去翻调试面板 —— 他只会看到「AI 不理我」。
        compose.onNodeWithText("· $reason").assertIsDisplayed()
    }

    @Test
    fun `多条降级会全部显示出来`() {
        render(
            degradations = listOf(
                "VAD 降级为能量型：Silero 模型加载失败",
                "TTS 设置为「只用云端」，但当前没有可用的云端语音 —— AI 会不出声",
            ),
        )

        compose.onNodeWithText("· VAD 降级为能量型：Silero 模型加载失败").assertIsDisplayed()
        compose.onNodeWithText("· TTS 设置为「只用云端」，但当前没有可用的云端语音 —— AI 会不出声")
            .assertIsDisplayed()
    }

    @Test
    fun `降级横幅不依赖调试面板开关`() {
        // 调试面板默认是关的（正式版应该关）。降级提示必须在关掉它的时候也看得见，
        // 否则「为什么没反应」这个信息只在开发机上存在。
        render(
            degradations = listOf("未配置服务器地址"),
            showDebugPanel = false,
        )

        compose.onNodeWithText("当前有功能没在正常工作").assertIsDisplayed()
    }

    @Test
    fun `横幅读的是窄参数，不是整个调试状态`() {
        // ## 这条守的是什么
        //
        // 横幅以前吃的是 `debugState.degradations`，而 `debugState` **每 32ms
        // 就变一次**（音频帧遥测）。它带 `List`、Compose 判它不稳定 →
        // 拿它当参数的界面不可跳过 → 整个对话页每帧重组 →
        // **音频消费端跟不上，开始丢块**（真机反馈「有很多音频片段被丢失了」）。
        //
        // 所以横幅改成吃一条窄流（`degradations`）。这里把两个来源
        // **故意给相反的值**：窄参数有、调试状态里没有。
        //
        // 谁要是把横幅改回读 `debugState.degradations`，这条立刻变红。
        render(
            degradations = listOf("窄参数里的原因"),
            debugState = ConversationDebugState(degradations = emptyList()),
            showDebugPanel = false,
        )

        compose.onNodeWithText("· 窄参数里的原因").assertIsDisplayed()
    }

    // -----------------------------------------------------------------------
    // 对话记录
    // -----------------------------------------------------------------------

    @Test
    fun `还没有对话时给出空状态提示`() {
        render(transcript = emptyList())

        compose.onNodeWithText("我们聊了什么").assertIsDisplayed()
    }

    @Test
    fun `孩子说的话会显示在记录里`() {
        // 「没看到对话文本」是用户报过的现象之一。
        // 这条测试保证：只要引擎往 transcript 里放了东西，屏幕上就会出现。
        render(
            transcript = listOf(
                ChatMessage(role = Role.CHILD, text = "爸爸今天给我买了一个奥特曼", timestamp = 0),
            ),
        )

        compose.onNodeWithText("小朋友").assertIsDisplayed()
        compose.onNodeWithText("爸爸今天给我买了一个奥特曼").assertIsDisplayed()
    }

    @Test
    fun `AI 的回复也会显示在记录里，而且能分清谁说的`() {
        render(
            transcript = listOf(
                ChatMessage(role = Role.CHILD, text = "爸爸今天给我买了一个奥特曼", timestamp = 0),
                ChatMessage(role = Role.AI, text = "那他们说了什么呢？", timestamp = 1),
            ),
        )

        compose.onNodeWithText("小朋友").assertIsDisplayed()
        compose.onNodeWithText("AI").assertIsDisplayed()
        compose.onNodeWithText("那他们说了什么呢？").assertIsDisplayed()
    }

    // -----------------------------------------------------------------------
    // 状态
    // -----------------------------------------------------------------------

    @Test
    fun `错误状态会把原因显示出来`() {
        render(state = ConversationState.Error(message = "麦克风被别的应用占用了"))

        compose.onNodeWithText("麦克风被别的应用占用了").assertIsDisplayed()
    }
}
