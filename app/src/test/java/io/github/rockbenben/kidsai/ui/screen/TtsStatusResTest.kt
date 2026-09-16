package io.github.rockbenben.kidsai.ui.screen

import io.github.rockbenben.kidsai.R
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「语音合成」状态行的分支矩阵（纯 JVM，不需要 Robolectric）。
 *
 * 与 [KeyStorageStatusTest] 同源的分工：
 * ```text
 * 这里         —— 全部组合的映射（便宜、能穷举）
 * 界面测试     —— 真的渲染出来了、文案没写错（贵、只测代表值）
 * ```
 */
class TtsStatusResTest {

    private fun res(
        storageAvailable: Boolean = true,
        savedApiKey: Boolean = false,
        apiKeyOptional: Boolean = false,
        sameAsLlmProvider: Boolean = true,
    ) = ttsStatusRes(storageAvailable, savedApiKey, apiKeyOptional, sameAsLlmProvider)

    @Test
    fun `填过密钥且和对话同一家时说「密钥已共用」`() {
        // 这句话的收益很具体：不这么说，用户会去同一个网站再申请一个密钥 ——
        // 而他明明已经填过了。
        assertEquals(R.string.settings_asr_same_key, res(savedApiKey = true, sameAsLlmProvider = true))
    }

    @Test
    fun `填过密钥但不是同一家时说「这家已经填过」`() {
        // 说成「共用」就是撒谎：两家的密钥是两个不同的值。
        assertEquals(R.string.settings_tts_key_saved, res(savedApiKey = true, sameAsLlmProvider = false))
    }

    @Test
    fun `没填密钥时给出可执行的下一步`() {
        // 不能只说「还没填」—— 语音合成这一栏没有密钥输入框
        // （密钥按供应商 id 共用），不说清去哪儿填，用户会找不到地方。
        assertEquals(R.string.settings_tts_need_key, res(savedApiKey = false))
    }

    @Test
    fun `不需要密钥的那家说「这一项不需要密钥」`() {
        assertEquals(R.string.settings_ai_key_optional, res(apiKeyOptional = true))
    }

    @Test
    fun `存不下来且这家必须要密钥时，说的是存不下来而不是「还没填」`() {
        // 「还没填」会让用户去填，而填了也存不下来：他会反复重试，
        // 最后以为 App 坏了。这两句话对用户的含义完全相反。
        assertEquals(R.string.settings_ai_key_storage_unavailable, res(storageAvailable = false))
    }

    @Test
    fun `存不下来时不会显示「已保存」—— 不可能同时成立`() {
        // 不可用时 get() 永远返回 null，所以这个组合在真实运行里不会出现。
        // 写下来是为了把「两个条件互斥」钉在代码里。
        assertEquals(
            R.string.settings_ai_key_storage_unavailable,
            res(storageAvailable = false, savedApiKey = true),
        )
    }

    @Test
    fun `不需要密钥的那家在存不下来的设备上照常说「不需要密钥」`() {
        // ⚠️ 这一条是**与 asrStatusRes 刻意不同**的地方（见那里的 KDoc）：
        // 自建的语音合成服务本来就完全不碰密钥，存不下来对它没有任何影响。
        // 无条件报「存不下来」会让用户以为这条路坏了，而它其实是好的。
        assertEquals(
            R.string.settings_ai_key_optional,
            res(storageAvailable = false, apiKeyOptional = true),
        )
    }
}
