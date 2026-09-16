package io.github.rockbenben.kidsai.ai.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 供应商目录的完整性。
 *
 * 这份目录是**数据**，不是逻辑 —— 数据出错不会有任何编译错误，
 * 只会让用户在设置页里选到一个填不出可用配置的供应商
 * （比如「endpoint 是空的，但也没让用户填」）。
 *
 * 所以这里把「每条数据必须满足的形状」钉住。
 */
class LlmProviderCatalogTest {

    @Test
    fun `供应商 id 不重复`() {
        val ids = LlmProviderCatalog.all.map { it.id }
        assertEquals("id 重复会让 byId 选到不确定的那一个", ids.size, ids.toSet().size)
    }

    @Test
    fun `每个供应商的 label 与默认模型都非空`() {
        for (spec in LlmProviderCatalog.all) {
            assertTrue("${spec.id} 的 label 是空的，用户会看到一个没名字的选项", spec.label.isNotBlank())
            assertTrue("${spec.id} 没有默认模型，用户选完它不知道能用什么", spec.defaultModel.isNotBlank())
        }
    }

    @Test
    fun `只有自建或本地那一条允许没有默认地址`() {
        // 这条替换了原来那个用 `requiresEndpoint` 写的版本 —— 那一个是**空断言**：
        // 它写的是「如果 !requiresEndpoint 就断言 endpoint != null」，
        // 而 `requiresEndpoint` 与 `endpoint == null` 是同一个事实的两份表述，
        // 所以那个条件等价于「如果 endpoint != null 就断言 endpoint != null」——
        // 恒真，永远不会失败。
        //
        // 真正值得钉的不变量是**哪些**供应商允许没有默认地址：
        // 只有自建 / 本地推理那一条（它的地址因机器而异）。
        // 其他任何一条没有地址，都是「用户被要求填一个本该系统提供的东西」——
        // 而他没有理由知道 DeepSeek 的接口地址。
        val withoutEndpoint = LlmProviderCatalog.all
            .filter { it.endpoint == null }
            .map { it.id }
            .toSet()

        assertEquals(
            "只有自建 / 本地那一条可以没有默认地址，实际是 $withoutEndpoint",
            setOf("custom"),
            withoutEndpoint,
        )
    }

    @Test
    fun `自带地址的供应商，地址必须是个像样的地址`() {
        for (spec in LlmProviderCatalog.all) {
            val endpoint = spec.endpoint ?: continue
            assertTrue("${spec.id} 的 endpoint 是空的", endpoint.isNotBlank())
            assertTrue(
                "${spec.id} 的 endpoint 不是 http(s) 地址：$endpoint",
                endpoint.startsWith("https://") || endpoint.startsWith("http://"),
            )
        }
    }

    @Test
    fun `要密钥的供应商都给出去哪儿申请`() {
        // 不给入口的话，用户拿着「请填写 API Key」不知道去哪儿拿。
        for (spec in LlmProviderCatalog.all) {
            if (!spec.apiKeyOptional) {
                assertTrue(
                    "${spec.id} 需要密钥却没给 apiKeyUrl，用户不知道该去哪儿申请",
                    spec.apiKeyUrl.isNotBlank(),
                )
            }
        }
    }

    @Test
    fun `模型选项的 label 与 value 都非空`() {
        for (spec in LlmProviderCatalog.all) {
            for (model in spec.models) {
                assertTrue("${spec.id} 有 label 为空的模型选项", model.label.isNotBlank())
                assertTrue("${spec.id} 有 value 为空的模型选项", model.value.isNotBlank())
            }
        }
    }

    @Test
    fun `默认模型在可选列表里 —— 否则下拉框会显示空白`() {
        for (spec in LlmProviderCatalog.all) {
            if (spec.models.isEmpty()) continue
            assertTrue(
                "${spec.id} 的默认模型 ${spec.defaultModel} 不在 models 列表里",
                spec.models.any { it.value == spec.defaultModel },
            )
        }
    }

    @Test
    fun `本地推理那一条不需要密钥、但没有默认地址`() {
        val custom = LlmProviderCatalog.byId("custom")

        assertTrue("本地推理不该强制要密钥", custom.apiKeyOptional)
        assertNull("本地推理的地址因机器而异，不该由我们编一个", custom.endpoint)

        // 断言**用户会看到什么**，而不是断言一个字段的值：
        // 没填地址时必须给出可照做的提示，否则用户只能看到「不可用」。
        val problem = AiProviderSelection(providerId = "custom").problem(apiKey = null)
        assertNotNull("没填地址时应当报出来", problem)
        assertTrue(
            "提示里应当说清是「缺接口地址」，实际是：$problem",
            problem!!.contains("接口地址"),
        )
    }

    @Test
    fun `未知 id 会退到默认供应商，而不是抛异常`() {
        // 用户从旧版本升上来时，设置里可能存着一个已经删掉的 id。
        // 那时候抛异常会让 App 直接起不来。
        assertEquals(LlmProviderCatalog.default.id, LlmProviderCatalog.byId("这个供应商不存在").id)
        assertEquals(LlmProviderCatalog.default.id, LlmProviderCatalog.byId(null).id)
        assertEquals(LlmProviderCatalog.default.id, LlmProviderCatalog.byId("").id)
    }

    @Test
    fun `按 id 能取到对应的供应商`() {
        assertEquals("DeepSeek", LlmProviderCatalog.byId("deepseek").label)
        assertEquals("OpenAI", LlmProviderCatalog.byId("openai").label)
    }

    @Test
    fun `目录里没有硬编码的密钥`() {
        // 这条断言是**红线守卫**：方案 §45 要求密钥不能被打进 APK。
        // 将来有人为了「方便测试」把一个 sk- 开头的字符串写进来，这里会拦下。
        for (spec in LlmProviderCatalog.all) {
            val fields = listOf(spec.id, spec.label, spec.endpoint.orEmpty(), spec.defaultModel, spec.apiKeyUrl, spec.docs)
            for (field in fields) {
                assertFalse(
                    "供应商数据里出现了疑似密钥的内容：${spec.id}",
                    SECRET_LIKE.containsMatchIn(field),
                )
            }
        }
    }

    @Test
    fun `覆盖了国内与国外的主流选择`() {
        // 不是凑数：用户在国内时需要能选到不需要梯子的服务，
        // 这是「自己填密钥」这个方案能不能落地的前提。
        val ids = LlmProviderCatalog.all.map { it.id }.toSet()
        for (expected in listOf("deepseek", "qwen", "zhipu", "moonshot", "siliconflow")) {
            assertTrue("缺少国内可直连的供应商：$expected", expected in ids)
        }
        for (expected in listOf("openai", "openrouter", "groq")) {
            assertTrue("缺少国际供应商：$expected", expected in ids)
        }
    }

    private companion object {
        /**
         * 疑似密钥的形态。
         *
         * ⚠️ **不能**简单写 `field.contains("sk-")` —— 那会误报：
         * `vosk-model-small-cn-0.22` 里就含 `sk-`（vo**sk-**model）。
         * 这个项目里已经有 44MB 的 Vosk 模型名走这条断言。
         *
         * 判据是「`sk-` 出现在一个词的**开头**，而且后面跟着一长串
         * 密钥字符」—— 真实的密钥是 `sk-proj-xxxxx` / `sk-xxxxx` 这种。
         */
        val SECRET_LIKE = Regex("""(^|[^A-Za-z])sk-[A-Za-z0-9_-]{16,}""")
    }
}
