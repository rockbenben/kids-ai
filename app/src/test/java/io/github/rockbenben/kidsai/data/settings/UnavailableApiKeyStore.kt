package io.github.rockbenben.kidsai.data.settings

/**
 * 「加密存储不可用」时的行为，逐条对着 [EncryptedApiKeyStore] 的失败路径写。
 *
 * ## 为什么需要它
 *
 * [InMemoryApiKeyStore] 的 `available` 恒为 true，用它测「不可用」那条分支
 * 只会得到一条**恒真的断言** —— 什么都没守住。
 *
 * 而真实的 [EncryptedApiKeyStore] 走不走失败路径取决于设备上的 Keystore，
 * JVM 单测里既构造不出来也控制不了（Robolectric 下
 * `MasterKey.Builder` 是否抛异常不是我们能定的）。
 *
 * ## 它必须和真实实现的行为**逐条对齐**
 *
 * ```text
 * available          → false
 * get                → 永远 null（不是「读失败」，是「没地方读」）
 * put / remove / clearAll → 静默不做事
 * ```
 *
 * ⚠️ 尤其是最后一条：真实实现里 `put` 是 `prefs?.edit() ?: return` ——
 * **不抛异常**。如果这个替身抛异常，测试就会以为调用方需要 try/catch，
 * 而真实路径根本不会走到那里。
 *
 * 这就是「不可用」这件事真正危险的地方：它不是一次报错，
 * 而是一连串成功的空操作。所以界面必须主动把状态说出来。
 */
class UnavailableApiKeyStore : ApiKeyStore {

    override val available: Boolean = false

    /** 记录调用过 [put]，好让测试断言「调用方确实试过保存」。 */
    val putAttempts = mutableListOf<Pair<String, String>>()

    override fun get(providerId: String): String? = null

    override suspend fun put(providerId: String, apiKey: String) {
        putAttempts += providerId to apiKey
    }

    override suspend fun remove(providerId: String) = Unit

    override suspend fun clearAll() = Unit
}
