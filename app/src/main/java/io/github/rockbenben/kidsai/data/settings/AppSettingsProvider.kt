package io.github.rockbenben.kidsai.data.settings

import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * 提供**当前**的用户设置（方案 §70 / §71）。
 *
 * 为什么需要它：设置存在 DataStore 里是一个 Flow，而引擎与各子系统都是
 * 一次性构造的。如果不给它们一个「随时读当前值」的入口，用户改了设置
 * 就永远不会生效 —— 而且**不会有任何报错**，表现只是
 * 「设置页看起来能用，其实改了没用」。
 *
 * 这是一个很容易出现的「假完成」：设置页写好了、DataStore 存对了、
 * 单元测试也过了，唯独最后一公里没接上。
 */
fun interface AppSettingsProvider {

    /** 当前设置。必须是**非挂起**的 —— 各子系统会在状态机路径上读它。 */
    fun current(): AppSettings
}

/** 没有设置来源时的实现：永远返回默认值。 */
object DefaultAppSettingsProvider : AppSettingsProvider {
    private val defaults = AppSettings()
    override fun current(): AppSettings = defaults
}

/**
 * 从 DataStore 读取并缓存当前设置。
 *
 * 缓存是必要的：`current()` 不能是挂起函数（它会在 TurnDetector 这类
 * 状态机路径上被调用）。所以这里订阅一次 Flow，把最新值存进一个
 * `@Volatile` 字段。
 *
 * 代价是启动瞬间会短暂返回默认值（Flow 第一次发射之前）。
 * 这个窗口只有几十毫秒，而且此时用户还没开始说话，可以接受 ——
 * 相比「为了拿到准确值而阻塞主线程」，这个取舍是划算的。
 */
class DataStoreAppSettingsProvider(
    private val repository: SettingsRepository,
    scope: CoroutineScope,
) : AppSettingsProvider {

    @Volatile
    private var cached: AppSettings = AppSettings()

    init {
        scope.launch {
            repository.settings
                .catch { t ->
                    // 设置读不出来不该影响对话，用默认值继续（方案 §84）
                    Logger.w(TAG, t) { "读取设置失败，将使用默认值" }
                }
                .collect { cached = it }
        }
    }

    override fun current(): AppSettings = cached

    private companion object {
        const val TAG = "SettingsProvider"
    }
}
