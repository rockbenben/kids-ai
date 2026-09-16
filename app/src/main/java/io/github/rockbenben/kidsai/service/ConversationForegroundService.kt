package io.github.rockbenben.kidsai.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.rockbenben.kidsai.MainActivity
import io.github.rockbenben.kidsai.R
import io.github.rockbenben.kidsai.app.KidsAiApplication
import io.github.rockbenben.kidsai.conversation.ConversationState
import io.github.rockbenben.kidsai.conversation.isActive
import io.github.rockbenben.kidsai.conversation.statusTextRes
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 麦克风前台服务（方案 §46 / §47 / §103）。
 *
 * 存在的唯一理由：让「聊天中」这件事在 App 切到后台后仍然成立。
 * 没有前台服务，Android 会在切后台后切断麦克风访问 —— 而且**不报错**，
 * 只是孩子说话再也没人回应，非常难排查。
 *
 * 四条红线：
 * 1. 只能由前台 UI 显式启动，**绝不做开机自启或后台偷偷监听**（方案 §47）；
 * 2. 启动前必须已经拿到 `RECORD_AUDIO`，Android 14+ 对 microphone 类型前台服务
 *    有硬性前置检查，否则会直接抛 SecurityException；
 * 3. 用户划掉最近任务就停（[onTaskRemoved]）—— 那是「我不想继续了」最明确的表达；
 * 4. Service 销毁时必须释放全部音频资源，不能泄漏 AudioRecord（方案 §103 要求 11）。
 *
 * 生命周期：
 * ```text
 * UI 点开始 → startForegroundService → onStartCommand(ACTION_START)
 *              → startForeground(microphone) → engine.start() → 订阅状态
 * 状态变化  → 通知文案跟着变
 * 对话结束  → 回到 Idle → 自己 stopSelf
 * 点结束/通知停止/划掉任务 → engine.stop() → 释放 AudioRecord
 * ```
 */
class ConversationForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var stateJob: Job? = null

    private val container get() = (application as KidsAiApplication).container

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_START -> handleStart()
            ACTION_STOP -> handleStop()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stateJob?.cancel()
        stateJob = null
        // 先取消订阅，再停引擎，避免 Idle 状态触发再次 stopSelf。
        //
        // 注意 stop() 内部是在**引擎自己的 scope**（app 级）上启动协程的，
        // 所以下面取消 Service 的 scope 不会打断它 —— 释放一定跑得完。
        container.conversationEngine.stop()
        stopForegroundCompat()
        scope.cancel()
        Logger.i(TAG) { "service destroyed, audio resources released" }
        super.onDestroy()
    }

    /**
     * 用户把任务从「最近任务」里划掉。
     *
     * 方案 §47 的红线是**不允许后台偷偷监听**。划掉任务就是「我不想继续了」的
     * 最明确表达，所以这里直接停掉，而不是让麦克风在后台继续开着。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Logger.i(TAG) { "task removed, stopping conversation" }
        container.conversationEngine.stop()
        stopForegroundCompat()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    // -----------------------------------------------------------------------
    // 内部实现
    // -----------------------------------------------------------------------

    /**
     * 权限已由 [hasRecordPermission] 检查，不满足时直接拒绝启动。
     * lint 无法跨方法追踪，因此显式抑制 MissingPermission。
     */
    @SuppressLint("MissingPermission")
    private fun handleStart() {
        if (!hasRecordPermission()) {
            // 方案 §47：没有权限就不启动，不要偷偷试。
            Logger.w(TAG) { "RECORD_AUDIO not granted, refusing to start foreground service" }
            stopSelf()
            return
        }

        val notification = buildNotification(getString(R.string.state_starting))
        try {
            // FOREGROUND_SERVICE_TYPE_MICROPHONE 是 API 30 才有的常量，
            // 而带 type 的 startForeground 重载从 API 29 起可用。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            // Android 14+ 在权限/类型不满足时会抛异常，这里必须兜住，不能让 App 崩。
            Logger.e(TAG, t) { "startForeground failed" }
            stopSelf()
            return
        }

        container.conversationEngine.start()
        observeState()
    }

    private fun handleStop() {
        container.conversationEngine.stop()
        stopForegroundCompat()
        stopSelf()
    }

    /**
     * 订阅引擎状态，把当前状态同步到通知上。
     *
     * 顺带处理一个生命周期问题：对话自然结束后（回到 Idle）服务要自己收掉，
     * 否则通知会一直挂在那里，看起来像还在监听 —— 那是最不该出现的误会。
     */
    private fun observeState() {
        if (stateJob?.isActive == true) return

        stateJob = scope.launch {
            var sawActive = false
            container.conversationEngine.observeState().collect { state ->
                if (state.isActive) sawActive = true

                notify(buildNotification(getString(state.statusTextRes())))

                if (sawActive && state is ConversationState.Idle) {
                    Logger.i(TAG) { "conversation ended, stopping foreground service" }
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }
    }

    private fun hasRecordPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ConversationForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.notification_action_stop), stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    @SuppressLint("MissingPermission") // 已在上方用 areNotificationsEnabled() 做过守卫
    private fun notify(notification: Notification) {
        val manager = NotificationManagerCompat.from(this)
        if (!manager.areNotificationsEnabled()) {
            Logger.d(TAG) { "notifications disabled, skipping update" }
            return
        }
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (t: Throwable) {
            Logger.w(TAG, t) { "notify failed" }
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "ConversationService"
        private const val CHANNEL_ID = "kids_ai_conversation"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "io.github.rockbenben.kidsai.action.START"
        const val ACTION_STOP = "io.github.rockbenben.kidsai.action.STOP"

        fun startIntent(context: Context): Intent =
            Intent(context, ConversationForegroundService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, ConversationForegroundService::class.java).setAction(ACTION_STOP)

        /** 不带 action 的意图，用于 [Context.stopService]。 */
        fun serviceIntent(context: Context): Intent =
            Intent(context, ConversationForegroundService::class.java)
    }
}
