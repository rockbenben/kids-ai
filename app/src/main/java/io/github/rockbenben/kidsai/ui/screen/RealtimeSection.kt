package io.github.rockbenben.kidsai.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import io.github.rockbenben.kidsai.R
import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.realtime.RealtimeProviderCatalog
import io.github.rockbenben.kidsai.realtime.RealtimeSelection
import io.github.rockbenben.kidsai.realtime.toRealtimeSelection

internal const val REALTIME_TOGGLE_TAG = "settings_realtime_toggle"
internal const val REALTIME_PROVIDER_PICKER_TAG = "settings_realtime_provider_picker"
internal const val REALTIME_ENDPOINT_FIELD_TAG = "settings_realtime_endpoint"
internal const val REALTIME_MODEL_FIELD_TAG = "settings_realtime_model"
internal const val REALTIME_VOICE_FIELD_TAG = "settings_realtime_voice"
internal const val REALTIME_STATUS_TAG = "settings_realtime_status"
internal const val REALTIME_KEY_FIELD_TAG = "settings_realtime_api_key"
internal const val REALTIME_SAVE_KEY_TAG = "settings_realtime_api_key_save"

/**
 * 实时语音（全双工）那一栏。
 *
 * ## 这一栏为什么必须把代价写在脸上
 *
 * 它与另外三条路**不是并列关系，而是替代关系**：一条 WebSocket 同时干
 * 识别、对话、合成。而代价是三条实打实的：
 * ```text
 * 贵一个量级   按音频时长/token 计费，不是按次
 * 必须联网     没有离线降级（批式那条路有本机识别兜底）
 * 语音持续上传  批式是「整段上传」，实时是「持续流」
 * ```
 * 不说清楚的话，用户会以为「开个开关而已」，然后在账单和隐私上被惊到。
 *
 * ## 状态行是纯函数算的
 *
 * [realtimeStatusText] 单独抽出来 —— 分支组合有「地址有没有 / 密钥有没有 /
 * 这家要不要自己填地址」好几种，靠界面测试穷举不现实，
 * 而写错一两个分支的后果是**状态行在撒谎**。
 */
@Composable
internal fun RealtimeSection(
    settings: AppSettings,
    savedApiKey: String?,
    storageAvailable: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onProviderChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    onEndpointChange: (String) -> Unit,
    onVoiceChange: (String) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
) {
    // 与另外两栏同一个做法：自己拿 `rememberOpenUrl()`，
    // 而不是让调用方一路把回调传下来 —— 那样每加一栏就要在
    // SettingsScreen 与 AppNavigation 各加一个参数。
    val openUrl = rememberOpenUrl()
    val selection = settings.toRealtimeSelection()
    val spec = selection.spec

    Text(
        text = stringResource(R.string.settings_realtime_title),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(bottom = 8.dp),
    )

    Text(
        text = stringResource(R.string.settings_realtime_hint),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    Spacer(Modifier.height(8.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        Switch(
            checked = settings.realtimeEnabled,
            onCheckedChange = onEnabledChange,
            modifier = Modifier.testTag(REALTIME_TOGGLE_TAG),
        )
        Spacer(Modifier.height(0.dp))
        Text(
            text = stringResource(
                if (settings.realtimeEnabled) {
                    R.string.settings_realtime_on
                } else {
                    R.string.settings_realtime_off
                },
            ),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 12.dp),
        )
    }

    if (!settings.realtimeEnabled) return

    Spacer(Modifier.height(12.dp))

    // ---------------- 供应商 ----------------
    var expanded by rememberSaveable { mutableStateOf(false) }
    TextButton(
        onClick = { expanded = true },
        modifier = Modifier.testTag(REALTIME_PROVIDER_PICKER_TAG),
    ) {
        Text(spec.label)
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
        RealtimeProviderCatalog.all.forEach { item ->
            DropdownMenuItem(
                text = { Text(item.label) },
                onClick = {
                    onProviderChange(item.id)
                    expanded = false
                },
            )
        }
    }

    Spacer(Modifier.height(4.dp))

    // ---------------- 地址 ----------------
    //
    // ⚠️ 这一栏**总是显示**，不只是 Qwen 那种「必须自己填」的情况。
    // 只给需要的人显示的话，用 OpenAI 但走代理的用户就找不到地方改 ——
    // 而「走代理」在国内是常态。
    var endpointDraft by rememberSaveable(spec.id) {
        mutableStateOf(settings.realtimeEndpoint.orEmpty())
    }
    OutlinedTextField(
        value = endpointDraft,
        onValueChange = {
            endpointDraft = it
            onEndpointChange(it)
        },
        singleLine = true,
        label = { Text(stringResource(R.string.settings_realtime_endpoint_label)) },
        placeholder = {
            Text(spec.urlFor(selection.model) ?: stringResource(R.string.settings_realtime_endpoint_required))
        },
        supportingText = {
            if (spec.needsCustomUrl) {
                Text(stringResource(R.string.settings_realtime_endpoint_required))
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag(REALTIME_ENDPOINT_FIELD_TAG),
    )

    Spacer(Modifier.height(6.dp))

    // ---------------- 模型 ----------------
    var modelDraft by rememberSaveable(spec.id) { mutableStateOf(settings.realtimeModel.orEmpty()) }
    OutlinedTextField(
        value = modelDraft,
        onValueChange = {
            modelDraft = it
            onModelChange(it)
        },
        singleLine = true,
        label = { Text(stringResource(R.string.settings_realtime_model_label)) },
        placeholder = { Text(spec.defaultModel) },
        modifier = Modifier
            .fillMaxWidth()
            .testTag(REALTIME_MODEL_FIELD_TAG),
    )

    // 常用模型只是**便利**，不是白名单 —— 用户可以自己填。
    if (spec.models.isNotEmpty()) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            spec.models.forEach { option ->
                TextButton(onClick = { onModelChange(option.value) }) { Text(option.label) }
            }
        }
    }

    Spacer(Modifier.height(6.dp))

    // ---------------- 音色 ----------------
    var voiceDraft by rememberSaveable(spec.id) { mutableStateOf(settings.realtimeVoice.orEmpty()) }
    OutlinedTextField(
        value = voiceDraft,
        onValueChange = {
            voiceDraft = it
            onVoiceChange(it)
        },
        singleLine = true,
        label = { Text(stringResource(R.string.settings_realtime_voice_label)) },
        placeholder = {
            Text(
                spec.defaultVoice.ifBlank {
                    stringResource(R.string.settings_realtime_voice_default)
                },
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag(REALTIME_VOICE_FIELD_TAG),
    )

    Spacer(Modifier.height(8.dp))

    // ---------------- 密钥 ----------------
    ProviderKeyField(
        providerId = spec.id,
        savedApiKey = savedApiKey,
        storageAvailable = storageAvailable,
        apiKeyOptional = false,
        apiKeyUrl = spec.apiKeyUrl,
        statusRes = realtimeStatusRes(selection, savedApiKey),
        statusTag = REALTIME_STATUS_TAG,
        fieldTag = REALTIME_KEY_FIELD_TAG,
        saveTag = REALTIME_SAVE_KEY_TAG,
        onSaveApiKey = onSaveApiKey,
        onClearApiKey = onClearApiKey,
        onOpenKeyPage = openUrl,
    )

    Spacer(Modifier.height(12.dp))
    HorizontalDivider()
    Spacer(Modifier.height(12.dp))
}

/**
 * 实时那一栏的状态行。
 *
 * **纯函数**，单独测 —— 见 `RealtimeSectionTest`。
 */
internal fun realtimeStatusRes(
    selection: RealtimeSelection,
    savedApiKey: String?,
): Int = when {
    // 地址都没齐（Qwen 那种要自己填的）—— 先说这个，
    // 因为填了密钥也连不上，而用户会以为是密钥的问题。
    !selection.isConfigured -> R.string.settings_realtime_need_url
    savedApiKey == null -> R.string.settings_realtime_need_key
    else -> R.string.settings_realtime_ready
}
