package io.github.rockbenben.kidsai.ui.screen

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.asr.device.DeviceModelState
import io.github.rockbenben.kidsai.data.settings.ApiKeyStore
import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.data.settings.InMemoryApiKeyStore
import io.github.rockbenben.kidsai.data.settings.SettingsRepository
import io.github.rockbenben.kidsai.data.settings.UnavailableApiKeyStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 「这台设备上密钥能不能存下来」从存储传到设置页的**那一段接线**。
 *
 * ## 为什么单独测这一条
 *
 * 这个功能的逻辑已经被另外两组测试守住了：
 * ```text
 * KeyStorageStatusTest   —— 输入组合 → 该说哪句话（分支矩阵）
 * SettingsScreenTest     —— 那句话真的渲染出来了、按钮真的禁用了
 * ```
 * 但两组都**碰不到中间那一行**：
 *
 * ```kotlin
 * val apiKeyStorageAvailable: Boolean = apiKeyStore.available
 * ```
 *
 * 把它写成 `= true`，上面两组测试**全部照过** —— 而真机上
 * 「存不下来」的设备又回到「点了保存什么都没发生」。
 *
 * 这正是这个项目反复出现的那一类 bug：逻辑写对了、界面也接上了，
 * 唯独中间少了一根线，编译器不报警、运行时不报错。
 *
 * ## 两个方向都要测
 *
 * 只测「不可用时是 false」的话，写成 `= false` 也能过 ——
 * 而那会让**所有**设备都显示「这台设备上存不下来」。
 * 所以这里用两个假实现分别走一遍，断言的是**跟随**，不是某个定值。
 *
 * ## 刻意没写的东西
 *
 * 原本还想加一条「它是 `Boolean` 而不是 `StateFlow`」的用例，
 * 但那条断言的是**类型**，而类型是编译期的事 —— 运行时它什么都不检查，
 * 属于空断言。这个决定放在 `SettingsViewModel` 的 KDoc 里说明，
 * 不假装它被测试守着。
 */
@RunWith(AndroidJUnit4::class)
class SettingsViewModelTest {

    /** 只需要 `settings` 这一个流，其余是空实现 —— 这一组不测读写。 */
    private class FakeSettingsRepository(
        initial: AppSettings = AppSettings(),
    ) : SettingsRepository {

        private val state = MutableStateFlow(initial)

        override val settings: Flow<AppSettings> = state

        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            state.value = transform(state.value)
        }

        override suspend fun reset() {
            state.value = AppSettings()
        }
    }

    private fun viewModelWith(
        store: ApiKeyStore,
        settings: AppSettings = AppSettings(),
    ): SettingsViewModel = SettingsViewModel(
        repository = FakeSettingsRepository(settings),
        apiKeyStore = store,
        deviceModelState = MutableStateFlow(DeviceModelState.READY),
    )

    @Test
    fun `存储可用时，设置页拿到的是「可用」`() {
        val viewModel = viewModelWith(InMemoryApiKeyStore())

        assertTrue(
            "存储可用时必须如实传成 true —— 写成恒 false 的话，" +
                "所有设备都会看到「这台设备上存不下来」",
            viewModel.apiKeyStorageAvailable,
        )
    }

    @Test
    fun `存储不可用时，设置页拿到的是「不可用」`() {
        val viewModel = viewModelWith(UnavailableApiKeyStore())

        assertFalse(
            "存储不可用时必须如实传成 false —— 写成恒 true 的话，" +
                "那台设备上又会回到「点了保存什么都没发生」",
            viewModel.apiKeyStorageAvailable,
        )
    }

    // -----------------------------------------------------------------------
    // 语音合成那一栏的密钥
    //
    // 这一根线很容易漏：密钥是按**供应商 id** 存的，而语音合成的供应商
    // 可以和对话不同。共用 `currentApiKey` 的话，设置页会在语音那一栏
    // 显示成「还没填」—— 而用户明明填过，于是他会跑去同一个网站再申请一个。
    // -----------------------------------------------------------------------

    @Test
    fun `语音合成那一栏拿的是它自己那家的密钥`() {
        val store = InMemoryApiKeyStore(
            mapOf("deepseek" to "sk-deepseek", "siliconflow" to "sk-siliconflow"),
        )
        // 对话用 DeepSeek（不做语音合成）→ 语音合成落到目录默认的 SiliconFlow。
        val viewModel = viewModelWith(store, AppSettings(llmProviderId = "deepseek"))

        awaitValue { viewModel.currentTtsApiKey.value }

        assertEquals("sk-deepseek", viewModel.currentApiKey.value)
        assertEquals(
            "语音合成是 SiliconFlow，就该拿 SiliconFlow 的密钥",
            "sk-siliconflow",
            viewModel.currentTtsApiKey.value,
        )
    }

    @Test
    fun `语音合成那家没填过密钥时是 null，而不是错拿对话那家的`() {
        val store = InMemoryApiKeyStore(mapOf("deepseek" to "sk-deepseek"))
        val viewModel = viewModelWith(store, AppSettings(llmProviderId = "deepseek"))

        awaitValue { viewModel.currentApiKey.value }

        assertEquals("sk-deepseek", viewModel.currentApiKey.value)
        assertNull(
            "错拿对话那家的密钥会让状态行显示「已填」—— 而实际请求会 401",
            viewModel.currentTtsApiKey.value,
        )
    }

    @Test
    fun `语音合成跟着对话供应商走时，两边是同一个密钥`() {
        val store = InMemoryApiKeyStore(mapOf("siliconflow" to "sk-siliconflow"))
        val viewModel = viewModelWith(store, AppSettings(llmProviderId = "siliconflow"))

        awaitValue { viewModel.currentTtsApiKey.value }

        assertEquals("sk-siliconflow", viewModel.currentApiKey.value)
        assertEquals("sk-siliconflow", viewModel.currentTtsApiKey.value)
    }

    /**
     * 等一个由 `viewModelScope` 写进去的值。
     *
     * 用轮询而不是直接断言：`init` 里的收集跑在 `viewModelScope` 上，
     * 而它落到哪个线程由 Robolectric 的 looper 模式决定 ——
     * 直接断言会在某些机器上偶发失败。
     */
    private fun awaitValue(timeoutMs: Long = 2_000, read: () -> String?) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (read() != null) return
            Thread.sleep(5)
        }
    }
}
