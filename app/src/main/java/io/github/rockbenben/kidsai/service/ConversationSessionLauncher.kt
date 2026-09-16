package io.github.rockbenben.kidsai.service

import android.content.Context
import androidx.core.content.ContextCompat
import io.github.rockbenben.kidsai.util.Logger

/**
 * 会话的启停入口（方案 §103 要求 3 / 10）。
 *
 * 为什么要有这一层：UI **不应该**直接调用 `ConversationEngine.start()`。
 *
 * 直接调引擎看起来更简单，但会绕过前台服务，于是：
 * ```text
 * 用户切到后台 → 没有前台服务 → 系统切断麦克风访问 → 聊天静默失效
 * ```
 * 而且这个失败**不会报错**，只是孩子说话再也没人回应 —— 很难排查。
 *
 * 所以规则是：
 * ```text
 * UI  →  ConversationSessionLauncher  →  ConversationForegroundService  →  ConversationEngine
 * ```
 * UI 只依赖本接口，不碰 Service，也不碰引擎的生命周期。
 */
interface ConversationSessionLauncher {

    /** 用户点了「开始聊天」。 */
    fun start()

    /** 用户点了「结束聊天」，或从通知里停止。 */
    fun stop()
}

/**
 * 通过 [ConversationForegroundService] 启停会话。
 */
class ServiceConversationSessionLauncher(
    context: Context,
) : ConversationSessionLauncher {

    private val appContext = context.applicationContext

    override fun start() {
        try {
            // Android 8+ 必须用 startForegroundService，否则服务起来后
            // 5 秒内没调 startForeground 就会被系统干掉。
            ContextCompat.startForegroundService(
                appContext,
                ConversationForegroundService.startIntent(appContext),
            )
        } catch (t: Throwable) {
            // Android 12+ 在「应用处于后台」时启动前台服务会抛
            // ForegroundServiceStartNotAllowedException。
            // 正常路径是用户在前台点按钮，不该走到这里；
            // 但一旦发生，绝不能让它把 App 崩掉（方案 §84）。
            Logger.e(TAG, t) { "启动前台服务失败，聊天未开始" }
        }
    }

    override fun stop() {
        try {
            // stopService 不受后台启动限制，任何时机调用都安全。
            // 它会触发 Service.onDestroy()，那里会停掉引擎并释放音频资源（方案 §103.11）。
            appContext.stopService(ConversationForegroundService.serviceIntent(appContext))
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "停止前台服务失败" }
        }
    }

    private companion object {
        const val TAG = "SessionLauncher"
    }
}
