package io.github.rockbenben.kidsai.asr

/**
 * 语音识别走哪条路。
 *
 * 三条路按**隐私与成本**排序：
 * ```text
 * ON_DEVICE  完全离线，音频不出设备，不花钱      ← 默认选中
 * CLOUD      用户自己填的密钥，音频上传给供应商
 * BACKEND    自建后端（密钥在服务端）
 * NONE       选的那条走不通，识别不了
 * ```
 */
enum class AsrRoute { ON_DEVICE, CLOUD, BACKEND, NONE }

/**
 * 选路。
 *
 * ## 路由跟着**用户在设置里的选择**走
 *
 * 「本机优先」是这个产品的默认立场 —— 端侧识别免费、离线、**音频完全不出设备**，
 * 对儿童产品来说最后一条最重要（方案 §55 / §56 通篇在讲「不长期保存儿童音频」，
 * 而「根本不上传」比「上传后不保存」强得多）。
 *
 * 但这个立场**通过把本机识别设为默认选项来表达**（`AsrProviderCatalog.DEFAULT_ID`），
 * 而不是通过「不管用户选了什么，只要能本机就本机」。
 *
 * 后者看起来更「优先」，实际有两个致命问题：
 *
 * 1. **设置页会变成装饰品。** 用户明确选了 SiliconFlow，实际却走本机 ——
 *    界面上写着 A，跑的是 B，而且不报错。
 * 2. **反过来会偷偷上传。** 用户选了「本机识别」（意思就是「别把我的孩子
 *    的音频传出去」），模型没装好时如果自动回落到云端，那就是在他明确表达了
 *    隐私偏好之后，**把他的音频传给了他没选过的服务商**。
 *
 * 所以这里只做一件事：**把选择翻译成路由；走不通就说走不通（NONE）**，
 * 由降级横幅告诉用户缺什么。悄悄换一家，比报错严重得多。
 *
 * ## 为什么把它做成纯函数
 *
 * 这是一个**产品决策**，不是技术细节，所以它必须能被测试覆盖，
 * 而不是埋在 `if` 里只能靠真机验证 —— 那等于不会被验证。
 * 它不依赖任何 Android API。
 */
object AsrRouting {

    /**
     * @param selection 用户在设置里选的供应商（含覆盖的地址与模型）
     * @param deviceModelReady 端侧模型已解压好，可以加载
     * @param apiKey 该供应商已保存的密钥（端侧那条用不到）
     * @param backendConfigured 配了自建后端地址
     */
    fun decide(
        selection: AsrProviderSelection,
        deviceModelReady: Boolean,
        apiKey: String?,
        backendConfigured: Boolean,
    ): AsrRoute {
        // 选了本机识别 → 只走本机。
        //
        // 模型没就绪时返回 NONE 而**不是**回落到云端：用户选这一条，
        // 图的就是「音频不出设备」。回落等于把他明确拒绝的事做了。
        // 代价是首次启动的头几秒（模型还在解压）识别不可用，
        // 那几秒由降级横幅说明。
        if (selection.isOnDevice) {
            return if (deviceModelReady) AsrRoute.ON_DEVICE else AsrRoute.NONE
        }

        // 云端：配置完整（有密钥、地址合法、模型名非空）才走。
        if (selection.usable(apiKey)) return AsrRoute.CLOUD

        // 云端没配好，但配了自建后端 —— 这是「两条路任一配好即可」里
        // 的另一条，属于用户自己明确配置过的路径，不算偷偷换。
        if (backendConfigured) return AsrRoute.BACKEND

        return AsrRoute.NONE
    }
}
