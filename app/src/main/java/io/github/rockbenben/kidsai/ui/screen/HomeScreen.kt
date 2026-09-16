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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rockbenben.kidsai.R
import io.github.rockbenben.kidsai.asr.device.DeviceModelState

/**
 * 首页（方案 §49）。
 *
 * 极简：标题 + 表情 + 状态 + 一个主按钮 + 设置入口。
 * 第一版不要在这里堆任何功能入口。
 *
 * @param waitingForModel 端侧模型还在准备中，先别让开始 —— 见 [shouldWaitForModel]
 */
@Composable
fun HomeScreen(
    onStartChat: () -> Unit,
    onOpenSettings: () -> Unit,
    waitingForModel: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Scaffold(modifier = modifier.fillMaxSize()) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = stringResource(R.string.home_title),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(24.dp))

            Text(text = "🤖", fontSize = 88.sp)

            Spacer(Modifier.height(24.dp))

            Text(
                text = stringResource(R.string.home_waiting),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(48.dp))

            Button(
                onClick = onStartChat,
                // 模型还在解压时先别让开始：那一刻路由是 NONE，
                // 孩子说什么都不会有反应 —— 而这是用户装好 App 后的**第一次**尝试，
                // 正是最容易被劝退的时候。
                enabled = !waitingForModel,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(HOME_START_TAG),
            ) {
                Text(
                    text = stringResource(R.string.home_start_chat),
                    style = MaterialTheme.typography.labelLarge,
                )
            }

            if (waitingForModel) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.home_preparing_model),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag(HOME_PREPARING_TAG),
                )
            }

            Spacer(Modifier.height(12.dp))

            TextButton(onClick = onOpenSettings) {
                Text(stringResource(R.string.home_settings))
            }
        }
    }
}

/**
 * 首页的「开始聊天」要不要先等端侧模型准备好。
 *
 * ## 为什么值得为几秒钟加这么一段逻辑
 *
 * 模型解压（44MB → 66MB）要几秒，而它在 App 启动时就开始了。
 * 用户从看到首页到点「开始」完全可能不到这几秒 —— 那时
 * `AsrRouting` 判定的是 `NONE`，整场对话**一个字都不会有**。
 *
 * 而这个时机最糟糕：用户刚装好 App，第一次试，得到的是「没反应」。
 *
 * ## 为什么只挡 PREPARING，而且必须能过期
 *
 * ```text
 * READY        没什么好等的
 * UNAVAILABLE  等也没用 —— 必须让他进去，进去之后横幅会说清楚为什么识别不了
 * PREPARING    只有这一种值得等
 * ```
 *
 * [waitExpired] 是**必需的**，不是保险：万一解压卡住（磁盘满、assets 异常），
 * 状态会永远停在 PREPARING，首页就变成一个点不动的页面 ——
 * 那比「第一次没有识别」严重得多。
 *
 * 抽成纯函数是为了能被测试覆盖：这几行的分支组合不多，但每一条都对应
 * 一种用户可见的后果。
 */
internal fun shouldWaitForModel(
    onDeviceSelected: Boolean,
    modelState: DeviceModelState,
    waitExpired: Boolean,
): Boolean = onDeviceSelected &&
    modelState == DeviceModelState.PREPARING &&
    !waitExpired

// ---------------------------------------------------------------------------
// 界面测试用的定位标记（定义在生产代码里、由测试 import，两边不可能写歪）
// ---------------------------------------------------------------------------

internal const val HOME_START_TAG = "home_start_chat"
internal const val HOME_PREPARING_TAG = "home_preparing_model"
