package io.github.rockbenben.kidsai.ui.component

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.rockbenben.kidsai.BuildConfig
import io.github.rockbenben.kidsai.conversation.ConversationDebugState

/**
 * 调试面板（方案 §86）。
 *
 * 只在开发者主动打开时显示。
 *
 * 关于隐私（方案 §56）：日志里永远只写「文本长度」，
 * 但这里会显示 partial / final 文本 —— 因为方案 §86 与 §97 都明确要求调试面板能看到它，
 * 而且它只存在于内存和屏幕上，不会被写入日志、不会被上传。
 */
@Composable
fun DebugPanel(
    debug: ConversationDebugState,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Conversation Debug",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            DebugRow("state", debug.state::class.simpleName ?: "-")
            DebugRow("audio", "${debug.audioFormat} · ${debug.chunkMs}ms/chunk")
            // 麦克风那三个设备相关的事实。见 `ConversationDebugState.audioSource` 的说明 ——
            // 「AI 说话时老被打断」和「识别质量差一点」都先要看这几行。
            DebugRow("mic source", debug.audioSource.ifBlank { "-" })
            DebugRow(
                "echo cancel",
                when {
                    debug.audioSource.isBlank() -> "-"
                    debug.audioEchoCancelled -> "on"
                    else -> "off ← AI 可能被自己的声音打断"
                },
            )
            DebugRow(
                "mic rate",
                if (debug.audioActualSampleRateHz > 0) {
                    "${debug.audioActualSampleRateHz}Hz" +
                        if (debug.audioActualSampleRateHz != 16_000) "（已重采样）" else ""
                } else {
                    "-"
                },
            )
            DebugRow("input level", "${debug.inputLevelPercent}%")

            LinearProgressIndicator(
                progress = { debug.inputLevelPercent / 100f },
                modifier = Modifier.fillMaxWidth(),
            )

            DebugRow("dropped chunks", debug.droppedChunks.toString())

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // ---------------- VAD（方案 §86 的 VAD 一栏）----------------
            DebugRow("vad provider", debug.vadProvider.ifBlank { "-" })
            DebugRow("vad", debug.vadSummary)
            DebugRow("vad confidence", "%.3f".format(debug.vadConfidence))
            DebugRow("vad frames", debug.vadFrames.toString())
            DebugRow("vad segment", if (debug.vadSegmentActive) "ACTIVE" else "idle")
            if (debug.vadSegmentActive) {
                DebugRow("silence in segment", "${debug.vadSilenceMs}ms")
            }

            LinearProgressIndicator(
                progress = { debug.vadConfidence.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // ---------------- 实时语音（全双工那条路）----------------
            //
            // 只在实时模式下显示。它替代的是下面 VAD / ASR / 回合判定 / 合成四栏 ——
            // 那四件事在实时模式下**都在服务端**，客户端一件都没做。
            // 不显示的话，用户会看着下面一屏空字段以为「坏了」。
            if (debug.realtimeProvider.isNotBlank()) {
                DebugRow("realtime", debug.realtimeProvider)
                DebugRow("connection", debug.audioMode)
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            }

            // ---------------- ASR（方案 §86 / §97 的 ASR 一栏）----------------
            DebugRow("asr provider", debug.asrProvider.ifBlank { "-" })
            DebugRow("asr state", debug.asrState.ifBlank { "-" })
            DebugRow("asr results", debug.asrResults.toString())
            DebugRow("asr audio sent", "${debug.asrAudioBytesSent / 1024} KB")
            // 置信度可能是 null（这条路给不出）—— 显示成「-」而不是 0.000：
            // 一个编出来的数字会被当成测量结果。
            DebugRow("asr confidence", debug.asrConfidence?.let { "%.3f".format(it) } ?: "-")
            if (debug.asrLatencyMs > 0) {
                DebugRow("asr latency", "${debug.asrLatencyMs}ms")
            }

            TextBlock(label = "partial", text = debug.asrPartialText)
            TextBlock(label = "final", text = debug.asrFinalText)

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // ---------------- TURN（方案 §86 的 TURN 一栏，项目最核心的判断）----------------
            DebugRow("turn decision", debug.turnDecision.ifBlank { "-" })
            DebugRow("turn reason", debug.turnReason.ifBlank { "-" })
            DebugRow("silence", "${debug.turnSilenceMs}ms")
            DebugRow("wait timeout", "${debug.turnEffectiveTimeoutMs}ms")
            if (debug.turnLongestContinuationPauseMs > 0) {
                DebugRow("longest mid-pause", "${debug.turnLongestContinuationPauseMs}ms")
            }
            DebugRow(
                "semantic",
                if (debug.turnSemanticComplete) "COMPLETE" else "incomplete",
            )
            DebugRow("semantic conf", "%.2f".format(debug.turnSemanticConfidence))
            if (debug.turnSemanticReason.isNotBlank()) {
                TextBlock(label = "semantic reason", text = debug.turnSemanticReason)
            }
            DebugRow("turns completed", debug.turnCompletedCount.toString())
            // 「有人说话」的轮数（噪声/咳嗽不算）。它是「说了话却没识别出内容」
            // 那条告警的分母 —— 与上一行**故意不同**，因为一声咳嗽不该算「说话」。
            DebugRow("turns with speech", debug.turnsExpectingSpeech.toString())

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // ---------------- Response Decision（方案 §86 的 LLM 一栏）----------------
            DebugRow("llm provider", debug.chatProvider.ifBlank { "-" })
            // 这一轮送给模型的上下文规模。方案 §32 要求「不要无限发送聊天历史」，
            // 而那句要求能不能成立，只有看得见 `messages=` 才知道 ——
            // 它一直是 0 的话，说明历史根本没接上（「AI 怎么不记得我们刚聊的」）。
            // `summary=none` 是当前的正常值：长期摘要还没实现。
            DebugRow("context", debug.chatContext.ifBlank { "-" })
            DebugRow("action", debug.chatAction.ifBlank { "-" })
            DebugRow("outcome", debug.chatOutcome.ifBlank { "-" })
            // 「孩子说完 → AI 开口」这条链上的一段。以前没有这一行，
            // 「感觉要等」就只能猜是哪一段慢 —— 见 chatLatencyMs 的说明。
            DebugRow(
                "llm latency",
                if (debug.chatLatencyMs > 0) "${debug.chatLatencyMs}ms" else "-",
            )
            // 孩子真正感知到的那一段 —— 第一句多久到位。见
            // `chatFirstSentenceMs` 的说明：流式优化生效了没有，只看这一行。
            DebugRow(
                "llm 首句",
                if (debug.chatFirstSentenceMs >= 0) "${debug.chatFirstSentenceMs}ms" else "-",
            )
            DebugRow("turns decided", debug.chatTurns.toString())
            // 「AI 没理我」有三种原因，界面上长得一模一样：
            // SILENT（它决定不说）、声音分类拦下（咳嗽/噪音）、压根没走到决策。
            // 不看这一行只能猜。分类器判错时（孩子说了话却被当成噪音）
            // 这也是唯一的入口 —— 见 ConversationDebugState.speechClass 的说明。
            DebugRow("speech", debug.speechClass.ifBlank { "-" })
            if (debug.speechClassReason.isNotBlank()) {
                DebugRow("speech why", debug.speechClassReason)
            }
            TextBlock(
                label = "ai text",
                text = debug.chatText ?: if (debug.chatAction == "SILENT") "（本轮不回复）" else null,
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // ---------------- TTS（方案 §86 的 TTS 一栏）----------------
            DebugRow("tts provider", debug.ttsProvider.ifBlank { "-" })
            // 「这一轮实际用了谁」。它和上面那行在降级时不一致 ——
            // 而那个不一致正是「我配了云端怎么还是机械音」的唯一线索。
            DebugRow("tts used", debug.ttsProviderUsed.ifBlank { "-" })
            DebugRow("tts state", debug.ttsState.ifBlank { "-" })
            DebugRow("audio mode", debug.audioMode.ifBlank { "-" })
            DebugRow("turns spoken", debug.ttsTurns.toString())
            if (debug.ttsFirstAudioMs > 0) {
                DebugRow("first audio", "${debug.ttsFirstAudioMs}ms（目标 < 700ms）")
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            DebugRow("events processed", debug.eventsProcessed.toString())

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // ---------------- 会话质量指标（方案 §58 / §59 / §102）----------------
            // 这三个数字比「ASR 准确率」更能说明产品好不好用
            DebugRow(
                "barge-in latency",
                if (debug.metrics.bargeInCount == 0L) {
                    "-"
                } else {
                    "${debug.metrics.lastBargeInLatencyMs}ms" +
                        if (debug.metrics.bargeInWithinBudget) " ✓" else " ✗"
                },
            )
            DebugRow(
                "barge-in budget",
                "${debug.metrics.bargeInBudgetMs}ms · ${debug.metrics.bargeInCount} 次",
            )
            // 伪双工（2026-09-18）。这两行回答的是「AI 到底为什么停 / 为什么不停」——
            // 判据是**孩子说了什么**，而不是「说了多久」。
            // 没有它们的话，「它又被打断了」和「它不理我」都只能靠猜：
            // ```text
            // barge-in last   PENDING / INTERRUPT / IGNORE + 依据
            // barge-in ignored  被挡下来的插话次数（AI 没有停）
            // ```
            // ⚠️ `IGNORE` 是**正常结果**，不是故障 —— 见 BargeInJudge 的类注释。
            DebugRow(
                "barge-in last",
                if (debug.bargeInDecision.isBlank()) {
                    "-"
                } else {
                    "${debug.bargeInDecision} · 忽略 ${debug.ignoredBargeInCount} 次"
                },
            )
            if (debug.bargeInReason.isNotBlank()) {
                DebugRow("barge-in why", debug.bargeInReason)
            }
            DebugRow(
                "speech → response",
                if (debug.metrics.responseLatencySamples == 0L) {
                    "-"
                } else {
                    "${debug.metrics.lastSpeechToResponseMs}ms（目标 < 2000ms）"
                },
            )
            DebugRow(
                "false turn end",
                "%.0f%% (${debug.metrics.interruptedTurns}/${debug.metrics.spokenTurns})"
                    .format(debug.metrics.falseTurnEndRate * 100),
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // 当前生效的设置。设置页改了之后这里必须跟着变 ——
            // 否则「改了没用」这种问题只能靠猜。
            DebugRow("wait timeout", "${debug.settingsWaitMs}ms")
            DebugRow("speech rate", debug.settingsSpeechRate.toString())
            DebugRow("age group", debug.settingsAgeGroup.ifBlank { "-" })
            DebugRow("response length", debug.settingsResponseLength.ifBlank { "-" })
            DebugRow("save history", debug.settingsSaveHistory.toString())

            debug.lastError?.let { DebugRow("last error", it) }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // 一键把这一整屏压成一段文本复制走。
            //
            // 真机上的问题都发生在**别人的手机上**，而让他把上面四十多行手打出来
            // 不现实 —— 实测对方能给出的往往只有一句「有很多音频片段被丢失了」。
            //
            // 报告里**不含孩子的原话**（只给长度），见 [diagnosticsReport] 的说明。
            val context = LocalContext.current
            TextButton(
                onClick = {
                    val report = diagnosticsReport(debug, appVersion())
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                        as? ClipboardManager
                    if (clipboard == null) {
                        Toast.makeText(
                            context,
                            "这台设备上没有剪贴板服务，复制不了",
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        clipboard.setPrimaryClip(
                            ClipData.newPlainText("kidsai-diagnostics", report),
                        )
                        Toast.makeText(
                            context,
                            "已复制（不含孩子说的原话）",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
                modifier = Modifier.testTag(COPY_DIAGNOSTICS_TAG),
            ) {
                Text("复制诊断信息")
            }
            Text(
                text = "不含孩子说的原话 —— 只给长度。贴出来排查用。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 复制诊断信息那个按钮的定位标记（界面测试用）。 */
internal const val COPY_DIAGNOSTICS_TAG = "debug_copy_diagnostics"

/**
 * 版本号。
 *
 * 直接读 [BuildConfig] 的编译期常量 —— 它一定存在（`app/build.gradle.kts` 里
 * 显式写了 `versionName`）。为空只可能是构建配置被改坏了，那时给一个
 * 显式可见的占位，而不是让报告里出现一行空白。
 */
private fun appVersion(): String =
    "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})".ifBlank { "unknown" }

@Composable
private fun DebugRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 识别文本可能比较长，单独用一块左对齐、可换行的区域显示，
 * 而不是塞进 [DebugRow] 的右侧（那里会挤成一团）。
 */
@Composable
private fun TextBlock(label: String, text: String?) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = text.orEmpty().ifBlank { "—" },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// ---------------------------------------------------------------------------
// 一键复制诊断
// ---------------------------------------------------------------------------

/**
 * 把调试状态压成一段**可以贴出来**的文本。
 *
 * ## 为什么要有它
 *
 * 真机上的问题（丢音频、识别不出、AI 被打断）都发生在**别人的手机上**，
 * 排查只能靠对方把现象说清楚。而「说清楚」很难：这个面板有四十多行，
 * 手打既慢又容易漏 —— 实测对方能给出的往往只有一句「有很多音频片段被丢失了」。
 *
 * ## ⚠️ 隐私：孩子的原话**不进**这份报告
 *
 * 面板上显示 partial / final 文本是刻意的（方案 §86：本机、临时、只在你眼前）。
 * 但复制出去贴进聊天窗口是另一回事 —— 它会**离开这台设备**。
 * 所以这里只给**长度**，不给内容（方案 §7 / §56）。
 * 这条有测试钉住（`诊断报告不含孩子说的原话，只给长度`）。
 */
internal fun diagnosticsReport(
    debug: ConversationDebugState,
    appVersion: String,
): String = buildString {
    fun line(label: String, value: String?) {
        append(label.padEnd(14))
        append(value.orEmpty().ifBlank { "-" })
        append('\n')
    }

    fun textLength(label: String, text: String?) {
        line(label, if (text.isNullOrBlank()) "-" else "${text.length} 字（内容不外传）")
    }

    appendLine("=== AI 小伙伴 · 诊断信息 ===")
    line("版本", appVersion)
    // 这一行是「他跑的是哪条路」的唯一线索 —— 批式与实时的优化方向完全相反。
    if (debug.realtimeProvider.isNotBlank()) {
        line("实时模式", debug.realtimeProvider)
    }
    line("state", debug.state::class.simpleName)
    line("音频格式", "${debug.audioFormat} · ${debug.chunkMs}ms/块")
    // 诊断报告里**必须有**这三条：设备相关的值只有用户那边看得到，
    // 而这份报告就是他把信息交出来的方式。缺了它们，
    // 「AI 老是被自己打断」这类问题在开发机上永远复现不了。
    line("麦克风音源", debug.audioSource.ifBlank { "-" })
    line(
        "回声消除",
        when {
            debug.audioSource.isBlank() -> "-"
            debug.audioEchoCancelled -> "on"
            else -> "off（AI 可能被自己的声音打断）"
        },
    )
    line(
        "实际采样率",
        if (debug.audioActualSampleRateHz > 0) "${debug.audioActualSampleRateHz}Hz" else "-",
    )
    line("丢块", "${debug.droppedChunks} 块（约 ${debug.droppedChunks * debug.chunkMs}ms）")
    line("事件数", debug.eventsProcessed.toString())
    debug.lastError?.let { line("最后错误", it) }
    appendLine()

    appendLine("-- VAD --")
    line("provider", debug.vadProvider)
    line("摘要", debug.vadSummary)
    line("confidence", "%.3f".format(debug.vadConfidence))
    line("帧数", debug.vadFrames.toString())
    line("段活跃", debug.vadSegmentActive.toString())
    line("段内静音", "${debug.vadSilenceMs}ms")
    appendLine()

    appendLine("-- 识别 --")
    line("provider", debug.asrProvider)
    line("state", debug.asrState)
    line("结果数", debug.asrResults.toString())
    line("置信度", debug.asrConfidence?.let { "%.3f".format(it) } ?: "-（这条路给不出）")
    line("延迟", if (debug.asrLatencyMs > 0) "${debug.asrLatencyMs}ms" else "-")
    line("已送音频", "${debug.asrAudioBytesSent / 1024} KB")
    textLength("partial", debug.asrPartialText)
    textLength("final", debug.asrFinalText)
    appendLine()

    appendLine("-- 轮次判定 --")
    line("decision", debug.turnDecision)
    line("reason", debug.turnReason)
    line("静音", "${debug.turnSilenceMs}ms")
    line("等待上限", "${debug.turnEffectiveTimeoutMs}ms")
    line("最长中途停顿", "${debug.turnLongestContinuationPauseMs}ms")
    line("语义完整", "${debug.turnSemanticComplete}（%.2f）".format(debug.turnSemanticConfidence))
    line("完成轮数", debug.turnCompletedCount.toString())
    line("有人说话的轮数", debug.turnsExpectingSpeech.toString())
    appendLine()

    appendLine("-- 打断与伪双工 --")
    line("最近一次判定", debug.bargeInDecision.ifBlank { "-" })
    line("依据", debug.bargeInReason.ifBlank { "-" })
    line("被忽略的插话", debug.ignoredBargeInCount.toString())
    line("真打断", debug.metrics.bargeInCount.toString())
    line(
        "打断延迟",
        if (debug.metrics.bargeInCount == 0L) {
            "-"
        } else {
            "${debug.metrics.lastBargeInLatencyMs}ms / 预算 ${debug.metrics.bargeInBudgetMs}ms"
        },
    )
    appendLine()

    appendLine("-- AI --")
    line("provider", debug.chatProvider)
    line("上下文", debug.chatContext)
    line("action", debug.chatAction)
    line("outcome", debug.chatOutcome)
    line("LLM 往返", if (debug.chatLatencyMs > 0) "${debug.chatLatencyMs}ms" else "-")
    line("LLM 首句", if (debug.chatFirstSentenceMs >= 0) "${debug.chatFirstSentenceMs}ms" else "-")
    line("turns decided", debug.chatTurns.toString())
    // 声音分类（方案 §16）。「AI 没理我」的第三种原因 —— 见 DebugPanel 里
    // 那一段的说明。诊断报告里也要有，否则用户复制过来的信息里恰好缺这一条。
    line("声音分类", debug.speechClass)
    line("分类依据", debug.speechClassReason)
    textLength("回复文本", debug.chatText)
    appendLine()

    appendLine("-- 语音合成 --")
    line("provider", debug.ttsProvider)
    // 与上面那行不同：那是装配时的候选清单，这是**这一轮真的用了谁**。
    // 降级时两者不一致，而那个不一致就是「配了云端怎么还是机械音」的答案。
    line("本轮实际用的", debug.ttsProviderUsed)
    line("state", debug.ttsState)
    line("首块延迟", if (debug.ttsFirstAudioMs > 0) "${debug.ttsFirstAudioMs}ms" else "-")
    line("播放轮数", debug.ttsTurns.toString())
    line("audio mode", debug.audioMode)
    appendLine()

    appendLine("-- 降级提示 --")
    if (debug.degradations.isEmpty()) {
        appendLine("（无）")
    } else {
        debug.degradations.forEach { appendLine("· $it") }
    }
}
