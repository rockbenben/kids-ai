package io.github.rockbenben.kidsai.asr

import io.github.rockbenben.kidsai.ai.provider.AsrProviderCatalog
import io.github.rockbenben.kidsai.data.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「设置 → 实际转写参数」的解析与校验。
 *
 * 校验只有一份（设置页与运行期共用）—— 两边各写一份的话，
 * 一定会有一边先过期，然后用户看到「设置页说没问题，但就是不能用」。
 */
class AsrProviderSelectionTest {

    private fun siliconflow(endpoint: String? = null, model: String? = null) =
        AsrProviderSelection("siliconflow", endpoint, model)

    // -----------------------------------------------------------------------
    // 解析
    // -----------------------------------------------------------------------

    @Test
    fun `没覆盖时用目录里的默认值`() {
        val s = siliconflow()

        assertEquals("https://api.siliconflow.cn/v1/audio/transcriptions", s.endpoint)
        assertEquals("FunAudioLLM/SenseVoiceSmall", s.model)
    }

    @Test
    fun `覆盖优先，空白等于没覆盖`() {
        assertEquals(
            "https://my-relay.example/v1/audio/transcriptions",
            siliconflow(endpoint = "https://my-relay.example/v1/audio/transcriptions").endpoint,
        )
        assertEquals(
            "没覆盖时应当退回默认值",
            "https://api.siliconflow.cn/v1/audio/transcriptions",
            siliconflow(endpoint = "   ").endpoint,
        )
        assertEquals("whisper-large-v3", siliconflow(model = "whisper-large-v3").model)
        assertEquals("FunAudioLLM/SenseVoiceSmall", siliconflow(model = "").model)
    }

    @Test
    fun `未知供应商退到默认，不抛异常`() {
        assertEquals(AsrProviderCatalog.default.id, AsrProviderSelection("不存在").spec.id)
    }

    @Test
    fun `从设置里取选择`() {
        val settings = AppSettings(
            asrProviderId = "groq",
            asrEndpoint = "https://my-relay.example/v1/audio/transcriptions",
            asrModel = "whisper-large-v3",
        )

        val s = settings.toAsrProviderSelection()

        assertEquals("groq", s.providerId)
        assertEquals("https://my-relay.example/v1/audio/transcriptions", s.endpoint)
        assertEquals("whisper-large-v3", s.model)
    }

    @Test
    fun `设置里没有 ASR 密钥字段 —— 密钥不该走 DataStore`() {
        // 与 LLM 侧同一条红线守卫。ASR 密钥与 LLM 共用同一个加密存储，
        // 所以 AppSettings 里同样不该出现任何密钥字段。
        val fieldNames = AppSettings::class.java.declaredFields.map { it.name.lowercase() }

        assertFalse(
            "AppSettings 里出现了疑似密钥的字段：$fieldNames",
            fieldNames.any { it.contains("apikey") || it.contains("api_key") || it.contains("secret") },
        )
    }

    @Test
    fun `供应商 id 与 LLM 目录重合 —— 那样密钥才能共用`() {
        // 这是「不用重复填密钥」这条 UX 的前提。改了 id 就会悄悄失效，
        // 而用户看到的现象是「我明明填过了，这里还说没填」。
        val asrIds = AsrProviderCatalog.all.map { it.id }.toSet()
        for (shared in listOf("siliconflow", "groq", "openai", "custom")) {
            assertTrue("$shared 应当与 LLM 目录的 id 一致", shared in asrIds)
        }
    }

    // -----------------------------------------------------------------------
    // 校验
    // -----------------------------------------------------------------------

    @Test
    fun `配齐了就通过`() {
        assertNull(siliconflow().problem("sk-1234567890abcdef"))
        assertTrue(siliconflow().usable("sk-1234567890abcdef"))
    }

    @Test
    fun `没填密钥时说明去哪儿申请`() {
        val problem = siliconflow().problem("")

        assertNotNull(problem)
        assertTrue("要说清缺什么：$problem", problem!!.contains("API Key"))
        assertTrue("要给出去哪儿申请：$problem", problem.contains("siliconflow.cn"))
    }

    @Test
    fun `本地 Whisper 没密钥也算通过`() {
        val s = AsrProviderSelection("custom", "http://localhost:8000/v1/audio/transcriptions")

        assertNull(s.problem(""))
    }

    @Test
    fun `自建没填地址时提示要填`() {
        val problem = AsrProviderSelection("custom").problem("")

        assertNotNull(problem)
        assertTrue("要说清缺地址：$problem", problem!!.contains("地址"))
    }

    @Test
    fun `云端用 http 会被拦下 —— 密钥会明文上网`() {
        val problem = siliconflow(endpoint = "http://api.siliconflow.cn/v1/audio/transcriptions")
            .problem("sk-abc")

        assertNotNull("云端用 http 必须拦下", problem)
        assertTrue("要说清后果：$problem", problem!!.contains("明文"))
    }

    @Test
    fun `本地地址用 http 是允许的`() {
        // 本地 Whisper 默认就是 http://localhost，拦掉的话本地推理没法用。
        for (endpoint in listOf(
            "http://localhost:8000/v1/audio/transcriptions",
            "http://127.0.0.1:8000/v1/audio/transcriptions",
            "http://192.168.1.10:8000/v1/audio/transcriptions",
            "http://10.0.2.2:8000/v1/audio/transcriptions",
        )) {
            assertNull("本地地址应当允许 http：$endpoint", AsrProviderSelection("custom", endpoint).problem(""))
        }
    }

    @Test
    fun `地址少了 scheme 时拦下来`() {
        val problem = siliconflow(endpoint = "api.siliconflow.cn/v1/audio/transcriptions").problem("sk-abc")

        assertNotNull(problem)
        assertTrue("要说明 scheme：$problem", problem!!.contains("https://"))
    }

    @Test
    fun `密钥里有非法字符时复用 LLM 那套判断`() {
        // 两处各写一份校验的话，一定会有一边先过期。
        val problem = siliconflow().problem("sk-带中文的密钥")

        assertNotNull(problem)
        assertTrue("要说清是密钥的问题：$problem", problem!!.contains("密钥"))
    }

    // -----------------------------------------------------------------------
    // runtimeConfig
    // -----------------------------------------------------------------------

    @Test
    fun `runtimeConfig 会把密钥 trim 掉`() {
        val config = siliconflow().runtimeConfig("  sk-abc  ")

        assertEquals("sk-abc", config.apiKey)
        assertTrue(config.usable)
    }

    @Test
    fun `runtimeConfig 用解析后的地址与模型`() {
        val config = siliconflow(model = "whisper-large-v3").runtimeConfig("sk-abc")

        assertEquals("siliconflow", config.providerId)
        assertEquals("https://api.siliconflow.cn/v1/audio/transcriptions", config.endpoint)
        assertEquals("whisper-large-v3", config.model)
    }

    @Test
    fun `缺地址或密钥时 runtimeConfig 不可用`() {
        // ⚠️ 注意：覆盖项留空**不等于**地址为空 —— 那是「不覆盖」，
        // 会退回目录里的默认值（这是刻意的，见 `覆盖优先，空白等于没覆盖`）。
        // 所以只有自建供应商（目录里没有默认地址）才可能真的缺地址。
        assertFalse("自建没填地址时不可用", AsrProviderSelection("custom").runtimeConfig("").usable)
        assertFalse("要密钥的供应商没填密钥时不可用", siliconflow().runtimeConfig("").usable)
    }
}
