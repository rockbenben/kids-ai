package io.github.rockbenben.kidsai.ui.component

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import io.github.rockbenben.kidsai.conversation.ConversationState

/**
 * 会话状态指示器（方案 §49 / §50）。
 *
 * 只表达「现在是什么状态」，不展示任何技术细节。
 */
@Composable
fun ConversationStatusIndicator(
    state: ConversationState,
    modifier: Modifier = Modifier,
) {
    val color = state.indicatorColor()
    val transition = rememberInfiniteTransition(label = "statePulse")
    val pulse by transition.animateFloat(
        initialValue = 0.9f,
        targetValue = 1.18f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "statePulseScale",
    )

    Box(
        modifier = modifier.size(160.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(150.dp)
                .scale(pulse)
                .alpha(0.18f)
                .background(color, CircleShape),
        )
        Box(
            modifier = Modifier
                .size(92.dp)
                .background(color, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = state.emoji(),
                fontSize = 38.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun ConversationState.indicatorColor(): Color = when (this) {
    ConversationState.Idle -> MaterialTheme.colorScheme.surfaceVariant
    ConversationState.Starting -> MaterialTheme.colorScheme.tertiary
    ConversationState.Listening -> MaterialTheme.colorScheme.primary
    is ConversationState.ChildSpeaking -> MaterialTheme.colorScheme.secondary
    is ConversationState.WaitingForContinuation -> MaterialTheme.colorScheme.secondary
    is ConversationState.Thinking -> MaterialTheme.colorScheme.tertiary
    is ConversationState.PreparingResponse -> MaterialTheme.colorScheme.tertiary
    is ConversationState.Speaking -> MaterialTheme.colorScheme.primary
    is ConversationState.Error -> MaterialTheme.colorScheme.error
}

private fun ConversationState.emoji(): String = when (this) {
    ConversationState.Idle -> "🤖"
    ConversationState.Starting -> "⏳"
    ConversationState.Listening -> "👂"
    is ConversationState.ChildSpeaking -> "🙂"
    is ConversationState.WaitingForContinuation -> "🤔"
    is ConversationState.Thinking -> "💭"
    is ConversationState.PreparingResponse -> "💭"
    is ConversationState.Speaking -> "🗣️"
    is ConversationState.Error -> "😥"
}
