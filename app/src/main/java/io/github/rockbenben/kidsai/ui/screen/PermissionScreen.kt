package io.github.rockbenben.kidsai.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rockbenben.kidsai.R

/**
 * 权限引导页（方案 §48）。
 *
 * 文案刻意面向家长，而不是孩子：
 * ```text
 * 欢迎来到 AI 小伙伴
 * 为了能够听到你说话，需要使用麦克风。
 * [开始设置]
 * ```
 * 拒绝后给出明确出路，**不要不停弹权限窗口**。
 */
@Composable
fun PermissionScreen(
    granted: Boolean,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
    onGranted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var requestedOnce by remember { mutableStateOf(false) }

    LaunchedEffect(granted) {
        if (granted) onGranted()
    }

    Scaffold(modifier = modifier.fillMaxSize()) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(text = "🎤", fontSize = 72.sp)

            Spacer(Modifier.height(24.dp))

            Text(
                text = stringResource(R.string.permission_title),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(16.dp))

            Text(
                text = stringResource(R.string.permission_rationale),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )

            if (requestedOnce && !granted) {
                Spacer(Modifier.height(20.dp))
                Text(
                    text = stringResource(R.string.permission_denied),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }

            Spacer(Modifier.height(40.dp))

            Button(
                onClick = {
                    requestedOnce = true
                    onRequest()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(
                        if (requestedOnce && !granted) R.string.permission_retry
                        else R.string.permission_primary_action,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                )
            }

            if (requestedOnce && !granted) {
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onOpenSettings) {
                    Text(stringResource(R.string.permission_open_settings))
                }
            }
        }
    }
}
