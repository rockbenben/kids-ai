package io.github.rockbenben.kidsai.asr

import io.github.rockbenben.kidsai.ai.provider.AsrProviderCatalog
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 选路。
 *
 * 这是一个**产品决策**而不是技术细节，所以它必须是纯函数、必须被测试覆盖 ——
 * 埋在 `if` 里的话就只能靠真机验证，而那意味着它实际上不会被验证。
 *
 * 这一组测试守的是两类**相反的**错误：
 * ```text
 * 拦得太松  → 用户选了云端却走本机（设置页变成装饰品）
 * 拦得太紧  → 选的那条只是暂时不可用，却连别的路都不走（本来能用却用不了）
 * ```
 */
class AsrRoutingTest {

    private fun onDevice() = AsrProviderSelection(AsrProviderCatalog.ON_DEVICE_ID)

    /** 一家云端供应商：默认地址与模型都齐，只差密钥。 */
    private fun cloud() = AsrProviderSelection("siliconflow")

    // -----------------------------------------------------------------------
    // 选了本机识别
    // -----------------------------------------------------------------------

    @Test
    fun `选了本机且模型就绪 —— 走本机，哪怕云端也配好了`() {
        assertEquals(
            AsrRoute.ON_DEVICE,
            AsrRouting.decide(
                selection = onDevice(),
                deviceModelReady = true,
                apiKey = "sk-whatever",
                backendConfigured = true,
            ),
        )
    }

    @Test
    fun `选了本机但模型还没就绪 —— 是 NONE，绝不回落到云端`() {
        // 这一条是整组里最重要的。
        //
        // 用户选「本机识别」的意思就是「别把我孩子的音频传出去」。
        // 模型没装好的那几秒如果自动走云端，就是在用户**明确表达过拒绝之后**
        // 把音频传给了第三方 —— 而且不报错、界面上也看不出来。
        //
        // 宁可这几秒识别不了（由降级横幅说明原因），也不能偷偷上传。
        assertEquals(
            AsrRoute.NONE,
            AsrRouting.decide(
                selection = onDevice(),
                deviceModelReady = false,
                apiKey = "sk-whatever",
                backendConfigured = true,
            ),
        )
    }

    @Test
    fun `选了本机时密钥无关紧要 —— 本机那条根本不用密钥`() {
        for (key in listOf(null, "", "   ", "sk-real")) {
            assertEquals(
                "密钥=$key 不该影响本机识别的选路",
                AsrRoute.ON_DEVICE,
                AsrRouting.decide(onDevice(), deviceModelReady = true, apiKey = key, backendConfigured = false),
            )
        }
    }

    // -----------------------------------------------------------------------
    // 选了云端供应商
    // -----------------------------------------------------------------------

    @Test
    fun `选了云端且密钥可用 —— 走云端`() {
        assertEquals(
            AsrRoute.CLOUD,
            AsrRouting.decide(
                selection = cloud(),
                deviceModelReady = false,
                apiKey = "sk-real-key",
                backendConfigured = true,
            ),
        )
    }

    @Test
    fun `选了云端但模型其实已就绪 —— 仍然走云端，因为用户选的是云端`() {
        // 曾经这里是反的：只要本机可用就用本机。结果用户明确选了 SiliconFlow，
        // 界面显示 SiliconFlow，实际跑的是本机 —— 设置页成了装饰品。
        assertEquals(
            AsrRoute.CLOUD,
            AsrRouting.decide(
                selection = cloud(),
                deviceModelReady = true,
                apiKey = "sk-real-key",
                backendConfigured = false,
            ),
        )
    }

    @Test
    fun `选了云端但没填密钥、又配了自建后端 —— 走后端`() {
        assertEquals(
            AsrRoute.BACKEND,
            AsrRouting.decide(
                selection = cloud(),
                deviceModelReady = false,
                apiKey = null,
                backendConfigured = true,
            ),
        )
    }

    @Test
    fun `选了云端、没填密钥、也没配后端 —— NONE，界面上说明缺密钥`() {
        assertEquals(
            AsrRoute.NONE,
            AsrRouting.decide(
                selection = cloud(),
                deviceModelReady = false,
                apiKey = null,
                backendConfigured = false,
            ),
        )
    }

    @Test
    fun `密钥里的非法字符也算不可用 —— 否则请求头会被 OkHttp 直接拒掉`() {
        // 真实踩过：密钥里混进中文时 OkHttp 抛
        // 「Unexpected char 0x540e in authorization value」，而报错指向的是
        // 「地址不合法」，方向完全错。所以这里要提前判成不可用。
        assertEquals(
            AsrRoute.NONE,
            AsrRouting.decide(
                selection = cloud(),
                deviceModelReady = false,
                apiKey = "sk-有中文",
                backendConfigured = false,
            ),
        )
    }

    @Test
    fun `覆盖了非法的接口地址也算不可用`() {
        val broken = AsrProviderSelection(
            providerId = "siliconflow",
            endpointOverride = "不是个地址",
        )

        assertEquals(
            AsrRoute.NONE,
            AsrRouting.decide(broken, deviceModelReady = false, apiKey = "sk-real", backendConfigured = false),
        )
    }

    // -----------------------------------------------------------------------
    // 覆盖面
    // -----------------------------------------------------------------------

    @Test
    fun `每条路都能被走到 —— 没有哪条是死代码`() {
        val reachable = listOf(
            AsrRouting.decide(onDevice(), deviceModelReady = true, apiKey = null, backendConfigured = false),
            AsrRouting.decide(cloud(), deviceModelReady = false, apiKey = "sk-real", backendConfigured = false),
            AsrRouting.decide(cloud(), deviceModelReady = false, apiKey = null, backendConfigured = true),
            AsrRouting.decide(cloud(), deviceModelReady = false, apiKey = null, backendConfigured = false),
        ).toSet()

        assertEquals(
            "四种组合应当覆盖全部四条路",
            setOf(AsrRoute.ON_DEVICE, AsrRoute.CLOUD, AsrRoute.BACKEND, AsrRoute.NONE),
            reachable,
        )
    }

    @Test
    fun `默认选中的就是本机识别 —— 「本机优先」靠默认值表达，不靠抢`() {
        // 这条把产品决策钉在目录里：新装的 App 不需要用户做任何选择，
        // 就已经是最省事、最保护隐私的那条路。
        assertEquals(AsrProviderCatalog.ON_DEVICE_ID, AsrProviderCatalog.default.id)
    }
}
