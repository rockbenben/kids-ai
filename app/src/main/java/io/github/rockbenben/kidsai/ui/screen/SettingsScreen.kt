package io.github.rockbenben.kidsai.ui.screen

import io.github.rockbenben.kidsai.turn.TurnConfig
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.rockbenben.kidsai.BuildConfig
import io.github.rockbenben.kidsai.R
import io.github.rockbenben.kidsai.ai.provider.AiProviderSelection
import io.github.rockbenben.kidsai.asr.AsrProviderSelection
import io.github.rockbenben.kidsai.asr.device.DeviceModelState
import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.realtime.toRealtimeSelection
import io.github.rockbenben.kidsai.data.settings.ChildAgeGroup
import io.github.rockbenben.kidsai.data.settings.ResponseLength
import io.github.rockbenben.kidsai.tts.TtsEngineMode
import io.github.rockbenben.kidsai.tts.TtsProviderSelection

/**
 * 设置页（方案 §51 / §52）。
 *
 * 儿童可调的部分（年龄、回复长度、语速、等待时间、是否保存记录）放在最上面，
 * **要连外部服务**的配置（AI 供应商、自建后端地址、语音识别、语音合成）放在下面单独一段。
 *
 * ⚠️ 这一页最关键的一件事：**AI 那两条路任意一条配好即可**。
 * ```text
 * 填了自己的 API Key  →  App 直连供应商（不需要任何后端）
 * 填了自建后端地址    →  App 连你的后端
 * 两个都没填          →  没有语音识别、没有 AI 回复（对话页的横幅会说原因）
 * ```
 *
 * 原来这里写的是「客户端只连自建 Backend，地址没填就等于没有语音识别、
 * 没有 AI 回复」—— 那是 BYO-key 加进来**之前**的说法。
 * 留着它的后果很具体：用户会以为**必须**搭一个后端才能用，
 * 于是去折腾一件本来不需要做的事。
 *
 * ⚠️ 界面文案是「自建后端地址」而不是「服务器地址」——
 * 后者会和「AI 供应商的接口地址」混起来（见 `settings_server_url` 的注释）。
 *
 * 这两个控件曾经**只声明了参数、没有渲染控件** ——
 * 参数在、字符串在、import 也在，看起来全都实现了，唯独界面里没有。
 * 后果是用户拿到装好的 APK 之后，在 App 里**根本找不到填地址的地方**，
 * 而界面上不会有任何东西提示他「你缺这一步」。
 * 现在 lint 的 `UnusedResources` 被提到 error（见 app/build.gradle.kts），
 * 这类「字符串写了但没人用」的情况会直接让构建失败。
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onChildAgeGroupChange: (ChildAgeGroup) -> Unit,
    onResponseLengthChange: (ResponseLength) -> Unit,
    onSpeechRateChange: (Float) -> Unit,
    onWaitTimeoutChange: (Long) -> Unit,
    onSaveHistoryChange: (Boolean) -> Unit,
    onShowDebugPanelChange: (Boolean) -> Unit,
    onTtsEngineModeChange: (TtsEngineMode) -> Unit,
    onServerUrlChange: (String) -> Unit,
    // --- AI 供应商（用户自己填密钥的那条路）---
    aiSelection: AiProviderSelection,
    savedApiKey: String?,
    /**
     * 这台设备上密钥能不能存下来（见 `ApiKeyStore.available`）。
     *
     * ⚠️ 刻意**不给默认值**：给 `true` 的话，装配点漏传就会编译通过，
     * 而表现正好是这次要修的 bug —— 少数设备上密钥静默存不下来。
     */
    apiKeyStorageAvailable: Boolean,
    onSelectProvider: (String) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onClearAllKeys: () -> Unit,
    onAiEndpointChange: (String) -> Unit,
    onAiModelChange: (String) -> Unit,
    // --- 语音识别 ---
    asrSelection: AsrProviderSelection,
    /** 语音识别那一家已保存的密钥。可能与 [savedApiKey] 不是同一个供应商。 */
    savedAsrApiKey: String?,
    /**
     * 给**指定**供应商存 / 删密钥。
     *
     * 三栏（对话 / 语音识别 / 语音合成）共用这两个回调，而不是各来一份 ——
     * 密钥按供应商 id 存在同一份加密存储里，分开写迟早有一栏漏掉。
     */
    onSaveProviderApiKey: (String, String) -> Unit,
    onClearProviderApiKey: (String) -> Unit,
    onSelectAsrProvider: (String) -> Unit,
    onAsrEndpointChange: (String) -> Unit,
    onAsrModelChange: (String) -> Unit,
    /** 端侧模型状态（异步安装，见 [DeviceModelState]）。 */
    deviceModelState: DeviceModelState,
    // --- 语音合成（AI 的声音）---
    ttsSelection: TtsProviderSelection,
    /** 语音合成那家已保存的密钥。可能与 [savedApiKey] 不是同一个供应商。 */
    savedTtsApiKey: String?,
    onSelectTtsProvider: (String) -> Unit,

    // --- 实时语音 ---
    /** 实时那一家已保存的密钥。可能与对话那一家是同一个 id（那正是设计意图）。 */
    savedRealtimeApiKey: String?,
    onRealtimeEnabledChange: (Boolean) -> Unit,
    onRealtimeProviderChange: (String) -> Unit,
    onRealtimeModelChange: (String) -> Unit,
    onRealtimeEndpointChange: (String) -> Unit,
    onRealtimeVoiceChange: (String) -> Unit,
    onTtsEndpointChange: (String) -> Unit,
    onTtsModelChange: (String) -> Unit,
    onTtsVoiceChange: (String) -> Unit,
    onClearHistory: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(modifier = modifier.fillMaxSize()) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
        ) {
            Spacer(Modifier.height(16.dp))

            Text(
                text = stringResource(R.string.settings_title),
                style = MaterialTheme.typography.headlineMedium,
            )

            Spacer(Modifier.height(24.dp))

            // ---------------- 儿童年龄 ----------------
            SectionTitle(stringResource(R.string.settings_child_age))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChildAgeGroup.entries.forEach { group ->
                    FilterChip(
                        selected = settings.childAgeGroup == group,
                        onClick = { onChildAgeGroupChange(group) },
                        label = { Text(group.label) },
                    )
                }
            }

            Spacer(Modifier.height(20.dp))

            // ---------------- 回复长度 ----------------
            SectionTitle(stringResource(R.string.settings_response_length))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ResponseLength.entries.forEach { length ->
                    FilterChip(
                        selected = settings.responseLength == length,
                        onClick = { onResponseLengthChange(length) },
                        label = { Text(length.label) },
                    )
                }
            }

            Spacer(Modifier.height(20.dp))

            // ---------------- 说话速度 ----------------
            SectionTitle("${stringResource(R.string.settings_speech_rate)} · ${"%.2f".format(settings.speechRate)}")
            Slider(
                value = settings.speechRate,
                onValueChange = onSpeechRateChange,
                valueRange = MIN_SPEECH_RATE..MAX_SPEECH_RATE,
            )

            Spacer(Modifier.height(12.dp))

            // ---------------- 等待时间 ----------------
            SectionTitle(
                "${stringResource(R.string.settings_wait_timeout)} · ${settings.waitTimeoutMs} ms",
            )
            Text(
                text = stringResource(R.string.settings_wait_timeout_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = settings.waitTimeoutMs.toFloat(),
                onValueChange = { onWaitTimeoutChange(it.toLong()) },
                valueRange = MIN_WAIT_MS..MAX_WAIT_MS,
            )

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            // ---------------- 开关 ----------------
            SwitchRow(
                title = stringResource(R.string.settings_save_history),
                checked = settings.saveHistory,
                onCheckedChange = onSaveHistoryChange,
            )

            SwitchRow(
                title = stringResource(R.string.settings_debug_panel),
                checked = settings.showDebugPanel,
                onCheckedChange = onShowDebugPanelChange,
            )

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            // ---------------- 语音合成引擎 ----------------
            SectionTitle(stringResource(R.string.settings_tts_engine))
            Text(
                text = stringResource(R.string.settings_tts_engine_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))

            // 云端语音需要自建后端 —— 这一点必须说出来。
            // 不写的话，用户填了密钥、对话也通了，只会疑惑「为什么声音这么机械」，
            // 而完全想不到「云端语音走的是后端那条路」。
            Text(
                text = stringResource(R.string.settings_tts_cloud_needs_backend),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))

            TtsEngineMode.entries.forEach { mode ->
                // 整行可点，不是只有那个小圆点可点。
                //
                // 这不只是为了好看：单选按钮的圆点本身只有 ~20dp，
                // 对这个 App 的使用者（家长、以及手还不稳的孩子）来说太小了。
                // 用 selectable 而不是给 Row 加 clickable，是为了让无障碍服务
                // 把它读成「单选项，已选中/未选中」，而不是一个普通按钮。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = settings.ttsEngineMode == mode,
                            onClick = { onTtsEngineModeChange(mode) },
                            role = Role.RadioButton,
                        )
                        .testTag(ttsModeTag(mode))
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // onClick = null：点击交给整行的 selectable 处理。
                    // 传一个 lambda 的话，点圆点会触发两次（行一次、按钮一次）。
                    RadioButton(selected = settings.ttsEngineMode == mode, onClick = null)
                    Text(text = mode.label, style = MaterialTheme.typography.bodyLarge)
                }
            }

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            // ---------------- AI 供应商 ----------------
            //
            // 放在「自建后端地址」**前面**，因为它是默认路径：
            // 填上自己的密钥就能用，不需要自己搭后端。
            // 后端那条路是给「想统一管理密钥 / 分发给别人」的场景留的。
            AiProviderSection(
                selection = aiSelection,
                savedApiKey = savedApiKey,
                apiKeyStorageAvailable = apiKeyStorageAvailable,
                onSelectProvider = onSelectProvider,
                onSaveApiKey = onSaveApiKey,
                onClearApiKey = onClearApiKey,
                onClearAllKeys = onClearAllKeys,
                onEndpointChange = onAiEndpointChange,
                onModelChange = onAiModelChange,
                asrSelection = asrSelection,
                // 密钥按供应商 id 存：这一栏读的是**它自己那一家**的密钥，
                // 不是对话那一家的。两边选同一家时读到的自然是同一个值。
                savedAsrApiKey = savedAsrApiKey,
                onSelectAsrProvider = onSelectAsrProvider,
                onSaveAsrApiKey = { key -> onSaveProviderApiKey(asrSelection.spec.id, key) },
                onClearAsrApiKey = { onClearProviderApiKey(asrSelection.spec.id) },
                onAsrEndpointChange = onAsrEndpointChange,
                onAsrModelChange = onAsrModelChange,
                deviceModelState = deviceModelState,
            )

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))

            // ---------------- 语音合成（AI 的声音）----------------
            //
            // 排在「语音识别」后面，因为它的供应商默认**跟着上面的
            // 「AI 供应商」走** —— 先看到那一栏，这一栏的默认值才有来处。
            TtsProviderBlock(
                selection = ttsSelection,
                // 密钥按供应商 id 共用：语音合成与对话选同一家时，
                // 这里显示的就是同一个密钥。
                savedApiKey = savedTtsApiKey,
                storageAvailable = apiKeyStorageAvailable,
                sameAsLlmProvider = aiSelection.providerId == ttsSelection.spec.id,
                onSelectProvider = onSelectTtsProvider,
                onSaveApiKey = { key -> onSaveProviderApiKey(ttsSelection.spec.id, key) },
                onClearApiKey = { onClearProviderApiKey(ttsSelection.spec.id) },
                onEndpointChange = onTtsEndpointChange,
                onModelChange = onTtsModelChange,
                onVoiceChange = onTtsVoiceChange,
            )

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(20.dp))

            // ---------------- 实时语音（全双工，替代上面三条路）----------------
            RealtimeSection(
                settings = settings,
                savedApiKey = savedRealtimeApiKey,
                storageAvailable = apiKeyStorageAvailable,
                onEnabledChange = onRealtimeEnabledChange,
                onProviderChange = onRealtimeProviderChange,
                onModelChange = onRealtimeModelChange,
                onEndpointChange = onRealtimeEndpointChange,
                onVoiceChange = onRealtimeVoiceChange,
                // 密钥按供应商 id 共用 —— 实时目录里的 id 与另外三条路同名，
                // 所以「同一家填一次」这件事在这里自动成立。
                onSaveApiKey = { key -> onSaveProviderApiKey(settings.toRealtimeSelection().spec.id, key) },
                onClearApiKey = { onClearProviderApiKey(settings.toRealtimeSelection().spec.id) },
            )
            Spacer(Modifier.height(20.dp))

            // ---------------- 自建后端地址（备选路径）----------------
            //
            // 标成「备选」而不是「唯一」：用户填了上面的密钥之后，
            // 这一栏是空的也完全能用 —— 不标清楚的话他会以为必须填。
            SectionTitle(stringResource(R.string.settings_server_url))
            Text(
                text = stringResource(R.string.settings_server_url_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))

            // 输入框用**本地**状态，只在失焦或点「保存」时才写回设置。
            // 直接双向绑定的话，用户每敲一个字符就会写一次 DataStore，
            // 而且中间那些半截地址（`ws://192.`）会被当成有效值去尝试连接。
            var urlDraft by rememberSaveable(settings.serverUrl) {
                mutableStateOf(settings.serverUrl.orEmpty())
            }
            val urlProblem = serverUrlProblem(urlDraft)
            OutlinedTextField(
                value = urlDraft,
                onValueChange = { urlDraft = it },
                singleLine = true,
                placeholder = { Text("wss://kids.example.com/ws") },
                isError = urlProblem != null,
                supportingText = {
                    Text(
                        urlProblem ?: "例如 wss://kids.example.com/ws（公网后端）" +
                            "，或 ws://192.168.1.10:8080/ws（后端跑在同一局域网的电脑上）",
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(SERVER_URL_FIELD_TAG),
            )
            Spacer(Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { onServerUrlChange(urlDraft) },
                    enabled = urlProblem == null,
                ) {
                    Text("保存地址")
                }
                if (urlDraft != settings.serverUrl.orEmpty()) {
                    TextButton(onClick = { urlDraft = settings.serverUrl.orEmpty() }) {
                        Text("撤销修改")
                    }
                }
                if (urlDraft.isBlank()) {
                    Text(
                        text = "（留空 = 不使用后端，语音识别与 AI 回复不可用）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(20.dp))

            // ---------------- 隐私（方案 §55）----------------
            TextButton(onClick = onClearHistory) {
                Text("删除全部聊天记录")
            }

            Spacer(Modifier.height(24.dp))

            TextButton(onClick = onBack) {
                Text(stringResource(R.string.settings_back))
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(bottom = 8.dp),
    )
}

@Composable
private fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private const val MIN_SPEECH_RATE = 0.6f
private const val MAX_SPEECH_RATE = 1.5f
// ⚠️ 滑块的合法区间**从 TurnConfig 取**，不要另写一份。
//
// 这里原来是 `700f..3_000f`，而 `TurnConfig.MIN_BASE_SILENCE_TIMEOUT_MS`
// 是 800 —— 同一件事两份定义，改一边另一边不动。
// 更早还出过「滑块能拖到 700，而配置下限是 800，于是拖到底也不会生效」。
private val MIN_WAIT_MS = TurnConfig.MIN_BASE_SILENCE_TIMEOUT_MS.toFloat()
private val MAX_WAIT_MS = TurnConfig.MAX_BASE_SILENCE_TIMEOUT_MS.toFloat()

/**
 * 界面测试用的定位标记。
 *
 * 放在生产代码里、由测试 import，是为了**两边不可能写歪** ——
 * 字符串散在测试里的话，改了标记名只会让测试静默找不到节点。
 *
 * 为什么不靠文案定位：文案会被改、会被翻译，而且
 * 「标题文字渲染出来了」和「输入框渲染出来了」是两件事 ——
 * 这一整组测试要守的恰恰是后者。
 */
internal const val SERVER_URL_FIELD_TAG = "settings_server_url_field"

internal fun ttsModeTag(mode: TtsEngineMode): String = "settings_tts_mode_${mode.name}"

/**
 * 地址看起来像不像一个能连的 WebSocket 地址。
 *
 * 刻意**只做形状检查**（scheme 对不对），不校验主机名能不能解析 ——
 * 那需要联网，而设置页不该因为「现在没网」就把用户输好的地址标红。
 * 真正连不上时的提示由连接状态负责（`NetworkState.FAILED`）。
 *
 * 为什么需要它：用户很自然会填 `192.168.1.10:8080/ws`（少了 scheme），
 * 而 OkHttp 会把它当成一个**非法 URL** 直接抛异常 ——
 * 结果和「地址填错了」看起来一模一样，用户完全不知道该改什么。
 */
internal fun isPlausibleServerUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("ws://") && !trimmed.startsWith("wss://")) return false

    // 去掉 scheme 后取出 authority（host[:port]，后面可能还有 /path 和 ?query）
    val authority = trimmed.substringAfter("://")
        .substringBefore('/')
        .substringBefore('?')

    // 再剥掉端口。注意 `ws://:8080` 这种只有端口没有主机名的写法也要判非法 ——
    // 只检查 authority 非空的话它会被放行，然后连接时才失败。
    val host = authority.substringBeforeLast(':', missingDelimiterValue = authority)
    return host.isNotBlank()
}

/**
 * 地址有什么问题？null 表示没问题。
 *
 * 分成「形状不对」和「正式版不允许明文」两类，因为用户要做的事不一样：
 * 前者改地址，后者要么换成 `wss://`，要么换一个 debug 包。
 *
 * ⚠️ 明文这条必须在**输入阶段**就拦下来。
 * Android 从 API 28 起默认禁止明文流量，`ws://` 会被系统直接掐断，
 * 而报错只在 logcat 里 —— 用户看到的现象是「界面正常，但说什么都没反应」。
 * 这正是踩过的坑，所以宁可在这里拦死。
 */
internal fun serverUrlProblem(
    raw: String,
    // 做成参数而不是直接读 BuildConfig：单测跑在 debug 变体上，
    // 直接读的话「正式版拒绝 ws://」这条分支**永远测不到**。
    isDebugBuild: Boolean = BuildConfig.DEBUG,
): String? {
    val trimmed = raw.trim()
    // 留空是合法的：不用后端，本机 TTS 仍能工作
    if (trimmed.isEmpty()) return null

    if (!isPlausibleServerUrl(trimmed)) {
        return "地址要以 ws:// 或 wss:// 开头，并且要有主机名"
    }

    // 正式版禁止明文（见 app/src/debug/AndroidManifest.xml 的说明）。
    // BuildConfig.DEBUG 为 false 时，manifest 里没有 usesCleartextTraffic，
    // 于是 ws:// 连接会被系统拦掉 —— 与其让用户事后猜，不如现在就说清楚。
    if (!isDebugBuild && trimmed.startsWith("ws://")) {
        return "正式版不允许明文连接（ws://），请用 wss://；" +
            "只想连局域网后端的话请用 debug 包"
    }

    return null
}
