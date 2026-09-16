package io.github.rockbenben.kidsai.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.rockbenben.kidsai.R
import io.github.rockbenben.kidsai.ai.ChatMessage
import io.github.rockbenben.kidsai.ai.Role
import io.github.rockbenben.kidsai.conversation.ConversationDebugState
import io.github.rockbenben.kidsai.conversation.ConversationState
import io.github.rockbenben.kidsai.conversation.currentText
import io.github.rockbenben.kidsai.conversation.statusTextRes
import io.github.rockbenben.kidsai.ui.component.ConversationStatusIndicator
import io.github.rockbenben.kidsai.ui.component.DebugPanel

/**
 * 对话页（方案 §50）。
 *
 * 只做三件事：显示状态、显示**刚才聊了什么**、提供一个结束入口。
 * 所有「是否录音 / 是否该回复 / 是否该播放」的判断都在 ConversationEngine 里，
 * 这个文件里没有任何音频 API（方案 §94.8）。
 *
 * 关于对话记录：它**只在内存里**，会话结束就清空（方案 §55 / §56）。
 * 页面上也写明了这一点 —— 家长应该知道屏幕上这些东西不会被留下来。
 */
@Composable
fun ConversationScreen(
    state: ConversationState,
    transcript: List<ChatMessage>,
    /**
     * 降级提示。**只有这一条是常驻界面要看的**，所以单独给一个参数 ——
     * 见 [ConversationViewModel.degradations] 里「为什么不能直接吃整个调试状态」。
     */
    degradations: List<String>,
    /**
     * 完整调试状态。**只在 [showDebugPanel] 为 true 时才会被读** ——
     * 调用方应当**按需订阅**（关着面板时给一个常量），否则每帧遥测都会
     * 让这个界面重组，进而拖慢音频消费端、导致丢块。
     */
    debugState: ConversationDebugState,
    showDebugPanel: Boolean,
    onStopChat: () -> Unit,
    onInterrupt: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(modifier = modifier.fillMaxSize()) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(20.dp))

            Text(
                text = stringResource(R.string.conversation_title),
                style = MaterialTheme.typography.titleLarge,
            )

            Spacer(Modifier.height(20.dp))

            ConversationStatusIndicator(state = state)

            Spacer(Modifier.height(12.dp))

            Text(
                text = stringResource(state.statusTextRes()),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(8.dp))

            // 正在说的话：孩子说话时显示 partial，AI 说话时显示回复文本
            Text(
                text = state.currentText?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.conversation_hint_interruptible),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            )

            if (state is ConversationState.Error) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = state.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }

            // 降级提示。
            //
            // 放在显眼位置而不是只塞进调试面板：用户遇到「我说话它不理我」时，
            // 最需要的就是一句「为什么」—— 否则只能猜是 App 坏了。
            //
            // ⚠️ 这里吃的是**窄流**（`degradations`），不是整个 [debugState]。
            // 原因见 [ConversationViewModel.degradations]：整个调试状态**每 32ms
            // 就变一次**（VAD 遥测），而它带 `List`、Compose 判它不稳定 →
            // 拿它当参数的界面不可跳过 → 横幅所在的整个页面每帧重组 →
            // 音频消费端跟不上生产端 → **丢块**（孩子说的话漏字）。
            if (degradations.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                DegradationBanner(degradations)
            }

            Spacer(Modifier.height(16.dp))

            TranscriptSection(
                transcript = transcript,
                modifier = Modifier.weight(1f),
            )

            if (showDebugPanel) {
                Spacer(Modifier.height(12.dp))
                DebugPanel(debug = debugState)

                Spacer(Modifier.height(8.dp))

                // 手动打断入口。真机上靠说话就能触发 barge-in，
                // 这个按钮是为了在没法出声的场合也能验证打断路径。
                TextButton(onClick = onInterrupt) {
                    Text(stringResource(R.string.conversation_manual_interrupt))
                }
            }

            Button(
                onClick = onStopChat,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
            ) {
                Text(
                    text = stringResource(R.string.conversation_stop_chat),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

/**
 * 降级提示横幅。
 *
 * 内容是「本该怎样 / 实际怎样 / 怎么修」，不是一句笼统的「出错了」。
 */
@Composable
private fun DegradationBanner(degradations: List<String>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = stringResource(R.string.conversation_degraded_title),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
        Spacer(Modifier.height(4.dp))
        degradations.forEach { item ->
            Text(
                text = "· $item",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
}

/**
 * 对话记录。
 *
 * 用 LazyColumn + 自动滚到底部：孩子说完一句，最新的那条应该在视野里 ——
 * 否则他会以为「我说的话没被听到」。
 */
@Composable
private fun TranscriptSection(
    transcript: List<ChatMessage>,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()

    LaunchedEffect(transcript.size) {
        if (transcript.isNotEmpty()) {
            listState.animateScrollToItem(transcript.lastIndex)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.conversation_transcript_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = stringResource(R.string.conversation_transcript_cleared),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (transcript.isEmpty()) {
            Text(
                text = stringResource(R.string.conversation_transcript_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
            return@Column
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(transcript) { message ->
                TranscriptRow(message = message)
            }
        }
    }
}

/** 一条对话。孩子的靠左、AI 的靠右，一眼能分清谁说的。 */
@Composable
private fun TranscriptRow(message: ChatMessage) {
    val fromChild = message.role == Role.CHILD

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (fromChild) Arrangement.Start else Arrangement.End,
    ) {
        Column(
            horizontalAlignment = if (fromChild) Alignment.Start else Alignment.End,
            modifier = Modifier.fillMaxWidth(0.85f),
        ) {
            Text(
                text = stringResource(
                    if (fromChild) R.string.conversation_speaker_child
                    else R.string.conversation_speaker_ai,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(2.dp))

            Text(
                text = message.text,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (fromChild) FontWeight.Normal else FontWeight.Medium,
                modifier = Modifier
                    .background(
                        color = if (fromChild) {
                            MaterialTheme.colorScheme.surfaceVariant
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        shape = RoundedCornerShape(12.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}
