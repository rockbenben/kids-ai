package io.github.rockbenben.kidsai.data.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 用 Android Keystore 加密后的密钥存储。
 *
 * 底层是 [EncryptedSharedPreferences]：密钥本身由 Keystore 里的主密钥保护，
 * 而主密钥**不可导出**（它只存在于 Keystore 里，root 也拿不到明文）。
 * 落盘的是密文，所以直接读文件拿到的是没有意义的内容。
 *
 * ## 加密不可用时会怎样
 *
 * 少数设备上 Keystore 可能不可用（例如系统被改过、或 Keystore 被重置）。
 * 那种情况下 [EncryptedSharedPreferences.create] 会抛异常。
 *
 * 这里的处理是：**退回一个「什么都不存」的实现**，而不是退回明文存储。
 * 理由是安全默认值 —— 退回明文会把「这台设备上的密钥是明文」变成一个
 * 用户完全看不到的事实，而他以为自己填进了一个加密的框。
 *
 * 代价是那台设备上每次启动都要重新填密钥。这是个可见的、可解释的代价，
 * 比静默降级成明文好。
 *
 * ⚠️ 「可见」这一半不是自动成立的：`prefs == null` 时 [put] 直接返回、
 * [get] 永远返回 null，用户看到的现象是**点了「保存」什么都没发生**，
 * 状态行一直停在「还没填」。所以 [available] 必须被设置页读出来，
 * 由界面把原因和出路说清楚 —— 否则上面那句「可见」就是一句空话。
 */
class EncryptedApiKeyStore(context: Context) : ApiKeyStore {

    private val prefs: SharedPreferences? = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        EncryptedSharedPreferences.create(
            context,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (t: Throwable) {
        // 不抛给上层：密钥存不了不该让 App 起不来。
        // 但也不能悄悄退回明文 —— 见类注释。
        Logger.e(TAG, t) { "加密存储不可用，本次运行不会保存任何密钥" }
        null
    }

    override fun get(providerId: String): String? =
        prefs?.getString(keyOf(providerId), null)?.takeIf { it.isNotBlank() }

    override suspend fun put(providerId: String, apiKey: String) = withContext(Dispatchers.IO) {
        val editor = prefs?.edit() ?: return@withContext
        if (apiKey.isBlank()) {
            editor.remove(keyOf(providerId))
        } else {
            editor.putString(keyOf(providerId), apiKey)
        }
        editor.commitAndWait()
    }

    override suspend fun remove(providerId: String) {
        withContext(Dispatchers.IO) {
            prefs?.edit()?.remove(keyOf(providerId))?.commitAndWait()
        }
    }

    override suspend fun clearAll() {
        withContext(Dispatchers.IO) {
            prefs?.edit()?.clear()?.commitAndWait()
        }
    }

    /**
     * 落盘。
     *
     * 用 `commit()` 而不是 `apply()`：**密钥写入必须落盘之后**
     * 才能让用户看到「已保存」。用 `apply()` 的话写是异步的，
     * 进程在写完之前被杀，用户会以为自己填过了 —— 而下次启动会发现密钥没了，
     * 且他没有任何线索知道为什么。
     *
     * lint 的 `ApplySharedPref` / `UseKtx` 建议换成 `apply()` / `edit {}`，
     * 那两条对普通设置是对的，对这里不成立，所以按下并说明理由。
     *
     * 阻塞的代价由调用方承担：接口是 `suspend`，实现在 `Dispatchers.IO` 上跑，
     * 不会阻塞 UI 线程（这也正是把接口做成挂起的原因）。
     */
    @Suppress("ApplySharedPref", "UseKtx")
    private fun SharedPreferences.Editor.commitAndWait() {
        commit()
    }

    /**
     * 加密存储是否可用。设置页据此提示用户「这台设备上密钥存不下来」。
     *
     * **是常量而不是流**：`prefs` 在构造时定下来，之后不会再变 ——
     * 一次运行里它要么一直可用要么一直不可用。做成 `Flow` 会让调用方
     * 以为它可能中途变化，而去等一个永远不会到来的第二次发射。
     *
     * 顺带说明为什么 [put] 失败时不能只记一条日志：那台设备上
     * 「客户端直连供应商」这条路是**彻底用不了**的（密钥连内存都进不去，
     * 所以同一场会话里也读不回来），不是「重启后要重填」那么轻。
     * 用户必须被告知，并且被告知出路（见设置页的提示文案）。
     */
    override val available: Boolean get() = prefs != null

    private fun keyOf(providerId: String) = "api_key_$providerId"

    private companion object {
        const val TAG = "ApiKeyStore"
        const val FILE_NAME = "kidsai_secrets"
    }
}
