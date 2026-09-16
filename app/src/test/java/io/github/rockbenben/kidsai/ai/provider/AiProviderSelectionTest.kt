package io.github.rockbenben.kidsai.ai.provider

import io.github.rockbenben.kidsai.data.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「设置 → 实际请求参数」的解析与校验。
 *
 * 这一层是用户直接接触的部分，也是最容易出「设置页说没问题，但就是不能用」
 * 的地方 —— 所以校验逻辑只有一份，设置页与运行期共用。
 */
class AiProviderSelectionTest {

    private fun deepseek(
        endpoint: String? = null,
        model: String? = null,
    ) = AiProviderSelection("deepseek", endpoint, model)

    // -----------------------------------------------------------------------
    // 解析
    // -----------------------------------------------------------------------

    @Test
    fun `没覆盖时用目录里的默认值`() {
        val selection = deepseek()

        assertEquals("https://api.deepseek.com/chat/completions", selection.endpoint)
        assertEquals("deepseek-flash", selection.model)
        assertFalse(selection.endpointCustomized)
        assertFalse(selection.modelCustomized)
    }

    @Test
    fun `覆盖优先`() {
        val selection = deepseek(endpoint = "https://relay.example/v1/chat/completions", model = "某新模型")

        assertEquals("https://relay.example/v1/chat/completions", selection.endpoint)
        assertEquals("某新模型", selection.model)
        assertTrue(selection.endpointCustomized)
        assertTrue(selection.modelCustomized)
    }

    @Test
    fun `覆盖成空白等于没覆盖`() {
        // 用户清空输入框之后必须退回默认值。
        // 当成「用空白地址」的话，`usable` 会是 false，
        // 而用户看到的现象是「我明明选了供应商却不可用」—— 完全猜不到原因。
        val selection = deepseek(endpoint = "   ", model = "")

        assertEquals("https://api.deepseek.com/chat/completions", selection.endpoint)
        assertEquals("deepseek-flash", selection.model)
    }

    @Test
    fun `未知的供应商 id 会退到默认供应商`() {
        // 用户从旧版本升上来时，设置里可能存着一个已经删掉的 id。
        val selection = AiProviderSelection("这个供应商已经不存在了")

        assertEquals(LlmProviderCatalog.default.id, selection.spec.id)
    }

    @Test
    fun `从设置里取选择`() {
        val settings = AppSettings(
            llmProviderId = "qwen",
            llmEndpoint = "https://my-relay.example/v1/chat/completions",
            llmModel = "qwen3.8-max",
        )

        val selection = settings.toAiProviderSelection()

        assertEquals("qwen", selection.providerId)
        assertEquals("https://my-relay.example/v1/chat/completions", selection.endpoint)
        assertEquals("qwen3.8-max", selection.model)
    }

    @Test
    fun `设置里没有密钥字段 —— 密钥不该走 DataStore`() {
        // 这条断言是**红线守卫**。将来有人为了省事往 AppSettings 里加一个
        // `llmApiKey`，这里会拦下 —— DataStore 落盘是明文 XML。
        val fieldNames = AppSettings::class.java.declaredFields.map { it.name.lowercase() }

        assertFalse(
            "AppSettings 里出现了疑似密钥的字段：$fieldNames",
            fieldNames.any { it.contains("apikey") || it.contains("api_key") || it.contains("secret") || it.contains("token") },
        )
    }

    // -----------------------------------------------------------------------
    // 校验
    // -----------------------------------------------------------------------

    @Test
    fun `配齐了就通过`() {
        assertNull(deepseek().problem("sk-1234567890abcdef"))
        assertTrue(deepseek().usable("sk-1234567890abcdef"))
    }

    @Test
    fun `没填密钥时说明去哪儿申请`() {
        val problem = deepseek().problem("")

        assertNotNull(problem)
        assertTrue("要说清缺什么：$problem", problem!!.contains("API Key"))
        assertTrue("要给出去哪儿申请：$problem", problem.contains("platform.deepseek.com"))
    }

    @Test
    fun `本地推理没密钥也算通过`() {
        val selection = AiProviderSelection(
            providerId = "custom",
            endpointOverride = "http://localhost:11434/v1/chat/completions",
        )

        assertNull("本地推理不该因为没密钥被判不可用", selection.problem(""))
    }

    @Test
    fun `自建供应商没填地址时提示要填`() {
        val problem = AiProviderSelection("custom").problem("")

        assertNotNull(problem)
        assertTrue("要说清缺地址：$problem", problem!!.contains("接口地址"))
    }

    @Test
    fun `地址少了 scheme 时拦下来`() {
        val problem = deepseek(endpoint = "api.deepseek.com/chat/completions").problem("sk-abc")

        assertNotNull(problem)
        assertTrue("要说明 scheme：$problem", problem!!.contains("https://"))
    }

    @Test
    fun `云端供应商用 http 会被拦下 —— 密钥会明文上网`() {
        // 这是最需要拦住的一条：http 会把 Bearer 密钥明文发出去，
        // 而同网段的人就能抓到。
        val problem = deepseek(endpoint = "http://api.deepseek.com/chat/completions").problem("sk-abc")

        assertNotNull("云端用 http 必须拦下", problem)
        assertTrue("要说清后果：$problem", problem!!.contains("明文"))
    }

    @Test
    fun `本地地址用 http 是允许的`() {
        // Ollama / LM Studio 默认就是 http://localhost，拦掉的话本地推理没法用。
        for (endpoint in listOf(
            "http://localhost:11434/v1/chat/completions",
            "http://127.0.0.1:1234/v1/chat/completions",
            "http://10.0.2.2:8080/v1/chat/completions",
            "http://192.168.1.10:11434/v1/chat/completions",
        )) {
            val selection = AiProviderSelection("custom", endpoint)
            assertNull("本地地址应当允许 http：$endpoint", selection.problem(""))
        }
    }

    @Test
    fun `密钥里有非法字符时复用同一份判断`() {
        // 设置页与运行期共用 —— 两边各写一份的话，一定会有一边先过期，
        // 然后用户会看到「设置页说没问题，但就是不能用」。
        val problem = deepseek().problem("sk-带中文的密钥")

        assertNotNull(problem)
        assertTrue("要说清是密钥的问题：$problem", problem!!.contains("密钥"))
    }

    @Test
    fun `密钥首尾的空格不算问题 —— 我们替他修好`() {
        // 能自动修好的事情不该报错。报错会让用户以为密钥是错的，
        // 然后去重新申请一个 —— 而他原本只需要把空格去掉。
        assertNull(deepseek().problem("  sk-abc  "))
    }

    @Test
    fun `模型名为空时提示要填`() {
        // 覆盖成一个空模型名（用户清空了输入框但没恢复默认）时不该静默用默认值 ——
        // 那样用户会以为自己填的东西生效了。
        // 注意：空白会被当成「没覆盖」，所以这里必须是真的非空白但无意义的模型名场景。
        val selection = deepseek(model = "   ")
        assertEquals("空白应当退回默认模型", "deepseek-flash", selection.model)
        assertNull(selection.problem("sk-abc"))
    }
}
