package io.github.rockbenben.kidsai.app

import android.app.Application
import io.github.rockbenben.kidsai.BuildConfig
import io.github.rockbenben.kidsai.util.Logger

/**
 * 应用入口。
 *
 * 只做两件事：初始化日志开关、建立 [AppContainer]。
 * 不要在 Application 里做任何耗时操作或网络请求。
 */
class KidsAiApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // 方案 §85：生产版本关闭 debug 日志。
        Logger.debugEnabled = BuildConfig.DEBUG
        container = AppContainer(this)
        Logger.i(TAG) { "KidsAiApplication created (debug=${BuildConfig.DEBUG})" }
    }

    private companion object {
        const val TAG = "KidsAiApp"
    }
}
