package io.github.rockbenben.kidsai.data.settings

/**
 * API 密钥的存储。
 *
 * ## 为什么单独一个抽象
 *
 * 密钥和普通设置的**风险等级不同**：
 * ```text
 * 普通设置（供应商、模型名、语速…）—— 泄漏了无非是别人知道你喜欢用哪个模型
 * API 密钥                        —— 泄漏了别人可以花你的钱
 * ```
 *
 * 所以存储机制也不同。密钥**不进 DataStore**：它落盘是明文 XML，
 * 在已 root 的设备上、或 debug 包的 `run-as` 下都能直接读出来。
 *
 * 这是对「设置一律走 DataStore」这条约定唯一合理的例外，
 * 而且是把两者**分开**而不是混在一起 —— 混在一起的话，
 * 将来有人往那个 store 里加字段时不会意识到自己在写一个加密容器。
 *
 * ## 为什么按供应商分别存
 *
 * 用户在 DeepSeek 和 SiliconFlow 之间来回切换时，不该每次都要重新粘贴密钥。
 * 这也是参考项目 `web-tools-by-ai` 的做法（各家配置独立保存）。
 */
interface ApiKeyStore {

    /**
     * 这个存储**现在到底能不能存东西**。
     *
     * ## 为什么这个属性是必须实现的（而不是给个默认 `true`）
     *
     * 默认 `true` 意味着「没声明就当它能用」—— 而 [EncryptedApiKeyStore]
     * 恰恰在少数设备上是不能用的（Keystore 被改过或重置）。
     * 一个乐观的默认值会让那种设备上的表现变成：
     * ```text
     * 用户填密钥 → 点「保存」→ 什么也没发生 → 状态行仍然是「还没填」
     * ```
     * 他会以为按钮坏了、或者自己粘贴错了，反复重试，没有任何线索。
     *
     * 所以这里**不给默认值**：每个实现都必须自己声明一次。
     * 代价是两行代码，换来的是「不可用」不可能被忘记表达。
     *
     * ## 消费者
     *
     * 设置页用它决定「密钥那一栏是正常状态行，还是『这台设备上存不下来』」。
     * 写这个属性时它的 KDoc 就承诺了这件事，但**当时没有任何地方读它** ——
     * 于是那句承诺是假的（见 README 里「声明了但没接线」那一类）。
     */
    val available: Boolean

    /**
     * 取某个供应商的密钥。没存过返回 null。
     *
     * **同步**：底层读的是已经在内存里的值，不碰磁盘。
     * 而 [LlmRuntimeConfig] 的提供者在协程里被反复调用，做成挂起没有意义。
     */
    fun get(providerId: String): String?

    /**
     * 存某个供应商的密钥。空字符串等同于删除。
     *
     * **挂起**：底层要真的落盘（见实现里的 `commit()`），
     * 而落盘是 I/O —— 同步接口会诱导调用方在 UI 线程上直接调，
     * 那是一次潜在的 ANR。挂起签名把这件事变成编译期就能看见的。
     */
    suspend fun put(providerId: String, apiKey: String)

    /** 删掉某个供应商的密钥。理由同 [put]。 */
    suspend fun remove(providerId: String)

    /** 清空全部。设置页的「删除全部密钥」用。 */
    suspend fun clearAll()
}

/**
 * 测试与「加密不可用」时的兜底实现。
 *
 * ⚠️ **只用于测试**。生产环境用 [EncryptedApiKeyStore] ——
 * 这个实现是明文的，把它接到生产里等于没做加密。
 */
class InMemoryApiKeyStore(
    initial: Map<String, String> = emptyMap(),
) : ApiKeyStore {

    private val keys = java.util.concurrent.ConcurrentHashMap<String, String>(initial)

    /**
     * 恒为 true：这个实现是进程内的一张表，没有「存不下来」这种情况。
     *
     * ⚠️ 正因为它恒为 true，**它不能用来测「不可用」那条分支**。
     * 需要那个分支时要用测试里那个 `available = false` 的假实现，
     * 否则测试会变成「断言一个永远为真的值」—— 那是空断言，什么都没守住。
     */
    override val available: Boolean get() = true

    override fun get(providerId: String): String? = keys[providerId]

    override suspend fun put(providerId: String, apiKey: String) {
        if (apiKey.isBlank()) remove(providerId) else keys[providerId] = apiKey
    }

    override suspend fun remove(providerId: String) {
        keys.remove(providerId)
    }

    override suspend fun clearAll() {
        keys.clear()
    }
}
