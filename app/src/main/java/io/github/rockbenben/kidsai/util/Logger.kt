package io.github.rockbenben.kidsai.util

import android.util.Log

/**
 * 统一日志入口（方案 §85）。
 *
 * 规则：
 * - 禁止在业务代码里使用 `println()`。
 * - 禁止记录儿童原始音频、完整对话文本；只记录长度、耗时、置信度等指标（方案 §56）。
 */
object Logger {

    private const val DEFAULT_TAG = "KidsAi"

    /**
     * 发布版本可整体关闭 debug 级别日志。
     * 由 Application 在启动时按 BuildConfig.DEBUG 赋值。
     */
    @Volatile
    var debugEnabled: Boolean = true

    fun d(tag: String = DEFAULT_TAG, message: () -> String) {
        if (debugEnabled) Log.d(tag, message())
    }

    fun i(tag: String = DEFAULT_TAG, message: () -> String) {
        Log.i(tag, message())
    }

    fun w(tag: String = DEFAULT_TAG, message: () -> String) {
        Log.w(tag, message())
    }

    fun w(tag: String = DEFAULT_TAG, throwable: Throwable, message: () -> String) {
        Log.w(tag, message(), throwable)
    }

    fun e(tag: String = DEFAULT_TAG, throwable: Throwable? = null, message: () -> String) {
        if (throwable == null) Log.e(tag, message()) else Log.e(tag, message(), throwable)
    }

    /** 只记录文本长度，不记录文本本身（方案 §56）。 */
    fun textLength(tag: String = DEFAULT_TAG, label: String, text: String?) {
        Log.d(tag, "$label length=${text?.length ?: 0}")
    }
}
