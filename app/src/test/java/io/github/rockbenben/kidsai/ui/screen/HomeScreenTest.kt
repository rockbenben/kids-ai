package io.github.rockbenben.kidsai.ui.screen

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.asr.device.DeviceModelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 首页在「模型还没准备好」时该挡住「开始聊天」。
 *
 * ## 为什么值得为几秒钟加一组测试
 *
 * 模型解压（44MB → 66MB）要几秒，而它在 App 启动时就开始了。用户从看到首页
 * 到点「开始」完全可能不到这几秒 —— 那时 `AsrRouting` 判定的是 `NONE`，
 * 整场对话**一个字都不会有**。
 *
 * 而这个时机最糟糕：用户刚装好 App，第一次试，得到的是「没反应」。
 * 真机上已经因为别的原因为这个现象排查过一轮，不能再留一个同症状的入口。
 *
 * ## 两条相反的失败都要防
 *
 * ```text
 * 挡得太松  → 第一次点进去没有识别（就是上面那个）
 * 挡得太死  → 首页变成一个点不动的页面（比前者严重得多）
 * ```
 * 所以「过期之后必须放行」和「UNAVAILABLE 时不能挡」各有专门一条。
 */
@RunWith(AndroidJUnit4::class)
class HomeScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private var started = 0

    private fun render(waitingForModel: Boolean) {
        compose.setContent {
            HomeScreen(
                onStartChat = { started++ },
                onOpenSettings = {},
                waitingForModel = waitingForModel,
            )
        }
    }

    // -----------------------------------------------------------------------
    // 纯决策
    // -----------------------------------------------------------------------

    @Test
    fun `模型准备中且选了本机识别时才挡`() {
        assertTrue(
            shouldWaitForModel(
                onDeviceSelected = true,
                modelState = DeviceModelState.PREPARING,
                waitExpired = false,
            ),
        )
    }

    @Test
    fun `选了云端供应商时不挡 —— 端侧模型跟这条路无关`() {
        assertFalse(
            shouldWaitForModel(
                onDeviceSelected = false,
                modelState = DeviceModelState.PREPARING,
                waitExpired = false,
            ),
        )
    }

    @Test
    fun `模型装不上时不挡 —— 等也没用，进去之后横幅会说清原因`() {
        assertFalse(
            shouldWaitForModel(
                onDeviceSelected = true,
                modelState = DeviceModelState.UNAVAILABLE,
                waitExpired = false,
            ),
        )
    }

    @Test
    fun `等太久了必须放行 —— 首页不能变成一个点不动的页面`() {
        // 万一解压卡住（磁盘满、assets 异常），状态会永远停在 PREPARING。
        // 那种情况下「第一次没有识别」远比「首页点不动」轻。
        assertFalse(
            shouldWaitForModel(
                onDeviceSelected = true,
                modelState = DeviceModelState.PREPARING,
                waitExpired = true,
            ),
        )
    }

    @Test
    fun `模型已就绪时没什么好等的`() {
        assertFalse(
            shouldWaitForModel(
                onDeviceSelected = true,
                modelState = DeviceModelState.READY,
                waitExpired = false,
            ),
        )
    }

    // -----------------------------------------------------------------------
    // 界面
    // -----------------------------------------------------------------------

    @Test
    fun `准备中时按钮不可点，并且说清在等什么`() {
        render(waitingForModel = true)

        compose.onNodeWithTag(HOME_START_TAG).assertIsNotEnabled()
        // 只说「不可点」用户会以为 App 坏了 —— 必须说清在等什么、要多久。
        compose.onNodeWithTag(HOME_PREPARING_TAG).assertIsDisplayed()
        compose.onNodeWithText("正在准备语音模型…", substring = true).assertIsDisplayed()
    }

    @Test
    fun `准备中时点了也不会跳走`() {
        // `enabled = false` 本身就该拦住点击，但这条断言的是**用户可见的后果**：
        // 按钮灰着还能点进去，才是真正的坑。
        render(waitingForModel = true)

        compose.onNodeWithTag(HOME_START_TAG).performClick()

        assertEquals("按钮不可点的时候不该触发开始", 0, started)
    }

    @Test
    fun `可以开始时按钮正常，而且没有多余的提示`() {
        render(waitingForModel = false)

        compose.onNodeWithTag(HOME_START_TAG).assertIsEnabled()
        compose.onNodeWithTag(HOME_PREPARING_TAG).assertDoesNotExist()
    }

    @Test
    fun `可以开始时点一下会真的开始`() {
        render(waitingForModel = false)

        compose.onNodeWithTag(HOME_START_TAG).performClick()

        assertEquals(1, started)
    }
}
