package io.github.rockbenben.kidsai.util

/**
 * 时间工具（方案 §87：每轮都要统计 speechStart / asrFinal / llmStart / ttsFirstAudio 等时间点）。
 *
 * 注意区分两种时间：
 * - [monotonicMs] 用于计算延迟，不受用户改系统时间影响；
 * - [wallClockMs] 用于给消息打时间戳。
 */
object Time {

    /**
     * 单调时钟，毫秒。
     *
     * 刻意用 `System.nanoTime()` 而不是 `SystemClock.elapsedRealtime()`：
     * 后者是 Android API，在 JVM 单元测试里会因为 `isReturnDefaultValues = true`
     * **静默返回 0**，于是所有延迟计算都变成 0，而且不会有任何报错——
     * 这类「测试里看起来通过、只有真机上才算得对」的坑非常难发现。
     *
     * `System.nanoTime()` 在 Android 与 JVM 上都是单调的。
     * 代价是它不计入设备深睡眠时间；但本项目只用它测量会话内的延迟，
     * 会话期间不会进入深睡眠，所以没有影响。
     */
    fun monotonicMs(): Long = System.nanoTime() / 1_000_000

    /** 墙上时钟，毫秒。 */
    fun wallClockMs(): Long = System.currentTimeMillis()
}
