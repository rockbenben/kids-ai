package io.github.rockbenben.kidsai.ui.screen

import io.github.rockbenben.kidsai.R
import io.github.rockbenben.kidsai.asr.device.DeviceModelState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 设置页两个状态行的**分支矩阵**测试（纯 JVM，不需要 Robolectric）。
 *
 * ## 为什么单独一组，而不是都塞进界面测试
 *
 * 界面测试能证明「渲染出来的那一句是对的」，但要穷举组合得写十几条用例，
 * 每条还得先 `performScrollTo()`。而这里要守的东西只有一件：
 * **输入组合 → 该说哪句话**。
 *
 * 所以分工是：
 * ```text
 * 这里         —— 全部组合的映射（便宜、能穷举）
 * 界面测试     —— 真的渲染出来了、文案没写错（贵、只测代表值）
 * ```
 *
 * 两边都不做的话，就会出现这个项目反复遇到的情况：函数写对了，
 * 但界面根本没调它 —— 或者调了，而分支顺序写反了。
 *
 * ## 这些断言不是空断言
 *
 * 返回的是资源 id，所以断言 `assertEquals(R.string.x, f(...))` 看起来
 * 有点像「断言常量等于常量」。它守住的是**分支选择**：
 * 把 `when` 里的顺序改一下、或者把某个分支删掉，这里立刻变红。
 * 具体文案由界面测试负责（见 [SettingsScreenTest] 里那几条）。
 */
class KeyStorageStatusTest {

    // -----------------------------------------------------------------------
    // API Key 那一栏
    // -----------------------------------------------------------------------

    @Test
    fun `正常设备上：没填过说「还没填」`() {
        assertEquals(
            R.string.settings_ai_api_key_missing,
            llmApiKeyStatusRes(storageAvailable = true, savedApiKey = null, apiKeyOptional = false),
        )
    }

    @Test
    fun `正常设备上：填过说「已保存」`() {
        assertEquals(
            R.string.settings_ai_api_key_saved,
            llmApiKeyStatusRes(storageAvailable = true, savedApiKey = "sk-x", apiKeyOptional = false),
        )
    }

    @Test
    fun `正常设备上：不需要密钥的那一项说「这一项不需要密钥」`() {
        assertEquals(
            R.string.settings_ai_key_optional,
            llmApiKeyStatusRes(storageAvailable = true, savedApiKey = null, apiKeyOptional = true),
        )
    }

    @Test
    fun `存不下来时说的是存不下来 —— 而不是「还没填」`() {
        // 这一条是整组里最重要的。
        //
        // 「还没填」会让用户去填，而填了也存不下来：他会反复重试，
        // 最后以为 App 坏了。这两句话对用户的含义完全相反。
        assertEquals(
            R.string.settings_ai_key_storage_unavailable,
            llmApiKeyStatusRes(storageAvailable = false, savedApiKey = null, apiKeyOptional = false),
        )
    }

    @Test
    fun `存不下来时，连「这一项不需要密钥」也让位给它`() {
        // 分支顺序的回归保护：把 !storageAvailable 挪到最后，
        // 这一条和上一条会一起变红。
        //
        // 「这一项不需要密钥」在存不下来时也是**误导**：本地推理那一条确实
        // 不需要密钥，但用户看到它之后会去别家供应商试 —— 而那里同样存不下来。
        assertEquals(
            R.string.settings_ai_key_storage_unavailable,
            llmApiKeyStatusRes(storageAvailable = false, savedApiKey = null, apiKeyOptional = true),
        )
    }

    @Test
    fun `存不下来时不会显示「已保存」—— 不可能同时成立`() {
        // 不可用时 get() 永远返回 null，所以这个组合在真实运行里不会出现。
        // 写下来是为了把「两个条件互斥」这件事钉在代码里：
        // 将来若有人让 available 变成可变、或者给 get() 加了缓存，
        // 这条会立刻变红，逼他重新想一遍。
        assertEquals(
            R.string.settings_ai_key_storage_unavailable,
            llmApiKeyStatusRes(storageAvailable = false, savedApiKey = "sk-x", apiKeyOptional = false),
        )
    }

    // -----------------------------------------------------------------------
    // 语音识别那一栏
    // -----------------------------------------------------------------------

    @Test
    fun `本机识别的三种模型状态各有各的说法`() {
        val expected = mapOf(
            DeviceModelState.PREPARING to R.string.settings_asr_device_installing,
            DeviceModelState.READY to R.string.settings_asr_device_ready,
            DeviceModelState.UNAVAILABLE to R.string.settings_asr_device_missing,
        )

        // 用 entries 遍历而不是手写三行：加了第四种状态而忘了接进来时，
        // 这条会因为 map 里取不到而失败 —— 手写三行则不会。
        assertEquals(
            "DeviceModelState 的每一种都必须有对应文案",
            DeviceModelState.entries.toSet(),
            expected.keys,
        )

        DeviceModelState.entries.forEach { state ->
            assertEquals(
                "本机识别 + $state 时文案不对",
                expected.getValue(state),
                asrStatusRes(
                    isOnDevice = true,
                    deviceModelState = state,
                    storageAvailable = true,
                    savedApiKey = false,
                    apiKeyOptional = false,
                ),
            )
        }
    }

    @Test
    fun `本机识别在「存不下来」的设备上照常显示模型状态`() {
        // 这是那台设备上**唯一仍然可用的**识别路径，所以它的状态行
        // 绝不能被密钥的问题盖掉 —— 否则用户会以为整块都坏了。
        DeviceModelState.entries.forEach { state ->
            val actual = asrStatusRes(
                isOnDevice = true,
                deviceModelState = state,
                storageAvailable = false,
                savedApiKey = false,
                apiKeyOptional = false,
            )
            assertEquals(
                "存不下来不该影响本机识别的状态行（$state）",
                asrStatusRes(
                    isOnDevice = true,
                    deviceModelState = state,
                    storageAvailable = true,
                    savedApiKey = false,
                    apiKeyOptional = false,
                ),
                actual,
            )
        }
    }

    @Test
    fun `云端识别：填过密钥说「密钥已共用」`() {
        assertEquals(
            R.string.settings_asr_same_key,
            asrStatusRes(
                isOnDevice = false,
                deviceModelState = DeviceModelState.READY,
                storageAvailable = true,
                savedApiKey = true,
                apiKeyOptional = false,
            ),
        )
    }

    @Test
    fun `云端识别：没填密钥说「这家还没填密钥」`() {
        assertEquals(
            R.string.settings_asr_need_key,
            asrStatusRes(
                isOnDevice = false,
                deviceModelState = DeviceModelState.READY,
                storageAvailable = true,
                savedApiKey = false,
                apiKeyOptional = false,
            ),
        )
    }

    @Test
    fun `云端识别：不需要密钥的那家说「这一项不需要密钥」`() {
        assertEquals(
            R.string.settings_ai_key_optional,
            asrStatusRes(
                isOnDevice = false,
                deviceModelState = DeviceModelState.READY,
                storageAvailable = true,
                savedApiKey = false,
                apiKeyOptional = true,
            ),
        )
    }

    @Test
    fun `云端识别 + 存不下来：说的是存不下来，而不是「这家还没填密钥」`() {
        assertEquals(
            R.string.settings_ai_key_storage_unavailable,
            asrStatusRes(
                isOnDevice = false,
                deviceModelState = DeviceModelState.READY,
                storageAvailable = false,
                savedApiKey = false,
                apiKeyOptional = false,
            ),
        )
    }

    @Test
    fun `云端识别 + 存不下来：也不会说「这一项不需要密钥」`() {
        assertEquals(
            R.string.settings_ai_key_storage_unavailable,
            asrStatusRes(
                isOnDevice = false,
                deviceModelState = DeviceModelState.READY,
                storageAvailable = false,
                savedApiKey = false,
                apiKeyOptional = true,
            ),
        )
    }
}
