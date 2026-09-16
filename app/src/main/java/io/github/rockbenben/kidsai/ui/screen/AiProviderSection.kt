package io.github.rockbenben.kidsai.ui.screen

import android.content.Intent
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import io.github.rockbenben.kidsai.R
import io.github.rockbenben.kidsai.ai.provider.AiProviderSelection
import io.github.rockbenben.kidsai.ai.provider.AsrProviderCatalog
import io.github.rockbenben.kidsai.ai.provider.ProviderOption
import io.github.rockbenben.kidsai.ai.provider.LlmProviderCatalog
import io.github.rockbenben.kidsai.asr.AsrProviderSelection
import io.github.rockbenben.kidsai.asr.device.DeviceModelState

/**
 * 造一个「打开外部链接」的动作。
 *
 * 打不开浏览器（没有浏览器 App、或厂商限制了外跳）时**必须说出来** ——
 * 静默吞掉的话，用户点了「去申请一个」什么都没发生，他只会以为按钮坏了，
 * 然后放弃申请密钥（也就用不了这个 App）。所以失败时把地址显示出来。
 *
 * 抽成共用函数是因为**三个区块都要用它**（对话 / 语音识别 / 语音合成）：
 * 各写一份的话，迟早有一个忘了做失败提示 —— 而那个按钮恰恰是
 * 「用户第一次用这个 App 时最先点的」。
 */
@Composable
internal fun rememberOpenUrl(): (String) -> Unit {
    val context = LocalContext.current
    // 用 LocalResources 而不是 context.resources：后者不是配置感知的，
    // 用户切换系统语言之后这里会拿到旧语言的文案（lint 的
    // LocalContextGetResourceValueCall 抓到的就是这个）。
    val resources = LocalResources.current
    return { url ->
        val intent = Intent(Intent.ACTION_VIEW, url.toUri())
        runCatching { context.startActivity(intent) }.onFailure {
            Toast.makeText(
                context,
                resources.getString(R.string.settings_ai_key_url_fallback, url),
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}

/**
 * 设置页的「AI 供应商」区块。
 *
 * ## 与「自建后端地址」的关系
 *
 * 两者**任一配好即可**：
 * ```text
 * 填了自己的 API Key → 客户端直连供应商（密钥只在这台手机上）
 * 没填，但配了后端地址 → 走自建后端
 * 两个都没有         → AI 不会开口，对话页会说明原因
 * ```
 *
 * 所以这一块不是「高级选项」，而是默认路径 —— 放在自建后端前面。
 *
 * ## 密钥的显示
 *
 * 已保存的密钥**不回显到输入框**：输入框永远是空的，
 * 上面只用一行状态说明「已保存 / 还没填」。
 * 理由是切供应商再切回来时，突然出现一串密钥既没必要也更危险
 * （旁边站着人就能看到）。
 *
 * 输入框本身默认遮蔽，带一个「显示」开关 —— 用户需要核对时能看。
 *
 * ## 密钥存不下来时（[apiKeyStorageAvailable] == false）
 *
 * 少数设备上系统加密存储不可用（Keystore 被改过或重置）。那种情况下
 * 密钥**连内存都进不去**：`put()` 直接返回、`get()` 永远返回 null。
 *
 * 用户看到的现象是「点了保存什么都没发生」，状态行一直停在「还没填」——
 * 他会以为按钮坏了、或者自己粘贴错了，反复重试，而没有任何线索。
 * 所以这里做两件事：
 * ```text
 * 1. 区块顶部说清原因与出路（两条出路都是真的，见下）
 * 2. 「保存密钥」按钮直接禁用 —— 比一个点了没反应的按钮诚实
 * ```
 *
 * 出路不是编的：填了「自建后端地址」时 `SwitchingLlmProvider` 会走后端
 * （密钥在用户自己的后端上），而语音识别改用「本机识别」本来就不需要密钥。
 *
 * ⚠️ [apiKeyStorageAvailable] 刻意**不给默认值**。给 `true` 的话，
 * 装配点漏传就会编译通过，而表现正好是这次要修的 bug 本身。
 */
@Composable
fun AiProviderSection(
    selection: AiProviderSelection,
    savedApiKey: String?,
    /** 这台设备上密钥能不能存下来（见 `ApiKeyStore.available`）。 */
    apiKeyStorageAvailable: Boolean,
    onSelectProvider: (String) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onClearAllKeys: () -> Unit,
    onEndpointChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    asrSelection: AsrProviderSelection,
    savedAsrApiKey: String?,
    onSelectAsrProvider: (String) -> Unit,
    /** 给**语音识别那一家**存密钥。见 [ProviderKeyField] 的说明。 */
    onSaveAsrApiKey: (String) -> Unit,
    onClearAsrApiKey: () -> Unit,
    onAsrEndpointChange: (String) -> Unit,
    onAsrModelChange: (String) -> Unit,
    deviceModelState: DeviceModelState,
    modifier: Modifier = Modifier,
) {
    /**
     * 打开一个外部链接。
     *
     * 打不开浏览器（没有浏览器 App、或厂商限制了外跳）时**必须说出来** ——
     * 静默吞掉的话，用户点了「去申请一个」什么都没发生，他只会以为按钮坏了，
     * 然后放弃申请密钥（也就用不了这个 App）。所以失败时把地址显示出来。
     *
     * 「去申请密钥」和「接口文档」两个按钮共用这一份：
     * 各写一份的话，迟早有一个忘了做失败提示。
     */
    val openUrl = rememberOpenUrl()

    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.settings_ai_provider),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        Text(
            text = stringResource(R.string.settings_ai_provider_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 存不下来时必须在这里就说，而且要**在密钥输入框之前**：
        // 等用户填完、点完保存再说，他已经白忙一场了。
        // 用 error 色而不是 onSurfaceVariant —— 这不是「补充说明」，
        // 而是「这一整块在这台设备上用不了」。
        if (!apiKeyStorageAvailable) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.settings_ai_key_storage_unavailable_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(KEY_STORAGE_WARNING_TAG),
            )
        }

        Spacer(Modifier.height(12.dp))

        // ---------------- 服务商 ----------------
        ProviderPicker(
            selection = selection,
            onSelectProvider = onSelectProvider,
        )

        Spacer(Modifier.height(12.dp))

        // ---------------- 密钥 ----------------
        ApiKeyField(
            selection = selection,
            savedApiKey = savedApiKey,
            storageAvailable = apiKeyStorageAvailable,
            onSaveApiKey = onSaveApiKey,
            onClearApiKey = onClearApiKey,
            onOpenKeyPage = openUrl,
        )

        Spacer(Modifier.height(12.dp))

        // ---------------- 高级：覆盖默认值 ----------------
        AdvancedOverride(
            selection = selection,
            onEndpointChange = onEndpointChange,
            onModelChange = onModelChange,
            onOpenDocs = openUrl,
        )

        Spacer(Modifier.height(20.dp))
        HorizontalDivider()
        Spacer(Modifier.height(16.dp))

        AsrProviderBlock(
            asrSelection = asrSelection,
            savedAsrApiKey = savedAsrApiKey,
            storageAvailable = apiKeyStorageAvailable,
            onSelectAsrProvider = onSelectAsrProvider,
            onSaveAsrApiKey = onSaveAsrApiKey,
            onClearAsrApiKey = onClearAsrApiKey,
            onAsrEndpointChange = onAsrEndpointChange,
            onAsrModelChange = onAsrModelChange,
            deviceModelState = deviceModelState,
            onOpenDocs = openUrl,
        )

        if (savedApiKey != null) {
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = onClearAllKeys,
                modifier = Modifier.testTag(CLEAR_ALL_KEYS_TAG),
            ) {
                Text(stringResource(R.string.settings_ai_clear_all_keys))
            }
        }
    }
}

/**
 * 语音识别区块。
 *
 * ## 密钥为什么不用重复填
 *
 * 密钥按**供应商 id** 存在同一个加密存储里。如果这里选的和上面同一家
 * （SiliconFlow / Groq / OpenAI 都同时提供对话与转写），一个密钥就够了。
 *
 * 这件事**必须写出来**：不说的话，用户看到「这家还没填密钥」会以为
 * 自己填错了，或者去同一个网站再申请一个 —— 而他明明已经填过了。
 *
 * ## 「本机识别」那一条为什么要单独说
 *
 * 它不需要密钥、不需要联网，但它**需要模型真的解压出来**（44MB，几秒）。
 * 那几秒里 `AsrRoute` 是 `NONE` —— 孩子说话不会有任何反应。
 *
 * 所以这里必须显示模型状态（[DeviceModelState]），否则用户遇到的是
 * 这个项目反复踩的那类 bug：界面一切正常，功能不出声，也没有任何解释。
 */
@Composable
private fun AsrProviderBlock(
    asrSelection: AsrProviderSelection,
    savedAsrApiKey: String?,
    storageAvailable: Boolean,
    onSelectAsrProvider: (String) -> Unit,
    onSaveAsrApiKey: (String) -> Unit,
    onClearAsrApiKey: () -> Unit,
    onAsrEndpointChange: (String) -> Unit,
    onAsrModelChange: (String) -> Unit,
    deviceModelState: DeviceModelState,
    onOpenDocs: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }

    Text(
        text = stringResource(R.string.settings_asr_provider),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(bottom = 8.dp),
    )
    Text(
        text = stringResource(R.string.settings_asr_hint),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))

    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.testTag(ASR_PROVIDER_PICKER_TAG),
        ) {
            Text(asrSelection.spec.label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            AsrProviderCatalog.all.forEach { spec ->
                DropdownMenuItem(
                    text = { Text(spec.label) },
                    onClick = {
                        onSelectAsrProvider(spec.id)
                        expanded = false
                    },
                )
            }
        }
    }

    Spacer(Modifier.height(4.dp))

    // 分支选择抽成纯函数（[asrStatusRes]）—— 这里的组合有 3×2×2×2 种，
    // 靠界面测试穷举不现实，而写错一两个分支的后果是「状态行在撒谎」。
    val statusRes = asrStatusRes(
        isOnDevice = asrSelection.isOnDevice,
        deviceModelState = deviceModelState,
        storageAvailable = storageAvailable,
        savedApiKey = savedAsrApiKey != null,
        apiKeyOptional = asrSelection.spec.apiKeyOptional,
    )

    if (asrSelection.isOnDevice) {
        // 本机识别**不需要密钥** —— 这里只显示状态行，不摆输入框。
        // （摆一个填不进去的输入框比不摆更糟。）
        //
        // 分支顺序刻意把「本机识别」放最前：那一条的说明与密钥无关，
        // 而它恰好也是唯一会出现「正在准备」和「装不上」两种情况的路。
        Text(
            text = stringResource(statusRes),
            style = MaterialTheme.typography.bodySmall,
            color = if (deviceModelState == DeviceModelState.READY) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.testTag(ASR_STATUS_TAG),
        )
        // 额外说一句「它为什么不需要密钥」。
        // 上面那行状态说的是「现在能不能用」，这一行说的是「为什么是它」——
        // 用户看到「不需要密钥」时的第一反应是「是不是没配好」。
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.settings_asr_device_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 模型是异步装的，所以「现在这场对话用的是哪条路」和「模型好了没」
        // 是两件事。不说清楚的话，用户会以为「选了本机可它还在联网」。
        if (deviceModelState == DeviceModelState.READY) {
            Text(
                text = stringResource(R.string.settings_asr_device_takes_effect_next),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        // 云端识别：**密钥输入框就在这一栏里**。
        //
        // ⚠️ 这里以前只显示一行状态字（「和上面同一家，密钥已共用」），
        // 输入框只在「AI 供应商」那一栏 —— 于是「识别用 A 家、对话用 B 家」
        // 的用户在自己那一栏里**找不到填密钥的地方**。
        // 真机反馈原话：「语音识别和语音合成没有看到可以填 key 的地方」。
        Spacer(Modifier.height(4.dp))
        ProviderKeyField(
            providerId = asrSelection.providerId,
            savedApiKey = savedAsrApiKey,
            storageAvailable = storageAvailable,
            apiKeyOptional = asrSelection.spec.apiKeyOptional,
            apiKeyUrl = asrSelection.spec.apiKeyUrl,
            statusRes = statusRes,
            statusTag = ASR_STATUS_TAG,
            fieldTag = ASR_API_KEY_FIELD_TAG,
            saveTag = ASR_SAVE_API_KEY_TAG,
            onSaveApiKey = onSaveAsrApiKey,
            onClearApiKey = onClearAsrApiKey,
            onOpenKeyPage = onOpenDocs,
        )
    }

    // 高级：覆盖转写地址与模型
    var advanced by rememberSaveable { mutableStateOf(false) }
    TextButton(
        onClick = { advanced = !advanced },
        modifier = Modifier.testTag(ASR_ADVANCED_TOGGLE_TAG),
    ) {
        Text(
            if (advanced) {
                stringResource(R.string.settings_ai_advanced_collapse)
            } else {
                stringResource(R.string.settings_asr_advanced)
            },
        )
    }
    // 覆盖项是**会一直留着**的，而它藏在这个折叠区块里。
    // 不提示的话，用户过几天会对着「明明选了这家却连不上」发懵 ——
    // 而真正的原因是他自己改过地址，且忘了。
    if (asrSelection.customized) {
        CustomizedHint()
    }
    if (advanced) {
        var endpointDraft by rememberSaveable(asrSelection.providerId) {
            mutableStateOf(asrSelection.endpointOverride.orEmpty())
        }
        var modelDraft by rememberSaveable(asrSelection.providerId) {
            mutableStateOf(asrSelection.modelOverride.orEmpty())
        }
        OutlinedTextField(
            value = endpointDraft,
            onValueChange = { endpointDraft = it },
            singleLine = true,
            label = { Text(stringResource(R.string.settings_asr_endpoint_label)) },
            placeholder = {
                Text(asrSelection.spec.endpoint ?: stringResource(R.string.settings_ai_override_placeholder_default))
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag(ASR_ENDPOINT_FIELD_TAG),
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = modelDraft,
            onValueChange = { modelDraft = it },
            singleLine = true,
            label = { Text(stringResource(R.string.settings_asr_model_label)) },
            placeholder = { Text(asrSelection.spec.defaultModel) },
            modifier = Modifier
                .fillMaxWidth()
                .testTag(ASR_MODEL_FIELD_TAG),
        )
        ModelSuggestions(
            models = asrSelection.spec.models,
            onPick = { modelDraft = it },
            tag = ASR_MODEL_SUGGESTIONS_TAG,
        )
        Spacer(Modifier.height(6.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = {
                    onAsrEndpointChange(endpointDraft)
                    onAsrModelChange(modelDraft)
                },
                modifier = Modifier.testTag(ASR_SAVE_OVERRIDE_TAG),
            ) {
                Text(stringResource(R.string.settings_ai_save))
            }
            TextButton(
                onClick = {
                    endpointDraft = ""
                    modelDraft = ""
                    onAsrEndpointChange("")
                    onAsrModelChange("")
                },
            ) {
                Text(stringResource(R.string.settings_ai_restore_defaults))
            }
            DocsButton(docs = asrSelection.spec.docs, onOpenDocs = onOpenDocs)
        }
    }
}

/** 服务商下拉。11 家选项用下拉比一排 chip 合适得多。 */
@Composable
private fun ProviderPicker(
    selection: AiProviderSelection,
    onSelectProvider: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }

    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.testTag(PROVIDER_PICKER_TAG),
        ) {
            Text(selection.spec.label)
        }

        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            LlmProviderCatalog.all.forEach { spec ->
                DropdownMenuItem(
                    text = { Text(spec.label) },
                    onClick = {
                        onSelectProvider(spec.id)
                        expanded = false
                    },
                )
            }
        }
    }
}

/**
 * 供应商密钥输入栏 —— **三栏共用**（对话 / 语音识别 / 语音合成）。
 *
 * ## 为什么抽出来
 *
 * 它原来只长在「AI 供应商」那一栏里，而语音识别与语音合成那两栏
 * **只有一行状态字**（「和上面同一家，密钥已共用」）——
 * 用户在自己那一栏里**找不到填密钥的地方**。
 *
 * 真机反馈原话：「语音识别和语音合成没有看到可以填 key 的地方」。
 * 而它们完全可以是不同的供应商（对话用 DeepSeek、语音用 SiliconFlow），
 * 那时用户只能回上去改对话供应商 —— 而那会把对话也一起改掉。
 *
 * ## 状态行由调用方算
 *
 * 三栏的状态分支**不一样**（语音识别那栏要处理「本机识别」和模型状态），
 * 所以这里收一个算好的 [statusRes]，而不是自己判断。
 * 分支矩阵分别由 `llmApiKeyStatusRes` / `asrStatusRes` / `ttsStatusRes` 守着。
 *
 * ## 密钥不回显
 *
 * 输入框永远是空的，上面只用一行状态说明「已保存 / 还没填」。
 * 切供应商再切回来时，突然出现一串密钥既没必要也更危险
 * （旁边站着人就能看到）。输入框默认遮蔽，带一个「显示」开关供核对。
 */
@Composable
internal fun ProviderKeyField(
    /** 用来给输入框草稿做 key —— 换供应商时要清空草稿。 */
    providerId: String,
    savedApiKey: String?,
    storageAvailable: Boolean,
    apiKeyOptional: Boolean,
    apiKeyUrl: String,
    /** 调用方算好的状态行文案。 */
    @StringRes statusRes: Int,
    statusTag: String,
    fieldTag: String,
    saveTag: String,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onOpenKeyPage: (String) -> Unit,
) {
    // 输入框用本地草稿：保存是显式动作。
    // 直接双向绑定的话，用户每敲一个字符都会写一次加密存储（那是磁盘 I/O）。
    var draft by rememberSaveable(providerId) { mutableStateOf("") }
    var visible by rememberSaveable { mutableStateOf(false) }

    Text(
        text = stringResource(R.string.settings_ai_api_key),
        style = MaterialTheme.typography.labelLarge,
    )

    // 状态行：明确告诉用户「现在到底配好了没」。
    //
    // ⚠️ 带 testTag 是必需的，不是可选的：三栏**共用同一批文案**
    // （「这一项不需要密钥」「这台设备上存不下来」），
    // 于是按文本找会同时命中两三个节点，测试直接失败 ——
    // 而失败信息（"found 2 nodes"）看起来像界面坏了，其实只是找法不对。
    Text(
        text = stringResource(statusRes),
        style = MaterialTheme.typography.bodySmall,
        color = if (savedApiKey != null) {
            MaterialTheme.colorScheme.primary
        } else if (!storageAvailable && !apiKeyOptional) {
            // 这不是「还没配」这个正常状态，是一个故障 —— 用 error 色。
            // ⚠️ 不需要密钥的那一家（自建服务）排除在外：存不下来对它没影响。
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier.testTag(statusTag),
    )

    Spacer(Modifier.height(6.dp))

    if (!apiKeyOptional || savedApiKey != null) {
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            singleLine = true,
            placeholder = { Text(stringResource(R.string.settings_ai_api_key_placeholder)) },
            visualTransformation = if (visible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                TextButton(onClick = { visible = !visible }) {
                    Text(if (visible) "隐藏" else "显示")
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag(fieldTag),
        )
    }

    Spacer(Modifier.height(6.dp))

    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = { onSaveApiKey(draft) },
            // 存不下来时禁用，而不是「能点但什么也不发生」。
            //
            // 两者对用户的区别：禁用的按钮 + 上面那两行解释，指向的是
            // 「这台设备不行」；能点的按钮则是「我点得不够用力」——
            // 而后者会让他反复点、反复重粘，最后以为 App 坏了。
            enabled = draft.isNotBlank() && storageAvailable,
            modifier = Modifier.testTag(saveTag),
        ) {
            Text(stringResource(R.string.settings_ai_api_key_save))
        }
        if (savedApiKey != null) {
            TextButton(onClick = onClearApiKey) {
                Text(stringResource(R.string.settings_ai_api_key_clear))
            }
        }
        if (apiKeyUrl.isNotBlank()) {
            TextButton(onClick = { onOpenKeyPage(apiKeyUrl) }) {
                Text(stringResource(R.string.settings_ai_api_key_get))
            }
        }
    }
}

/** 对话那一栏的密钥输入 —— 状态行走 [llmApiKeyStatusRes]。 */
@Composable
private fun ApiKeyField(
    selection: AiProviderSelection,
    savedApiKey: String?,
    storageAvailable: Boolean,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onOpenKeyPage: (String) -> Unit,
) = ProviderKeyField(
    providerId = selection.providerId,
    savedApiKey = savedApiKey,
    storageAvailable = storageAvailable,
    apiKeyOptional = selection.spec.apiKeyOptional,
    apiKeyUrl = selection.spec.apiKeyUrl,
    statusRes = llmApiKeyStatusRes(
        storageAvailable = storageAvailable,
        savedApiKey = savedApiKey,
        apiKeyOptional = selection.spec.apiKeyOptional,
    ),
    statusTag = LLM_KEY_STATUS_TAG,
    fieldTag = API_KEY_FIELD_TAG,
    saveTag = SAVE_API_KEY_TAG,
    onSaveApiKey = onSaveApiKey,
    onClearApiKey = onClearApiKey,
    onOpenKeyPage = onOpenKeyPage,
)

@Composable
private fun AdvancedOverride(
    selection: AiProviderSelection,
    onEndpointChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    onOpenDocs: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }

    TextButton(
        onClick = { expanded = !expanded },
        modifier = Modifier.testTag(ADVANCED_TOGGLE_TAG),
    ) {
        Text(
            if (expanded) {
                stringResource(R.string.settings_ai_advanced_collapse)
            } else {
                stringResource(R.string.settings_ai_advanced)
            },
        )
    }

    // 见 AsrProviderBlock 里同样的提示 —— 覆盖项会一直留着，而它藏在折叠区块里。
    if (selection.customized) {
        CustomizedHint()
    }

    if (!expanded) return

    var endpointDraft by rememberSaveable(selection.providerId) {
        mutableStateOf(selection.endpointOverride.orEmpty())
    }
    var modelDraft by rememberSaveable(selection.providerId) {
        mutableStateOf(selection.modelOverride.orEmpty())
    }

    OutlinedTextField(
        value = endpointDraft,
        onValueChange = { endpointDraft = it },
        singleLine = true,
        label = { Text(stringResource(R.string.settings_ai_endpoint)) },
        placeholder = { Text(selection.spec.endpoint ?: stringResource(R.string.settings_ai_override_placeholder_default)) },
        modifier = Modifier
            .fillMaxWidth()
            .testTag(ENDPOINT_FIELD_TAG),
    )
    Spacer(Modifier.height(6.dp))
    OutlinedTextField(
        value = modelDraft,
        onValueChange = { modelDraft = it },
        singleLine = true,
        label = { Text(stringResource(R.string.settings_ai_model)) },
        placeholder = { Text(selection.spec.defaultModel) },
        modifier = Modifier
            .fillMaxWidth()
            .testTag(MODEL_FIELD_TAG),
    )
    ModelSuggestions(
        models = selection.spec.models,
        onPick = { modelDraft = it },
        tag = MODEL_SUGGESTIONS_TAG,
    )

    Spacer(Modifier.height(6.dp))
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = {
                onEndpointChange(endpointDraft)
                onModelChange(modelDraft)
            },
            modifier = Modifier.testTag(SAVE_OVERRIDE_TAG),
        ) {
            Text(stringResource(R.string.settings_ai_save))
        }
        TextButton(
            onClick = {
                endpointDraft = ""
                modelDraft = ""
                onEndpointChange("")
                onModelChange("")
            },
        ) {
            Text(stringResource(R.string.settings_ai_restore_defaults))
        }
        DocsButton(docs = selection.spec.docs, onOpenDocs = onOpenDocs)
    }

    Text(
        text = stringResource(R.string.settings_ai_model_free_form),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * 「常用模型」快捷填入。
 *
 * ## 为什么要做这个
 *
 * 目录里的 `models` 一直有值，但**没有任何地方读它** —— 于是用户想换模型时
 * 只能自己敲（`whisper-large-v3-turbo`、`mistral-medium-3-5` 这种）。
 * 敲错的表现是请求返回 4xx，而报错信息指向的是「地址不合法」，方向完全错。
 *
 * 这是这个项目最反复出现的 bug 类：数据填好了、测试还断言了它的形状，
 * 唯独产品里没人用 —— 编译器不报警、运行时不报错，只是安静地少一个功能。
 *
 * ## 点一下只填进输入框，不直接保存
 *
 * 与密钥输入框同一条纪律：**保存是显式动作**。直接落盘的话，
 * 用户点错一个 chip 就改了配置，而他没有任何机会反悔。
 */
@Composable
internal fun ModelSuggestions(
    models: List<ProviderOption>,
    onPick: (String) -> Unit,
    tag: String,
) {
    if (models.isEmpty()) return

    Spacer(Modifier.height(6.dp))
    Text(
        text = stringResource(R.string.settings_ai_common_models),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag(tag),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        models.forEach { model ->
            AssistChip(
                onClick = { onPick(model.value) },
                label = { Text(model.label) },
            )
        }
    }
}

/**
 * 「接口文档」。
 *
 * 目录里的 `docs` 和 `models` 一样，一直是**填了没人读**。
 * 放在高级区块里是因为它正好是「要自己填地址 / 模型名」时最需要的东西 ——
 * 尤其是自建本地推理那一条：没有默认地址，用户必须知道
 * 「Ollama 的 OpenAI 兼容端点长什么样」才填得对。
 */
@Composable
internal fun DocsButton(docs: String, onOpenDocs: (String) -> Unit) {
    if (docs.isBlank()) return
    TextButton(onClick = { onOpenDocs(docs) }) {
        Text(stringResource(R.string.settings_ai_docs))
    }
}

/**
 * 「已自定义」。
 *
 * 覆盖项（地址 / 模型名）**会一直留着**，而它们藏在折叠的高级区块里。
 * 不提示的话，用户过几天会对着「明明选了这家却连不上」发懵 ——
 * 而真正的原因是他自己改过地址，且忘了。
 */
@Composable
internal fun CustomizedHint() {
    Text(
        text = stringResource(R.string.settings_ai_customized),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

// ---------------------------------------------------------------------------
// 状态行的分支选择
//
// 抽成纯函数是为了能在 JVM 上把**整个分支矩阵**钉住，而不是只测
// 「渲染出来的那一句」—— 用界面测试覆盖全部组合要写十几条用例，
// 而且每一条都得先滚到那个控件。这里返回的是字符串资源 id，
// 具体文案由界面测试负责（两边各管一件事）。
//
// 参数刻意都用「已经算好的事实」（布尔/枚举），不传 `AppSettings` 或
// `AiProviderSelection`：传进来之后这两个函数就得知道目录长什么样，
// 于是测试也要跟着构造目录 —— 那测的就不是分支了。
// ---------------------------------------------------------------------------

/**
 * 「API Key」那一栏的状态行该显示哪一句。
 *
 * ⚠️ 存储不可用的判断必须排在 `apiKeyOptional` 与最后的「还没填」**之前**。
 * 不可用时 `get()` 永远返回 null，所以一定会落到那两条分支上 ——
 * 而「还没填」是在告诉用户去填一个填不进去的东西。
 *
 * （和 `savedApiKey != null` 的先后无所谓：不可用时它必然是 null，
 * 两个条件不可能同时有意义。这里的顺序只是让读的人一眼看出优先级。）
 */
@StringRes
internal fun llmApiKeyStatusRes(
    storageAvailable: Boolean,
    savedApiKey: String?,
    apiKeyOptional: Boolean,
): Int = when {
    !storageAvailable -> R.string.settings_ai_key_storage_unavailable
    savedApiKey != null -> R.string.settings_ai_api_key_saved
    apiKeyOptional -> R.string.settings_ai_key_optional
    else -> R.string.settings_ai_api_key_missing
}

/**
 * 「语音识别」那一栏的状态行该显示哪一句。
 *
 * 本机识别排最前：那一条的说明与密钥无关，而它恰好也是唯一会出现
 * 「正在准备」和「装不上」两种情况的路。**存储不可用时它照常显示** ——
 * 本机识别不需要密钥，是这台设备上仍然可用的那条路。
 *
 * 存储不可用的判断同样必须在「还没填」之前，理由见 [llmApiKeyStatusRes]。
 */
@StringRes
internal fun asrStatusRes(
    isOnDevice: Boolean,
    deviceModelState: DeviceModelState,
    storageAvailable: Boolean,
    savedApiKey: Boolean,
    apiKeyOptional: Boolean,
): Int = when {
    isOnDevice -> when (deviceModelState) {
        DeviceModelState.PREPARING -> R.string.settings_asr_device_installing
        DeviceModelState.READY -> R.string.settings_asr_device_ready
        DeviceModelState.UNAVAILABLE -> R.string.settings_asr_device_missing
    }

    !storageAvailable -> R.string.settings_ai_key_storage_unavailable
    savedApiKey -> R.string.settings_asr_same_key
    apiKeyOptional -> R.string.settings_ai_key_optional
    else -> R.string.settings_asr_need_key
}

// ---------------------------------------------------------------------------
// 界面测试用的定位标记（定义在生产代码里、由测试 import，两边不可能写歪）
// ---------------------------------------------------------------------------

internal const val PROVIDER_PICKER_TAG = "settings_ai_provider_picker"
internal const val API_KEY_FIELD_TAG = "settings_ai_api_key_field"
internal const val LLM_KEY_STATUS_TAG = "settings_ai_key_status"
internal const val SAVE_API_KEY_TAG = "settings_ai_api_key_save"
internal const val KEY_STORAGE_WARNING_TAG = "settings_ai_key_storage_warning"
internal const val CLEAR_ALL_KEYS_TAG = "settings_ai_clear_all_keys"
internal const val ADVANCED_TOGGLE_TAG = "settings_ai_advanced_toggle"
internal const val ENDPOINT_FIELD_TAG = "settings_ai_endpoint_field"
internal const val MODEL_FIELD_TAG = "settings_ai_model_field"
internal const val MODEL_SUGGESTIONS_TAG = "settings_ai_model_suggestions"
internal const val SAVE_OVERRIDE_TAG = "settings_ai_override_save"
internal const val ASR_PROVIDER_PICKER_TAG = "settings_asr_provider_picker"
internal const val ASR_API_KEY_FIELD_TAG = "settings_asr_api_key_field"
internal const val ASR_SAVE_API_KEY_TAG = "settings_asr_api_key_save"
internal const val ASR_STATUS_TAG = "settings_asr_status"
internal const val ASR_ADVANCED_TOGGLE_TAG = "settings_asr_advanced_toggle"
internal const val ASR_ENDPOINT_FIELD_TAG = "settings_asr_endpoint_field"
internal const val ASR_MODEL_FIELD_TAG = "settings_asr_model_field"
internal const val ASR_MODEL_SUGGESTIONS_TAG = "settings_asr_model_suggestions"
internal const val ASR_SAVE_OVERRIDE_TAG = "settings_asr_override_save"
