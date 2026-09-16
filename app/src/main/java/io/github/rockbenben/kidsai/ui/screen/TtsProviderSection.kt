package io.github.rockbenben.kidsai.ui.screen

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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import io.github.rockbenben.kidsai.R
import io.github.rockbenben.kidsai.ai.provider.TtsProviderCatalog
import io.github.rockbenben.kidsai.tts.TtsProviderSelection

/**
 * 设置页的「语音合成」区块。
 *
 * ## 为什么要有这一块
 *
 * 在这一块之前，云端语音**只有自建后端一条路**。用户填了自己的密钥、
 * 对话和识别都走了云端，唯独说话还是本机那台机械音 ——
 * 而设置页里找不到任何解释，他只能得出「这个 App 的语音就是这样的」。
 *
 * 现在这里能选供应商：选好之后 AI 说的话由厂商合成，
 * 比本机系统 TTS 自然得多，也快得多（本机要整段合成完才出声）。
 *
 * ## 默认「跟随对话供应商」
 *
 * [TtsProviderSelection] 的供应商默认跟「AI 供应商」那一栏走。
 * 这件事**必须写出来**：不说的话，用户看到这里已经选好了会以为
 * 是自己什么时候点过，或者怀疑是不是选错了。
 *
 * ## 音色为什么在这里而不是「语音设置」里
 *
 * 音色名是**供应商各自的名字空间**：SiliconFlow 是
 * `FunAudioLLM/CosyVoice2-0.5B:alex`，OpenAI 是 `marin`。
 * 放在供应商选择旁边，用户才能看出这两件事是连着的 ——
 * 换个供应商，音色得跟着重选。
 */
@Composable
internal fun TtsProviderBlock(
    selection: TtsProviderSelection,
    savedApiKey: String?,
    storageAvailable: Boolean,
    /** 语音合成选的是不是和「AI 供应商」同一家（决定状态行怎么写）。 */
    sameAsLlmProvider: Boolean,
    onSelectProvider: (String) -> Unit,
    /** 给**语音合成那一家**存密钥。见 `ProviderKeyField` 的说明。 */
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onEndpointChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    onVoiceChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val openUrl = rememberOpenUrl()
    val spec = selection.spec

    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.settings_tts_provider),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        Text(
            text = stringResource(R.string.settings_tts_provider_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))

        // ---------------- 供应商 ----------------
        var expanded by rememberSaveable { mutableStateOf(false) }
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.testTag(TTS_PROVIDER_PICKER_TAG),
            ) {
                Text(spec.label)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                TtsProviderCatalog.all.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.label) },
                        onClick = {
                            onSelectProvider(option.id)
                            expanded = false
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(4.dp))

        // ---------------- 密钥 ----------------
        //
        // ⚠️ 这里以前只显示一行状态字（「和上面同一家，密钥已共用」），
        // 输入框只在「AI 供应商」那一栏 —— 于是「语音用 A 家、对话用 B 家」
        // 的用户在自己那一栏里**找不到填密钥的地方**。
        // 真机反馈原话：「语音识别和语音合成没有看到可以填 key 的地方」。
        //
        // 分支选择抽成纯函数（[ttsStatusRes]）：这里的组合有 2×2×2×2 种，
        // 靠界面测试穷举不现实，而写错一两个分支的后果是「状态行在撒谎」。
        ProviderKeyField(
            providerId = selection.providerId,
            savedApiKey = savedApiKey,
            storageAvailable = storageAvailable,
            apiKeyOptional = spec.apiKeyOptional,
            apiKeyUrl = spec.apiKeyUrl,
            statusRes = ttsStatusRes(
                storageAvailable = storageAvailable,
                savedApiKey = savedApiKey != null,
                apiKeyOptional = spec.apiKeyOptional,
                sameAsLlmProvider = sameAsLlmProvider,
            ),
            statusTag = TTS_STATUS_TAG,
            fieldTag = TTS_API_KEY_FIELD_TAG,
            saveTag = TTS_SAVE_API_KEY_TAG,
            onSaveApiKey = onSaveApiKey,
            onClearApiKey = onClearApiKey,
            onOpenKeyPage = openUrl,
        )

        // ---------------- 音色 ----------------
        //
        // 选中即时生效（不像地址/模型名那样要先点「保存」）：
        // 这是一排有选中态的 chip，点一下就能看见结果，
        // 再套一层「保存」反而会让人以为没生效。
        if (spec.voices.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.settings_tts_voice),
                style = MaterialTheme.typography.labelLarge,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .testTag(TTS_VOICE_SUGGESTIONS_TAG),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val current = selection.voice
                spec.voices.forEach { voice ->
                    FilterChip(
                        selected = current == voice.value,
                        onClick = { onVoiceChange(voice.value) },
                        label = { Text(voice.label) },
                    )
                }
            }
            Text(
                text = stringResource(R.string.settings_tts_voice_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ---------------- 高级：覆盖默认值 ----------------
        var advanced by rememberSaveable { mutableStateOf(false) }
        TextButton(
            onClick = { advanced = !advanced },
            modifier = Modifier.testTag(TTS_ADVANCED_TOGGLE_TAG),
        ) {
            Text(
                if (advanced) {
                    stringResource(R.string.settings_ai_advanced_collapse)
                } else {
                    stringResource(R.string.settings_tts_advanced)
                },
            )
        }
        // 覆盖项是**会一直留着**的，而它藏在这个折叠区块里。
        // 不提示的话，用户过几天会对着「明明选了这家却连不上」发懵 ——
        // 而真正的原因是他自己改过地址，且忘了。
        if (selection.customized) {
            CustomizedHint()
        }

        if (advanced) {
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
                label = { Text(stringResource(R.string.settings_tts_endpoint_label)) },
                placeholder = {
                    Text(spec.endpoint ?: stringResource(R.string.settings_ai_override_placeholder_default))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(TTS_ENDPOINT_FIELD_TAG),
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = modelDraft,
                onValueChange = { modelDraft = it },
                singleLine = true,
                label = { Text(stringResource(R.string.settings_tts_model_label)) },
                placeholder = { Text(spec.defaultModel) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(TTS_MODEL_FIELD_TAG),
            )
            ModelSuggestions(
                models = spec.models,
                onPick = { modelDraft = it },
                tag = TTS_MODEL_SUGGESTIONS_TAG,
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
                    modifier = Modifier.testTag(TTS_SAVE_OVERRIDE_TAG),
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
                DocsButton(docs = spec.docs, onOpenDocs = openUrl)
            }
        }
    }
}

/**
 * 「语音合成」那一栏的状态行该显示哪一句。
 *
 * 四条事实、五个分支：
 *
 * ```text
 * 密钥存不下来（且这家必须要密钥） → 说清这台设备不行
 * 密钥已填 + 和对话同一家          → 说「共用」—— 否则用户会去同一个网站再申请一个
 * 密钥已填 + 和对话不同家          → 说「这家填过」
 * 不需要密钥（自建）               → 说「不需要」
 * 其余                            → 说「还没填」，并给出**可执行的下一步**
 * ```
 *
 * 「存不下来」必须排在「还没填」**之前**：不可用时 `get()` 永远返回 null，
 * 所以一定会落到最后一条上 —— 而「还没填」是在告诉用户去填一个填不进去的东西。
 *
 * ## 与 [asrStatusRes] 有一处**刻意不同**
 *
 * 那边的「存不下来」是无条件优先的，这里多了 `&& !apiKeyOptional`。
 * 理由是「不需要密钥」这件事对两边含义不同：
 * ```text
 * ASR 的自建 Whisper —— 用户看到「不需要密钥」之后多半会去试别家云端，而那里同样存不下来
 * TTS 的自建服务     —— 它本来就完全不碰密钥，存不下来对它没有任何影响
 * ```
 * 无条件报「存不下来」会让后者以为自己这条路坏了，而它其实是好的。
 */
@StringRes
internal fun ttsStatusRes(
    storageAvailable: Boolean,
    savedApiKey: Boolean,
    apiKeyOptional: Boolean,
    sameAsLlmProvider: Boolean,
): Int = when {
    !storageAvailable && !apiKeyOptional -> R.string.settings_ai_key_storage_unavailable
    savedApiKey && sameAsLlmProvider -> R.string.settings_asr_same_key
    savedApiKey -> R.string.settings_tts_key_saved
    apiKeyOptional -> R.string.settings_ai_key_optional
    else -> R.string.settings_tts_need_key
}

// ---------------------------------------------------------------------------
// 界面测试用的定位标记（定义在生产代码里、由测试 import，两边不可能写歪）
// ---------------------------------------------------------------------------

internal const val TTS_PROVIDER_PICKER_TAG = "settings_tts_provider_picker"
internal const val TTS_API_KEY_FIELD_TAG = "settings_tts_api_key_field"
internal const val TTS_SAVE_API_KEY_TAG = "settings_tts_api_key_save"
internal const val TTS_STATUS_TAG = "settings_tts_status"
internal const val TTS_VOICE_SUGGESTIONS_TAG = "settings_tts_voice_suggestions"
internal const val TTS_ADVANCED_TOGGLE_TAG = "settings_tts_advanced_toggle"
internal const val TTS_ENDPOINT_FIELD_TAG = "settings_tts_endpoint_field"
internal const val TTS_MODEL_FIELD_TAG = "settings_tts_model_field"
internal const val TTS_MODEL_SUGGESTIONS_TAG = "settings_tts_model_suggestions"
internal const val TTS_SAVE_OVERRIDE_TAG = "settings_tts_override_save"
