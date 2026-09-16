package io.github.rockbenben.kidsai.network

/**
 * 断线重连的退避策略（方案 §77）。
 *
 * ```text
 * 1s → 2s → 4s → 8s → 放弃
 * ```
 *
 * 两个刻意的设计：
 * 1. **不无限重连**。孩子的耐心有限，网络长时间不可用时，
 *    与其一直转圈，不如明确告诉用户「网络连接出现问题」并允许重试（方案 §65）。
 * 2. 退避序列在 [attempts] 用尽后返回 `null`，调用方据此进入
 *    [NetworkState.FAILED]，而不是自己算次数。
 *
 * 纯 Kotlin，不依赖 Android，可直接单元测试。
 */
class ReconnectPolicy(
    private val delaysMs: List<Long> = DEFAULT_DELAYS_MS,
    val maxAttempts: Int = delaysMs.size,
) {

    init {
        require(delaysMs.isNotEmpty()) { "delaysMs must not be empty" }
        require(maxAttempts > 0) { "maxAttempts must be positive" }
    }

    /** 已经用掉的尝试次数。 */
    var attempts: Int = 0
        private set

    /** 是否已经用尽重试机会。 */
    val isExhausted: Boolean get() = attempts >= maxAttempts

    /**
     * 取下一次重连的等待时长，并消耗一次尝试机会。
     *
     * @return `null` 表示重试次数已用尽，应当放弃。
     */
    fun nextDelayMs(): Long? {
        if (isExhausted) return null
        val delay = delaysMs[minOf(attempts, delaysMs.lastIndex)]
        attempts++
        return delay
    }

    /** 连接稳定后调用，把计数清零，让下一次断线重新拥有完整的重试预算。 */
    fun reset() {
        attempts = 0
    }

    companion object {
        /** 方案 §77 指定的序列。 */
        val DEFAULT_DELAYS_MS: List<Long> = listOf(1_000L, 2_000L, 4_000L, 8_000L)
    }
}
