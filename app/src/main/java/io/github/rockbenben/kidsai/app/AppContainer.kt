package io.github.rockbenben.kidsai.app

import android.content.Context
import io.github.rockbenben.kidsai.BuildConfig
import io.github.rockbenben.kidsai.ai.ConversationMemory
import io.github.rockbenben.kidsai.ai.LlmProvider
import io.github.rockbenben.kidsai.ai.LlmResult
import io.github.rockbenben.kidsai.ai.RemoteChatEngine
import io.github.rockbenben.kidsai.ai.RemoteLlmProvider
import io.github.rockbenben.kidsai.ai.SwitchingLlmProvider
import io.github.rockbenben.kidsai.ai.provider.AiProviderSelection
import io.github.rockbenben.kidsai.ai.provider.DirectOpenAiLlmProvider
import io.github.rockbenben.kidsai.ai.provider.toAiProviderSelection
import io.github.rockbenben.kidsai.ai.ResponseDecisionEngine
import io.github.rockbenben.kidsai.ai.RuleBasedSafetyFilter
import io.github.rockbenben.kidsai.ai.SafetyFilter
import io.github.rockbenben.kidsai.asr.AsrEngine
import io.github.rockbenben.kidsai.asr.DisabledAsrEngine
import io.github.rockbenben.kidsai.asr.RemoteAsrEngine
import io.github.rockbenben.kidsai.asr.AsrProviderSelection
import io.github.rockbenben.kidsai.asr.DirectOpenAiAsrProvider
import io.github.rockbenben.kidsai.asr.RemoteAsrProvider
import io.github.rockbenben.kidsai.asr.AsrRoute
import io.github.rockbenben.kidsai.asr.AsrRouting
import io.github.rockbenben.kidsai.asr.RoutingAsrProvider
import io.github.rockbenben.kidsai.asr.device.DeviceModelState
import io.github.rockbenben.kidsai.asr.device.OnDeviceModelInstaller
import io.github.rockbenben.kidsai.asr.device.RealVoskEngine
import io.github.rockbenben.kidsai.asr.device.VoskAsrProvider
import io.github.rockbenben.kidsai.asr.toAsrProviderSelection
import io.github.rockbenben.kidsai.audio.AndroidAudioFocusManager
import io.github.rockbenben.kidsai.audio.AudioFocusManager
import io.github.rockbenben.kidsai.audio.AudioPlayer
import io.github.rockbenben.kidsai.audio.AudioRecordRecorder
import io.github.rockbenben.kidsai.audio.AudioRecorder
import io.github.rockbenben.kidsai.audio.AudioTrackPlayer
import io.github.rockbenben.kidsai.conversation.ConversationConfig
import io.github.rockbenben.kidsai.conversation.ConversationEngine
import io.github.rockbenben.kidsai.ai.PromptBuilder
import io.github.rockbenben.kidsai.conversation.ConversationEngineImpl
import io.github.rockbenben.kidsai.conversation.ConversationSettingsApplier
import io.github.rockbenben.kidsai.conversation.SwitchingConversationEngine
import io.github.rockbenben.kidsai.realtime.OkHttpRealtimeVoiceClient
import io.github.rockbenben.kidsai.realtime.RealtimeConversationEngine
import io.github.rockbenben.kidsai.realtime.RealtimeVoiceClient
import io.github.rockbenben.kidsai.realtime.toRealtimeSelection
import io.github.rockbenben.kidsai.conversation.SessionMetricsReporter
import io.github.rockbenben.kidsai.data.conversation.ConversationHistoryRepository
import io.github.rockbenben.kidsai.data.conversation.InMemoryConversationHistoryRepository
import io.github.rockbenben.kidsai.data.settings.ApiKeyStore
import io.github.rockbenben.kidsai.data.settings.DataStoreSettingsRepository
import io.github.rockbenben.kidsai.data.settings.EncryptedApiKeyStore
import io.github.rockbenben.kidsai.data.settings.AppSettingsProvider
import io.github.rockbenben.kidsai.data.settings.DataStoreAppSettingsProvider
import io.github.rockbenben.kidsai.data.settings.SettingsRepository
import io.github.rockbenben.kidsai.network.ApiClient
import io.github.rockbenben.kidsai.network.NetworkState
import io.github.rockbenben.kidsai.network.OkHttpWebSocketClient
import io.github.rockbenben.kidsai.network.UnavailableWebSocketClient
import io.github.rockbenben.kidsai.network.RemoteMetricsReporter
import io.github.rockbenben.kidsai.network.WebSocketClient
import io.github.rockbenben.kidsai.service.ConversationSessionLauncher
import io.github.rockbenben.kidsai.service.ServiceConversationSessionLauncher
import io.github.rockbenben.kidsai.tts.AndroidLocalTtsProvider
import io.github.rockbenben.kidsai.tts.DefaultTtsEngine
import io.github.rockbenben.kidsai.tts.DirectOpenAiTtsProvider
import io.github.rockbenben.kidsai.tts.RemoteTtsProvider
import io.github.rockbenben.kidsai.tts.TtsEngine
import io.github.rockbenben.kidsai.tts.TtsProviderSelection
import io.github.rockbenben.kidsai.tts.toTtsProviderSelection
import io.github.rockbenben.kidsai.turn.DefaultTurnDetector
import io.github.rockbenben.kidsai.turn.RuleBasedSemanticCompletionDetector
import io.github.rockbenben.kidsai.turn.TurnDetector
import io.github.rockbenben.kidsai.util.Logger
import io.github.rockbenben.kidsai.vad.VadEngine
import io.github.rockbenben.kidsai.vad.VadEngineFactory
import io.github.rockbenben.kidsai.vad.VadEngineSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * 手写依赖容器（方案 §83）。
 *
 * 第一版刻意**不引入** DI 框架：
 * 这个项目真正难的地方是时序与状态机，不是依赖注入。
 *
 * 接线（方案 §83）—— Phase 1~10 全部已接上：
 * ```kotlin
 * val vadEngine        = VadEngineFactory.create(context)
 * val asrEngine        = RoutingAsrProvider(...)   // 本机 / 云端 / 自建后端，按会话锁定
 * val turnDetector     = DefaultTurnDetector(...)
 * val chatEngine       = RemoteChatEngine(...)     // 走 SwitchingLlmProvider
 * val ttsEngine        = DefaultTtsEngine(...)     // 远端优先、本机兜底
 * ```
 * 每一层都必须可以单独替换（方案 §82）。
 *
 * ⚠️ 这段原来写成「**目标**接线（Phase 4~6 逐步补齐）」并逐个标着 `// Phase N` ——
 * 而那些 Phase 早就做完了。读的人会以为还没接上。
 * **「将来要做」的注释是最容易腐烂的一种**：计划变了或做完了，注释不会收到通知。
 *
 * ## 密钥放在哪
 *
 * **这里没有、也不能有任何硬编码的密钥** —— 方案 §45 禁的是「随包分发」：
 * APK 可以被反编译，打进包里的密钥等于公开。
 *
 * 但**使用者自己填的密钥**是另一回事，它存在 [apiKeyStore]（加密存储）里。
 * 所以这一层的职责是：从设置 + 加密存储里读出配置，交给对应的 provider。
 */
class AppContainer(context: Context) {

    private val appContext: Context = context.applicationContext

    /** 网络 / ASR 的后台协程归应用级作用域，不随 Activity 销毁。 */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 全应用共享一份配置。 */
    val conversationConfig: ConversationConfig = ConversationConfig()

    // --- 数据 ---
    val settingsRepository: SettingsRepository = DataStoreSettingsRepository(appContext)

    /**
     * 当前生效的用户设置（方案 §70 / §71）。
     *
     * ⚠️ 这一个必须真的接进引擎，否则设置页就是装饰品 ——
     * 用户改了语速/等待时间/年龄段，什么都不会发生，而且不会报错。
     *
     * ## 声明位置为什么必须在这里（很靠前）
     *
     * Kotlin 按**声明顺序**初始化属性。而这个容器里有些属性会在
     * **自己的构造过程里**去读设置 —— 例如 `ttsEngine` 构造时会算
     * provider 名字（`DefaultTtsEngine.name`），而直连那家的名字里带着
     * 当前模型名。
     *
     * 声明得比它们晚的话，那些属性构造时 `settingsProvider` 还是 null，
     * 于是 **App 一启动就 NPE**（真机上就是闪退，而且看不出和设置有什么关系）。
     * 这不是假设：加 `DirectOpenAiTtsProvider` 时正是踩了这个，
     * 一批 Robolectric 用例一起变红。
     *
     * 所以规则是：**任何在构造期会被读到的东西，都要声明在第一次被读之前。**
     */
    val settingsProvider: AppSettingsProvider =
        DataStoreAppSettingsProvider(settingsRepository, appScope)

    val conversationHistoryRepository: ConversationHistoryRepository =
        InMemoryConversationHistoryRepository()

    // --- 音频（Phase 1 的核心）---
    val audioRecorder: AudioRecorder = AudioRecordRecorder(appContext)

    val audioPlayer: AudioPlayer = AudioTrackPlayer()

    val audioFocusManager: AudioFocusManager = AndroidAudioFocusManager(appContext)

    // --- VAD（Phase 2 的核心）---
    // 优先 Silero VAD；加载失败会自动降级为能量型 VAD（方案 §84）。
    /** VAD 的装配结果。**降级原因要留着** —— 静默降级不报出来就没人会发现。 */
    private val vadSelection: VadEngineSelection =
        VadEngineFactory.createWithReport(appContext, conversationConfig.vad)

    val vadEngine: VadEngine = vadSelection.engine

    // --- 网络与 ASR（Phase 3 的核心）---
    /**
     * 后端地址。构建时通过 `-Pkidsai.serverUrl=wss://...` 注入，默认空。
     *
     * 这里**只有地址，没有任何密钥**（方案 §45）。
     * 为空时不会去连一个不存在的服务，而是明确进入「未配置」状态（方案 §84）。
     */
    private val serverUrl: String? = BuildConfig.DEFAULT_SERVER_URL.trim().takeIf { it.isNotEmpty() }

    /**
     * 当前服务器地址：**设置里填的优先**，其次是构建时注入的。
     *
     * 这样装好的 APK 不用重新构建就能改地址 —— 否则用户拿到一个 APK，
     * 唯一的「配置方式」是重新编译，等于没配。
     */
    val effectiveServerUrl: () -> String? = {
        settingsProvider.current().serverUrl?.takeIf { it.isNotBlank() } ?: serverUrl
    }

    /**
     * API 密钥的加密存储。
     *
     * **密钥不进 DataStore** —— 它落盘是明文 XML，root 或 debug 包的
     * `run-as` 都能读出来。见 [ApiKeyStore] 的说明。
     *
     * 声明位置刻意在第一次使用之前：Kotlin 按声明顺序初始化属性，
     * 放到后面的话，将来有人把某个 lambda 改成立即求值就会读到 null。
     */
    val apiKeyStore: ApiKeyStore = EncryptedApiKeyStore(appContext)

    /** 当前用户选择的供应商与覆盖项（只有选择，没有密钥）。 */
    private val aiSelection: () -> AiProviderSelection = {
        settingsProvider.current().toAiProviderSelection()
    }

    val webSocketClient: WebSocketClient =
        OkHttpWebSocketClient(serverUrlProvider = effectiveServerUrl, scope = appScope)

    /**
     * 后端自述的问题（「ASR 降级为 mock」这类）。
     *
     * ## 为什么必须把它拉过来
     *
     * 后端默认跑的是 **mock ASR** —— 它从固定台词里取句子。孩子说什么，
     * 屏幕上都会出现「爸爸今天给我买了一个奥特曼」。
     *
     * 用户在 App 里看到的是「识别完全不对」，而**真正的原因在后端**。
     * 客户端不去问，这个信息就永远传不过来，用户只能得出
     * 「这个 App 的语音识别是坏的」这个错误结论。
     *
     * ## 什么时候问
     *
     * WebSocket 一变成 CONNECTED 就问一次（每次重连都问，保持新鲜）。
     * 选这个时机是因为它同时满足了两个条件：后端确实活着，
     * 而且此刻问一定问得到 —— 不需要定时轮询。
     */
    private val backendIssues = MutableStateFlow<List<String>>(emptyList())

    // 一律用 Remote 引擎：没配地址时它自己会连不上并优雅降级，
    // 而配好之后立刻就能用 —— 不需要重建整个容器。
    /** 当前用户选择的语音识别供应商与覆盖项（只有选择，没有密钥）。 */
    private val asrSelection: () -> AsrProviderSelection = {
        settingsProvider.current().toAsrProviderSelection()
    }

    /** 当前用户选择的语音合成供应商与覆盖项（同样只有选择，没有密钥）。 */
    private val ttsSelection: () -> TtsProviderSelection = {
        settingsProvider.current().toTtsProviderSelection()
    }

    private val backendAsrProvider = RemoteAsrProvider(
        client = webSocketClient,
        scope = appScope,
        format = audioRecorder.format,
    )

    /**
     * 客户端直连的语音识别（用户自己填密钥的那条路）。
     *
     * 配置**每次调用都重新读** —— 用户改完密钥不该需要重启 App。
     * 密钥与 LLM 共用同一个存储：两边选同一家时只需要填一次。
     */
    private val directAsrProvider = DirectOpenAiAsrProvider(
        configProvider = {
            val selection = asrSelection()
            val apiKey = apiKeyStore.get(selection.spec.id)
            if (selection.usable(apiKey)) selection.runtimeConfig(apiKey) else null
        },
        format = audioRecorder.format,
        scope = appScope,
    )

    /**
     * 客户端直连的语音合成（用户自己填密钥的那条路）。
     *
     * 在这条路存在之前，云端语音**只有自建后端一种**：用户填了密钥、
     * 对话和识别都走了云端，唯独说话还是本机那台机械音，
     * 而且没有任何地方解释为什么。
     *
     * 配置同样是**每次调用都重新读** —— 用户改完供应商 / 密钥 / 音色
     * 不该需要重启 App。密钥与 LLM / ASR 共用同一个存储。
     */
    private val directTtsProvider = DirectOpenAiTtsProvider(
        configProvider = {
            val selection = ttsSelection()
            val apiKey = apiKeyStore.get(selection.spec.id)
            if (selection.usable(apiKey)) selection.runtimeConfig(apiKey) else null
        },
        format = audioRecorder.format,
    )

    /**
     * 端侧识别模型的安装器。
     *
     * 模型作为 zip 打进 assets（44MB），首次使用时解压到应用私有目录。
     * 解压是**异步**的 —— 别让它挡住 App 启动。
     */
    private val onDeviceModelInstaller = OnDeviceModelInstaller(appContext)

    /**
     * 端侧模型的状态。**对外可观察**，设置页据此告诉用户「再等两秒」还是「装不上」。
     *
     * 不暴露成一个 `Boolean` 是有意的，见 [DeviceModelState] 的说明：
     * 「正在装」和「装不上」对用户的含义完全相反，压成一个值就说不清了。
     */
    val onDeviceModelState = MutableStateFlow(DeviceModelState.PREPARING)

    /**
     * 端侧识别（Vosk，完全离线）。
     *
     * 模型**懒加载**：几十 MB，加载要一两秒，而用户可能根本不说话。
     *
     * 这里负责的是「原生那一侧」：装模型、构造 `Model` 与 `Recognizer`。
     * provider 只依赖 [VoskEngine] 这个窄接口，所以它的时序逻辑
     * （复位、限流、最终结果什么时候推出去）能在 JVM 上被测到 ——
     * 见 [VoskEngine] 的说明。
     *
     * 不需要传 `scope`：所有原生调用都在调用方线程上同步做
     * （见 [VoskAsrProvider] 的「音频路径上不起协程」）。
     */
    private val onDeviceAsrProvider = VoskAsrProvider(
        prepareEngine = {
            val dir = onDeviceModelInstaller.ensureInstalled()
            if (dir == null) {
                // 连文件都没装上 —— 让设置页如实显示，别停在上一次的判断上。
                onDeviceModelState.value = DeviceModelState.UNAVAILABLE
                return@VoskAsrProvider null
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                // 模型的创建与配置都在 [RealVoskEngine] 里 —— 那两行「必须做对」的
                // 原生配置不该散落在装配点（那里没有测试碰得到）。
                runCatching {
                    RealVoskEngine(
                        modelDir = dir.absolutePath,
                        sampleRateHz = audioRecorder.format.sampleRateHz,
                    )
                }
                    .onFailure { Logger.e(TAG, it) { "端侧模型加载失败：${dir.absolutePath}" } }
                    .onFailure {
                        // ⚠️ 加载失败也要把状态改掉。
                        //
                        // 不改的话设置页会一直显示「已就绪」—— 而真机上正是这种
                        // 「界面说没问题、功能一声不响」的组合最要命：
                        // 用户没有任何线索，只能猜是自己哪里配错了。
                        onDeviceModelState.value = DeviceModelState.UNAVAILABLE
                    }
                    .getOrNull()
            }
        },
    )

    /**
     * 当前该走哪条路。
     *
     * ⚠️ 这个 lambda 只在**会话开始时**被求值一次（见 [RoutingAsrProvider] 的说明）——
     * 中途模型装好了也不会把正在进行的这场会话切过去。
     *
     * 路由**跟着用户在设置里的选择**走，见 [AsrRouting] 的说明。
     * 尤其：选了「本机识别」而模型还没就绪时，**不会**偷偷回落到云端 ——
     * 用户选那一条图的就是音频不出设备。
     */
    private val asrRoute: () -> AsrRoute = {
        val selection = asrSelection()
        AsrRouting.decide(
            selection = selection,
            deviceModelReady = onDeviceModelState.value == DeviceModelState.READY,
            apiKey = apiKeyStore.get(selection.spec.id),
            backendConfigured = effectiveServerUrl() != null,
        )
    }

    /**
     * 三条路的分发器。
     *
     * 提升成字段（而不是直接塞进 [asrEngine]）是为了能读 [RoutingAsrProvider.activeRoute] ——
     * 降级提示要说的是「**本场**为什么识别不出来」，而不是「现在会走哪条」。
     * 两者在模型刚装好的那一刻会不一致，而那时用户最需要一句解释。
     */
    private val asrRouter = RoutingAsrProvider(
        providers = mapOf(
            AsrRoute.ON_DEVICE to onDeviceAsrProvider,
            AsrRoute.CLOUD to directAsrProvider,
            AsrRoute.BACKEND to backendAsrProvider,
        ),
        routeProvider = asrRoute,
        scope = appScope,
    )

    val asrEngine: AsrEngine = RemoteAsrEngine(provider = asrRouter)

    /**
     * 本场会话实际在用的那条路；没开始就是「现在会走哪条」。
     *
     * 见 [RoutingAsrProvider.activeRoute] 的说明。
     */
    private fun asrRouteInUse(): AsrRoute = asrRouter.activeRoute ?: asrRoute()

    // --- Turn 判定 ---
    // 规则版语义完整性判断 + 时序判定。
    //
    // ⚠️ **规范偏离（刻意，尚未做）**：方案 §24 的流程图在「不确定」那一支写的是
    // 「调用轻量模型 / 后端小模型」，而这里**始终是规则版** —— 不确定时靠
    // **多等一会儿**（`TurnConfig` 的自适应等待）解决，不额外发一次请求。
    //
    // 理由：那一支是**最常见**的一支，而它落在关键路径上 ——
    // 每轮都多一次模型往返，正好与「像跟豆包说话一样快」这个目标相反。
    // 代价是「孩子说了一半停顿」这类情况只能靠时长猜，猜不准就多等一会儿 ——
    // 这与 §102 那条「判错的代价不对称」是一致的：多等不痛，抢话才痛。
    //
    // 要做的话，缺的是三件：什么时候调（只在不确定且已等够 N ms？）、
    // 调哪家的什么模型、以及**密钥放哪**（§45：客户端不能随包带密钥 ——
    // 所以这条只有「自建后端」那条路走得通）。
    val turnDetector: TurnDetector = DefaultTurnDetector(
        config = conversationConfig.turn,
        completionDetector = RuleBasedSemanticCompletionDetector(),
    )

    // --- Response Decision（Phase 5 的核心）---
    /**
     * 对话记忆：读写对话历史，并组装交给 LLM 的上下文（方案 §30 / §32）。
     */
    val conversationMemory: ConversationMemory = ConversationMemory(
        history = conversationHistoryRepository,
        config = conversationConfig.chat,
    )

    /**
     * LLM 供应商（方案 §99 要求 9 / 10 / 11）。
     *
     * 只依赖 [WebSocketClient]：客户端**不知道**模型是谁、密钥是什么。
     * 未配置后端时它会返回 [LlmResult.Unavailable]，
     * 于是决策引擎安静地选择「不回复」，本地 VAD 与 TurnDetector 照常工作。
     */
    private val backendLlmProvider: LlmProvider = RemoteLlmProvider(
        client = webSocketClient,
        scope = appScope,
    )

    /**
     * 客户端直连的 LLM（用户自己填密钥的那条路）。
     *
     * 配置**每次调用都重新读** —— 用户改完密钥不该需要重启 App。
     */
    private val directLlmProvider: LlmProvider = DirectOpenAiLlmProvider(
        configProvider = {
            val selection = aiSelection()
            val apiKey = apiKeyStore.get(selection.spec.id)
            // 没配好时返回 null，provider 会返回 Unavailable ——
            // 那不是错误，只是「还没配」，界面上由降级横幅说明原因。
            if (selection.usable(apiKey)) selection.runtimeConfig(apiKey) else null
        },
    )

    /**
     * 两条路按当前配置切换：填了密钥走直连，否则走自建后端。
     *
     * 判断放在每次调用里而不是构造时 —— 否则用户填完密钥必须重启
     * 才生效，而那是他完全看不到的一件事。
     */
    val llmProvider: LlmProvider = SwitchingLlmProvider(
        direct = directLlmProvider,
        backend = backendLlmProvider,
        useDirect = {
            val selection = aiSelection()
            selection.usable(apiKeyStore.get(selection.spec.id))
        },
    )

    /**
     * 内容安全过滤（方案 §53）。
     *
     * ## 为什么两个引擎都要它
     *
     * 方案把它的位置定死在「LLM 与 TTS 之间」。流式之后那条边界**变成了两处**：
     * ```text
     * 决策引擎   整段生成完之后判一次        —— 非流式那条路走这里
     * 对话引擎   每一句交给 TTS 之前判一次   —— 流式那条路走这里
     * ```
     * 只在决策引擎里判的话，等判出来的时候孩子已经把那几句听完了。
     *
     * ⚠️ 这个属性必须声明在 [chatEngine] 与 [batchConversationEngine] **之前** ——
     * Kotlin 按声明顺序初始化，放后面就是构造期 NPE（这个坑踩过两次）。
     *
     * 规则版是无状态的，共用同一个实例只是为了少建一个对象，
     * 以及让「谁在把关」只有一处可查。
     */
    private val safetyFilter: SafetyFilter = RuleBasedSafetyFilter()

    /**
     * 决策引擎（方案 §25）。
     *
     * 安全过滤卡在 LLM 与 TTS 之间（方案 §53），
     * 绝对不允许 `LLM → 直接 TTS`。
     */
    val chatEngine: ResponseDecisionEngine = RemoteChatEngine(
        provider = llmProvider,
        safetyFilter = safetyFilter,
        config = conversationConfig.chat,
    )

    // --- TTS（Phase 6 的核心）---
    /**
     * 语音合成（方案 §33 / §67）。
     *
     * Provider 顺序就是降级顺序：
     * ```text
     * 1. 自建 Backend（用户自己搭的基础设施，最可信）
     * 2. 客户端直连厂商（用户自己填的密钥）
     * 3. 本机系统 TTS（最后的兜底）
     * ```
     *
     * ⚠️ 第 2 条是**后加**的。在它之前，没搭后端的用户只能落到第 3 条 ——
     * 也就是「填了密钥、对话和识别都在云端，唯独说话还是机械音」，
     * 而设置页里找不到任何解释。
     *
     * 三者都不可用时 `DefaultTtsEngine` 会明确进入 [TtsState.Unavailable]
     * 并发出失败事件 —— 让状态机知道该收尾，而不是永远停在 PreparingResponse。
     */
    val ttsEngine: TtsEngine = DefaultTtsEngine(
        providers = buildList {
            add(RemoteTtsProvider(webSocketClient, appScope, audioRecorder.format))
            add(directTtsProvider)
            if (conversationConfig.tts.localFallbackEnabled) {
                add(AndroidLocalTtsProvider(appContext, audioRecorder.format))
            }
        },
        audioPlayer = audioPlayer,
        scope = appScope,
        format = audioRecorder.format,
        config = conversationConfig.tts,
    )

    /**
     * 装配阶段就已经确定的降级项。
     *
     * 这些东西**必须让用户看到**：它们都是「还能跑但更差」的情况 ——
     * 不报出来的话，用户只会觉得「我说话它不理我」，
     * 而完全猜不到是没配后端。
     */
    private val degradationProvider: () -> List<String> = {
        buildList {
            vadSelection.degradation?.let { add(it) }

            // ⚠️ 这里**曾经**有一条「麦克风实际给的是 48000Hz，不是请求的 16000Hz ——
            // 识别会变成乱码，换一台设备试试」的降级提示。
            //
            // 它已经删掉了，因为那种情况现在**被修好了**而不是被报告出来：
            // 读循环会按实际采样率读、再重采样成声明的采样率
            // （见 `resampleToFormat`）。留着一句「换一台设备试试」等于让用户
            // 去做一件他做不到的事，而问题其实在客户端。
            //
            // 采样率仍然会被记进日志与调试面板 —— 那是信息，不是故障。

            val selection = aiSelection()
            val apiKey = apiKeyStore.get(selection.spec.id)
            when {
                // 自己填了密钥：直连，不看后端地址
                selection.usable(apiKey) -> Unit

                // 没填密钥但配了后端：走后端，正常
                effectiveServerUrl() != null -> Unit

                // 两个都没有 —— 这时 AI 一定不会开口，必须说清楚缺什么。
                // 用户的感受是「说什么都没反应」，而真正的原因是没配任何一路。
                else -> add(nothingConfiguredMessage())
            }
            // 供应商选了但配置还不完整（缺密钥 / 地址非法 / 密钥里有非法字符）
            if (!selection.usable(apiKey)) {
                selection.problem(apiKey)?.let { add(it) }
            }

            // 语音识别单独检查：LLM 配好了不代表 ASR 也配好了 ——
            // 用户完全可能选了 DeepSeek（没有转写）当对话模型，
            // 而那时孩子的语音是传不出去的，且表现同样是「没反应」。
            //
            // ⚠️ 判断用 [asrRouteInUse]（**本场锁定的**那条），不是 `asrRoute()`。
            // 用后者的话，模型装好那一刻提示就会消失，而这一场仍然跑在锁定的
            // 旧路上 —— 用户看着横幅没了却还是识别不出来，那正是最该避免的状态。
            //
            // 也不重新拼一遍条件：拼两份的话一定会有一边先过期，
            // 然后用户会看到「横幅说没问题，但就是识别不出来」。
            if (asrRouteInUse() == AsrRoute.NONE) {
                val asrSel = asrSelection()
                val asrKey = apiKeyStore.get(asrSel.spec.id)
                when {
                    // 模型正在装：几秒后就好了。这时候报「装不上」，
                    // 用户会去做一堆本来没必要做的事（换供应商、重新申请密钥）。
                    asrSel.isOnDevice && onDeviceModelState.value == DeviceModelState.PREPARING -> add(
                        "本机识别模型正在准备（第一次启动要解压一下）—— " +
                            "这一轮先结束，等几秒再点「开始」就能用本机识别。",
                    )

                    // 选了本机识别但模型装不上。这一条以前是**静默**的：
                    // 本机那条不需要密钥，`problem()` 返回 null，于是一个字都不报 ——
                    // 而孩子说什么都不会有反应。
                    asrSel.isOnDevice -> add(
                        "本机识别模型没装上 —— 孩子说的话识别不出来。" +
                            "可以在下面换一家云端供应商并填上密钥。",
                    )

                    else -> asrSel.problem(asrKey)?.let { add("语音识别：$it") }
                }
            }
        }
    }

    /**
     * 有没有**可用的云端语音合成**。
     *
     * 两条路都算：自建后端（看地址）与客户端直连厂商（看密钥）。
     *
     * ⚠️ 只判断后端地址是不够的 —— 填了密钥直连的用户会被误报成
     * 「没有可用的云端语音」，而他明明听得到云端的声音。
     * 这个值用来给「只用云端」那条设置做体检，误报会让用户去改
     * 一个本来没错的地方。
     */
    private val hasCloudTts: Boolean
        get() = effectiveServerUrl() != null || run {
            val selection = ttsSelection()
            selection.usable(apiKeyStore.get(selection.spec.id))
        }

    /**
     * 当前生效的用户设置（方案 §70 / §71）。
     *
     * ⚠️ 这一个必须真的接进引擎，否则设置页就是装饰品 ——
     * 用户改了语速/等待时间/年龄段，什么都不会发生，而且不会报错。
     */
    /**
     * 会话指标上报（方案 §58）。
     *
     * 只报数字，不含任何文本或音频 —— 见 [SessionMetricsReport]。
     *
     * 这里**不做**「有没有配地址」的判断，永远用 [RemoteMetricsReporter]：
     * 它自己会在连接不可用时安静地丢掉这一次上报（见其注释第 1 条）。
     *
     * 曾经这里写成 `if (serverUrl != null)`，有两个问题：
     * 1. 用的是**构建时**注入的地址，而用户是在设置页里填地址的 ——
     *    于是地址配好了、对话也通了，指标却永远不上报；
     * 2. `AppContainer` 的字段只在创建时求值一次，
     *    把「随时可能变的设置」在初始化时快照下来，本身就是错的。
     */
    val metricsReporter: SessionMetricsReporter = RemoteMetricsReporter(webSocketClient)

    // --- 实时语音（全双工那条路）---

    /**
     * 实时语音的长连接。
     *
     * 与自建后端那条 WebSocket **分开**：协议不同（这条是 JSON + Base64 音频，
     * 那条是二进制帧）、生命周期不同（这条随会话开合，那条常驻）。
     * 合并成一个客户端的话，两边的重连策略会互相打架。
     */
    private val realtimeVoiceClient: RealtimeVoiceClient = OkHttpRealtimeVoiceClient()

    /** 实时引擎。**懒建**：没开实时模式的人不该为此付出任何启动开销。 */
    private val realtimeConversationEngine: ConversationEngine by lazy {
        RealtimeConversationEngine(
            client = realtimeVoiceClient,
            recorder = audioRecorder,
            player = audioPlayer,
            configProvider = {
                val settings = settingsProvider.current()
                if (!settings.realtimeEnabled) return@RealtimeConversationEngine null
                settings.toRealtimeSelection().connectionConfig(
                    apiKey = apiKeyStore.get(settings.toRealtimeSelection().spec.id),
                    // 系统提示词与批式那条路**共用同一份** ——
                    // 两条路的角色设定、语气、长度偏好必须是同一个，
                    // 否则用户切换模式之后会觉得「换了个 AI」。
                    instructions = PromptBuilder.systemPrompt(
                        profile = ConversationSettingsApplier.childProfile(settings),
                        responseLength = settings.responseLength,
                    ),
                )
            },
            scope = appScope,
        )
    }

    // --- 会话引擎 ---
    private val batchConversationEngine: ConversationEngine = ConversationEngineImpl(
        audioRecorder = audioRecorder,
        audioPlayer = audioPlayer,
        audioFocusManager = audioFocusManager,
        vadEngine = vadEngine,
        asrEngine = asrEngine,
        turnDetector = turnDetector,
        chatEngine = chatEngine,
        ttsEngine = ttsEngine,
        memory = conversationMemory,
        metricsReporter = metricsReporter,
        settingsProvider = settingsProvider,
        degradationProvider = degradationProvider,
        backendIssues = backendIssues,
        providersIncludeRemoteTts = hasCloudTts,
        // 与 [chatEngine] 同一个实例：流式那条路的逐句过滤在引擎里做，
        // 非流式那条路的整段过滤在决策引擎里做。见 [safetyFilter] 的说明。
        safetyFilter = safetyFilter,
        config = conversationConfig,
    )

    /**
     * UI 拿到的引擎。
     *
     * 按设置切批式 / 实时。**必须走这一层**，不能直接把某一种在容器里定死 ——
     * 那样用户改了模式要重启 App 才生效，而且不会有任何提示。
     */
    val conversationEngine: ConversationEngine = SwitchingConversationEngine(
        batchEngineFactory = { batchConversationEngine },
        realtimeEngineFactory = { realtimeConversationEngine },
        useRealtime = { settingsProvider.current().realtimeEnabled },
        scope = appScope,
    )

    /**
     * 会话的启停入口（方案 §103 要求 3）。
     *
     * UI 只依赖它，不直接碰 Service，也不直接调 `engine.start()` ——
     * 绕过前台服务会导致切后台后麦克风被系统切断，而且不报错。
     */
    val conversationSession: ConversationSessionLauncher =
        ServiceConversationSessionLauncher(appContext)

    /**
     * 端侧模型的预装。
     *
     * **异步**：解压 44MB 要几秒，绝不能挡住 App 启动。
     *
     * ⚠️ 装好之后**不会**把正在进行的会话切到本机 —— 路由是在会话开始时锁定的
     * （见 [RoutingAsrProvider] 的说明）。所以日志里明说「下一次开始对话时生效」，
     * 免得排查时以为是没生效。
     */
    private fun preinstallDeviceModel() {
        appScope.launch {
            val dir = onDeviceModelInstaller.ensureInstalled()
            onDeviceModelState.value = if (dir != null) {
                DeviceModelState.READY
            } else {
                DeviceModelState.UNAVAILABLE
            }
            Logger.i(TAG) {
                if (dir != null) {
                    "端侧识别已就绪，下次开始对话时将优先使用本机识别（音频不出设备）"
                } else {
                    "端侧识别不可用（模型缺失或解压失败），将回落到云端或后端"
                }
            }
        }
    }

    /**
     * 后端自述问题的采集（见 [backendIssues] 的说明）。
     */
    private fun startBackendIssuesCollector() {
        appScope.launch {
            // StateFlow 本身就只在值变化时发射，不需要 distinctUntilChanged
            webSocketClient.state.collect { networkState ->
                if (networkState != NetworkState.CONNECTED) return@collect
                val url = effectiveServerUrl() ?: return@collect
                val health = ApiClient(url).fetchHealth() ?: return@collect

                // 带上「后端」前缀，好和客户端自身的问题区分开 ——
                // 排查时第一件事就是判断问题出在哪一侧。
                backendIssues.value = buildList {
                    addAll(health.degradations.map { "后端 · $it" })
                    // 供应商名字本身也是一个信号：mock 就是「不是真 AI」。
                    if (health.asr == "mock") {
                        add(
                            "后端正在用 mock 语音识别 —— 屏幕上的文字是固定台词，" +
                                "不是孩子说的话。见 backend/README.md 的「接真实模型」",
                        )
                    }
                }
            }
        }
    }

    /**
     * 唯一的 `init` 块，**刻意放在类的最后**。
     *
     * ## 为什么不能有第二个
     *
     * Kotlin 按**声明顺序**初始化属性，而 `init` 块也在那个顺序里 ——
     * 写在中间的 `init` 只能看到它**上面**的字段。这里曾经在类中间放过一个
     * `init`，里面启动的协程引用了声明在它下面的 `onDeviceModelInstaller`，
     * 于是 `AppContainer` 一构造就抛 NPE：
     *
     * ```text
     * NullPointerException: Cannot invoke
     *   "OnDeviceModelInstaller.ensureInstalled(...)" because "<parameter1>" is null
     * ```
     *
     * 真机上这个协程被调度得比属性初始化慢，**碰巧**看不到问题；到了
     * Robolectric 里线程调度一变就必现。这类「靠时序侥幸活着」的代码
     * 比直接崩掉更危险，所以修法不是加空判断，而是把 `init` 挪到最后。
     *
     * `AppContainerTest` 钉住了这一条。
     */
    init {
        preinstallDeviceModel()
        startBackendIssuesCollector()

        Logger.i(TAG) {
            "AppContainer 就绪：vad=${vadEngine.name} asr=${asrEngine.name} " +
                "llm=${llmProvider.name} tts=${ttsEngine.name} " +
                "serverUrl=${serverUrl ?: "(未配置)"}"
        }
    }

    /** 进程结束 / 服务销毁时释放全部资源（方案 §103.11）。 */
    fun shutdown() {
        conversationEngine.release()
        appScope.cancel()
    }

    private companion object {
        const val TAG = "AppContainer"
    }
}

/**
 * 「什么都没配」时那句话。
 *
 * ## 为什么抽成纯函数
 *
 * 因为**它曾经说错话**。原文是：
 * ```text
 * 还没配置 AI —— …两者都没有的话，语音识别和 AI 回复都不可用（本机语音仍可工作）
 * ```
 * 而**语音识别一直是可用的**：默认那条路是本机识别（`AsrProviderCatalog.DEFAULT_ID`），
 * 它不需要任何密钥、任何地址 —— `AsrRouting.decide` 只看「模型就绪了没有」。
 *
 * 后果不是「少说了一件事」，是**说反了**：每个新用户第一次打开就看到
 * 一句「识别不可用」，而它明明能用 —— 他会以为 App 坏了，甚至不会去试。
 *
 * 而这句话当初写错的原因很典型：**它描述的是别处的行为**
 * （ASR 路由、TTS 降级），而这两处后来都改过（本机识别成了默认、
 * 云端 TTS 失败会降级到本机），文案没人回来跟着改。
 *
 * 所以抽成纯函数 + 一条测试钉住「它必须说清哪些不受影响」。
 * 判据是 `AsrRoutingTest > 默认选中的就是本机识别` 与
 * `选了本机时密钥无关紧要` —— 那两条守的是**行为**，这一条守的是**说法**。
 */
internal fun nothingConfiguredMessage(): String =
    "还没配置 AI —— 要么在下面选一个供应商并填上你自己的 API Key，" +
        "要么填写「自建后端地址」（界面上的那一栏）。两者都没有的话，AI 不会回复；" +
        "语音识别与语音合成是另外两条路，不受这里影响"
