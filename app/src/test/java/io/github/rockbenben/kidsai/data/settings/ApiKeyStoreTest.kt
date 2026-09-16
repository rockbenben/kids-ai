package io.github.rockbenben.kidsai.data.settings

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 密钥存储的行为契约。
 *
 * 加密实现（[EncryptedApiKeyStore]）依赖 Android Keystore，JVM 单测跑不了；
 * 但**行为**是接口层面的，两个实现必须一致 —— 所以这些用例同时是
 * 加密实现的规格说明。真正的加密实现靠设备验收。
 */
class ApiKeyStoreTest {

    @Test
    fun `存了能取回来`() = runBlocking {
        val store = InMemoryApiKeyStore()

        store.put("deepseek", "sk-abc123")

        assertEquals("sk-abc123", store.get("deepseek"))
    }

    @Test
    fun `没存过返回 null`() = runBlocking {
        assertNull(InMemoryApiKeyStore().get("deepseek"))
    }

    @Test
    fun `按供应商分别存 —— 切换时不用重新粘贴`() = runBlocking {
        val store = InMemoryApiKeyStore()

        store.put("deepseek", "sk-deepseek")
        store.put("siliconflow", "sk-siliconflow")

        assertEquals("sk-deepseek", store.get("deepseek"))
        assertEquals("sk-siliconflow", store.get("siliconflow"))
    }

    @Test
    fun `覆盖同一个供应商会替换而不是叠加`() = runBlocking {
        val store = InMemoryApiKeyStore()

        store.put("deepseek", "sk-old")
        store.put("deepseek", "sk-new")

        assertEquals("sk-new", store.get("deepseek"))
    }

    @Test
    fun `存空串等于删除`() = runBlocking {
        // 用户在设置页把密钥清空 = 不想用了。留一个空串在存储里的话，
        // 下次读到的是一个「存在但为空」的密钥，而那是另一种状态。
        val store = InMemoryApiKeyStore()
        store.put("deepseek", "sk-abc")

        store.put("deepseek", "")

        assertNull(store.get("deepseek"))
    }

    @Test
    fun `删除只影响一个供应商`() = runBlocking {
        val store = InMemoryApiKeyStore()
        store.put("deepseek", "sk-deepseek")
        store.put("qwen", "sk-qwen")

        store.remove("deepseek")

        assertNull(store.get("deepseek"))
        assertEquals("sk-qwen", store.get("qwen"))
    }

    @Test
    fun `清空会删掉全部`() = runBlocking {
        val store = InMemoryApiKeyStore()
        store.put("deepseek", "sk-deepseek")
        store.put("qwen", "sk-qwen")

        store.clearAll()

        assertNull(store.get("deepseek"))
        assertNull(store.get("qwen"))
    }

    @Test
    fun `删除不存在的供应商不会出错`() = runBlocking {
        val store = InMemoryApiKeyStore()

        store.remove("从没存过")
        store.clearAll()
        store.clearAll()

        assertNull(store.get("从没存过"))
    }

    @Test
    fun `密钥里的空白会被原样保存，由使用方决定怎么处理`() = runBlocking {
        // 存储层不做 trim —— 那是使用方的事（见 DirectOpenAiLlmProvider）。
        // 存储层偷偷改用户填的东西，会让「我明明填对了」变成一个无法自证的局面。
        val store = InMemoryApiKeyStore()

        store.put("deepseek", "  sk-abc  ")

        assertEquals("  sk-abc  ", store.get("deepseek"))
    }
}
