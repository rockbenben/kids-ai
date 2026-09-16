package io.github.rockbenben.kidsai.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import io.github.rockbenben.kidsai.app.AppContainer
import io.github.rockbenben.kidsai.asr.device.DeviceModelState
import io.github.rockbenben.kidsai.conversation.ConversationDebugState
import io.github.rockbenben.kidsai.conversation.ConversationViewModel
import io.github.rockbenben.kidsai.ui.permission.rememberMicrophonePermissionState
import io.github.rockbenben.kidsai.ui.screen.ConversationScreen
import io.github.rockbenben.kidsai.ui.screen.HomeScreen
import io.github.rockbenben.kidsai.ui.screen.PermissionScreen
import io.github.rockbenben.kidsai.ai.provider.toAiProviderSelection
import io.github.rockbenben.kidsai.asr.toAsrProviderSelection
import io.github.rockbenben.kidsai.tts.toTtsProviderSelection
import io.github.rockbenben.kidsai.ui.screen.SettingsScreen
import io.github.rockbenben.kidsai.ui.screen.SettingsViewModel
import io.github.rockbenben.kidsai.ui.screen.shouldWaitForModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 导航图。
 *
 * 注意这里做的事情只有「把状态转成参数」，没有任何业务判断：
 * 是否开始监听、是否结束 turn 全部由 ConversationEngine 决定（方案 §8）。
 */
@Composable
fun AppNavigation(
    container: AppContainer,
    navController: NavHostController = rememberNavController(),
) {
    val conversationViewModel: ConversationViewModel = viewModel(
        factory = ConversationViewModel.factory(container),
    )
    val settingsViewModel: SettingsViewModel = viewModel(
        factory = SettingsViewModel.factory(container),
    )

    val conversationState by conversationViewModel.state.collectAsStateWithLifecycle()
    val transcript by conversationViewModel.transcript.collectAsStateWithLifecycle()
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()

    /**
     * 降级提示（横幅用）。**窄流** —— 只在它真的变了时才发射。
     *
     * ⚠️ 不要换成 `conversationViewModel.debugState`：那个**每 32ms 就变一次**
     * （音频帧遥测），而它带 `List`、Compose 判它不稳定 → 拿它当参数的界面
     * 不可跳过 → 整个对话页每帧重组 → **音频消费端跟不上，开始丢块**。
     * 详见 [ConversationViewModel.degradations]。
     */
    val degradations by conversationViewModel.degradations.collectAsStateWithLifecycle()

    /**
     * 完整调试状态。**只在面板打开时才订阅。**
     *
     * 关着的时候给一个常量：界面那边 `if (showDebugPanel)` 才不会去读它，
     * 于是每帧遥测不再驱动任何重组。
     *
     * 面板打开时仍然会每帧重组 —— 那是调试场景，可接受；
     * 引擎侧另有节流（见 `VAD_TELEMETRY_FLUSH_MS`），把频率压到 ~6Hz。
     */
    val showDebugPanel = settings.showDebugPanel
    val debugState by if (showDebugPanel) {
        conversationViewModel.debugState.collectAsStateWithLifecycle()
    } else {
        remember { mutableStateOf(ConversationDebugState()) }
    }

    /**
     * 当前供应商已保存的密钥（只用来显示「已保存 / 还没填」）。
     *
     * **不回显到输入框** —— 切供应商再切回来时突然出现一串密钥既没必要
     * 也更危险（旁边站着人就能看到）。
     */
    val savedApiKey by settingsViewModel.currentApiKey.collectAsStateWithLifecycle()

    /**
     * 语音合成那一家已保存的密钥。
     *
     * 与 [savedApiKey] 分开收集：两者的供应商可以不同（对话用 DeepSeek、
     * 语音用 SiliconFlow），而密钥是按供应商 id 存的。
     */
    val savedTtsApiKey by settingsViewModel.currentTtsApiKey.collectAsStateWithLifecycle()

    /** 语音识别那一家已保存的密钥。理由同 [savedTtsApiKey]。 */
    val savedAsrApiKey by settingsViewModel.currentAsrApiKey.collectAsStateWithLifecycle()

    /** 实时那一家已保存的密钥。理由同上；它的 id 与另外三条路同名，所以常常就是同一个值。 */
    val savedRealtimeApiKey by settingsViewModel.currentRealtimeApiKey.collectAsStateWithLifecycle()

    /**
     * 端侧识别模型的状态（异步解压，几秒内会从「准备中」变成「已就绪」）。
     *
     * 收集放在这里而不是在 `SettingsScreen` 里直接读 `AppContainer`：
     * 界面组件只接受**值**，不持有容器 —— 那样它才能在测试里被喂任意状态。
     */
    val deviceModelState by settingsViewModel.deviceModelState.collectAsStateWithLifecycle()

    /**
     * 端侧模型还在准备中，就先别让开始 —— 见 [shouldWaitForModel]。
     *
     * 这里要有一个**过期时间**：万一解压卡住，状态会永远停在 PREPARING，
     * 而首页不能变成一个点不动的页面。过期之后照常放行，
     * 进去之后对话页的横幅会说明为什么识别不了。
     */
    var modelWaitExpired by remember { mutableStateOf(false) }
    LaunchedEffect(deviceModelState) {
        modelWaitExpired = false
        if (deviceModelState == DeviceModelState.PREPARING) {
            delay(MODEL_WAIT_TIMEOUT_MS)
            modelWaitExpired = true
        }
    }
    val waitingForModel = shouldWaitForModel(
        onDeviceSelected = settings.toAsrProviderSelection().isOnDevice,
        modelState = deviceModelState,
        waitExpired = modelWaitExpired,
    )

    val permission = rememberMicrophonePermissionState()
    val scope = rememberCoroutineScope()

    NavHost(
        navController = navController,
        startDestination = Routes.HOME,
    ) {
        composable(Routes.HOME) {
            HomeScreen(
                onStartChat = {
                    // 已经有权限就**直接开始**，不要再闪一下权限页 —— 见
                    // [startChatDestination]：那一页是给还没授权的人看的，
                    // 对已经授权的人只是一次没有意义的跳转。
                    if (permission.granted) {
                        conversationViewModel.start()
                    }
                    navController.navigate(startChatDestination(permission.granted))
                },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                waitingForModel = waitingForModel,
            )
        }

        composable(Routes.PERMISSION) {
            PermissionScreen(
                granted = permission.granted,
                onRequest = permission.request,
                onOpenSettings = permission.openAppSettings,
                onGranted = {
                    conversationViewModel.start()
                    navController.navigate(Routes.CONVERSATION) {
                        popUpTo(Routes.HOME)
                    }
                },
            )
        }

        composable(Routes.CONVERSATION) {
            // 返回键等同于「结束聊天」，避免用户以为还在监听其实已经离开。
            BackHandler {
                conversationViewModel.stop()
                navController.popBackStack(Routes.HOME, inclusive = false)
            }

            ConversationScreen(
                state = conversationState,
                transcript = transcript,
                degradations = degradations,
                debugState = debugState,
                showDebugPanel = showDebugPanel,
                onStopChat = {
                    conversationViewModel.stop()
                    navController.popBackStack(Routes.HOME, inclusive = false)
                },
                onInterrupt = conversationViewModel::interrupt,
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(
                settings = settings,
                onChildAgeGroupChange = settingsViewModel::setChildAgeGroup,
                onResponseLengthChange = settingsViewModel::setResponseLength,
                onSpeechRateChange = settingsViewModel::setSpeechRate,
                onWaitTimeoutChange = settingsViewModel::setWaitTimeout,
                onSaveHistoryChange = settingsViewModel::setSaveHistory,
                onShowDebugPanelChange = settingsViewModel::setShowDebugPanel,
                onTtsEngineModeChange = settingsViewModel::setTtsEngineMode,
                onServerUrlChange = settingsViewModel::setServerUrl,
                aiSelection = settings.toAiProviderSelection(),
                savedApiKey = savedApiKey,
                apiKeyStorageAvailable = settingsViewModel.apiKeyStorageAvailable,
                onSelectProvider = settingsViewModel::setLlmProvider,
                onSaveApiKey = settingsViewModel::saveApiKey,
                onClearApiKey = settingsViewModel::clearApiKey,
                onClearAllKeys = settingsViewModel::clearAllApiKeys,
                onAiEndpointChange = settingsViewModel::setLlmEndpoint,
                onAiModelChange = settingsViewModel::setLlmModel,
                asrSelection = settings.toAsrProviderSelection(),
                savedAsrApiKey = savedAsrApiKey,
                onSaveProviderApiKey = settingsViewModel::saveApiKeyFor,
                onClearProviderApiKey = settingsViewModel::clearApiKeyFor,
                onSelectAsrProvider = settingsViewModel::setAsrProvider,
                onAsrEndpointChange = settingsViewModel::setAsrEndpoint,
                onAsrModelChange = settingsViewModel::setAsrModel,
                deviceModelState = deviceModelState,
                ttsSelection = settings.toTtsProviderSelection(),
                savedTtsApiKey = savedTtsApiKey,
                onSelectTtsProvider = settingsViewModel::setTtsProvider,
                savedRealtimeApiKey = savedRealtimeApiKey,
                onRealtimeEnabledChange = settingsViewModel::setRealtimeEnabled,
                onRealtimeProviderChange = settingsViewModel::setRealtimeProvider,
                onRealtimeModelChange = settingsViewModel::setRealtimeModel,
                onRealtimeEndpointChange = settingsViewModel::setRealtimeEndpoint,
                onRealtimeVoiceChange = settingsViewModel::setRealtimeVoice,
                onTtsEndpointChange = settingsViewModel::setTtsEndpoint,
                onTtsModelChange = settingsViewModel::setTtsModel,
                onTtsVoiceChange = settingsViewModel::setTtsVoice,
                onClearHistory = {
                    scope.launch { container.conversationHistoryRepository.clear() }
                },
                onBack = { navController.popBackStack() },
            )
        }
    }
}

/**
 * 等模型的上限。
 *
 * 超过它就不再挡着「开始」—— 万一解压卡住，首页不能变成一个点不动的页面。
 * 10 秒比正常解压（几秒）宽裕，又短到用户不会以为 App 坏了。
 */
private const val MODEL_WAIT_TIMEOUT_MS = 10_000L
