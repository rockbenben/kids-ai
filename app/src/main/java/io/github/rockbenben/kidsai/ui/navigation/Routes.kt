package io.github.rockbenben.kidsai.ui.navigation

/**
 * 路由表。第一版只有四页（方案 §49 ~ §51）。
 */
object Routes {
    const val HOME = "home"
    const val PERMISSION = "permission"
    const val CONVERSATION = "conversation"
    const val SETTINGS = "settings"
}

/**
 * 点了「开始聊天」之后该去哪个路由。
 *
 * ## 为什么需要这个判断
 *
 * 原来这一行写的是**无条件** `navigate(Routes.PERMISSION)`，然后靠
 * `PermissionScreen` 的 `LaunchedEffect(granted) { if (granted) onGranted() }`
 * 自动往下走。功能上没错 —— 但**已经授权的人每次开始都会先看到一眼权限页**：
 * ```text
 * 🎤
 * 欢迎来到 AI 小伙伴
 * 为了能够听到你说话，需要使用麦克风。
 * [开始设置]
 * ```
 * 然后才跳到对话页。对已经授权的人来说，那一页是**没有意义的**，
 * 而且看起来像「每次都要我设置麦克风」—— 一次没必要的跳转被当成了缺陷。
 *
 * 所以：**有权限就直接去对话页**，权限页只留给真的还没授权的人。
 */
internal fun startChatDestination(permissionGranted: Boolean): String =
    if (permissionGranted) Routes.CONVERSATION else Routes.PERMISSION
