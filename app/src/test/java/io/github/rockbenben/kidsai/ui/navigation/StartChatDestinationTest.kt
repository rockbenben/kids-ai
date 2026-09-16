package io.github.rockbenben.kidsai.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「开始聊天」的去向（见 [startChatDestination]）。
 *
 * ## 为什么值得单独测
 *
 * 这条规则的存在理由是**用户体验**，不是功能：原来那一行是**无条件**
 * 跳权限页，再靠权限页自己的 `LaunchedEffect` 自动往下走 —— 功能上没错，
 * 但**已经授权的人每次开始都会先看到一眼权限页**（🎤 + 「为了能够听到你说话，
 * 需要使用麦克风」+ [开始设置]），然后才跳到对话页。
 *
 * 对已经授权的人来说那一页是**没有意义的**，而且看起来像
 * 「每次都要我设置麦克风」—— 一次没必要的跳转被当成了缺陷。
 */
class StartChatDestinationTest {

    @Test
    fun `没授权时先去权限页`() {
        assertEquals(
            Routes.PERMISSION,
            startChatDestination(permissionGranted = false),
        )
    }

    @Test
    fun `已授权时直接去对话页`() {
        // ⚠️ 两个方向都测：只测 false 那一支的话，把判断写成
        // `Routes.PERMISSION` 恒返回也能过 —— 而那正是要修掉的旧行为。
        assertEquals(
            Routes.CONVERSATION,
            startChatDestination(permissionGranted = true),
        )
    }
}
