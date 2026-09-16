package io.github.rockbenben.kidsai.asr.device

/**
 * 端侧识别模型的状态。
 *
 * ## 为什么需要一个显式状态，而不是一个 Boolean
 *
 * 模型是**异步**装的：44MB 的 zip 要解压几秒。于是「本机识别可用吗」这个问题
 * 有三个答案，而不是两个：
 *
 * ```text
 * PREPARING    正在装 —— 现在还不能用，但马上就能用
 * READY        装好了 —— 现在就能用
 * UNAVAILABLE  装不上 —— 这次运行里都不会好（assets 里没有、解压失败、空间不够）
 * ```
 *
 * 把它们压成一个 `Boolean` 的话，用户会看到「本机识别：不可用」——
 * 而真相是「再等两秒就好了」。那两秒里他可能会去改设置、切到云端，
 * 做一堆本来没必要做的事。
 *
 * 反过来，`PREPARING` 与 `UNAVAILABLE` 也**不能合并**：前者值得等，
 * 后者必须立刻回落到云端并说出来。
 */
enum class DeviceModelState {
    PREPARING,
    READY,
    UNAVAILABLE,
}
