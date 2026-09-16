package io.github.rockbenben.kidsai.network

import io.github.rockbenben.kidsai.conversation.SessionMetricsReport
import io.github.rockbenben.kidsai.conversation.SessionMetricsReporter
import io.github.rockbenben.kidsai.util.Logger
import io.github.rockbenben.kidsai.util.Time

/**
 * 把会话指标上报给自建 Backend（方案 §58）。
 *
 * 三条约束：
 *
 * 1. **不阻塞对话**。上报是「尽力而为」：连接不可用就丢掉，不重试、不排队。
 *    指标丢一次无所谓，孩子等不到回应才是问题。
 * 2. **不抛异常**。任何失败只记日志（方案 §84）。
 * 3. **不含用户内容**。见 [SessionMetricsReport]。
 *
 * 时序上要注意：必须**在 WebSocket 关闭之前**调用。
 * 引擎在 stopInternal 里会先上报再关连接，顺序反了就永远发不出去 ——
 * 而且不会有任何报错，只是「指标一直是空的」。
 */
class RemoteMetricsReporter(
    private val client: WebSocketClient,
) : SessionMetricsReporter {

    override fun report(report: SessionMetricsReport) {
        try {
            if (client.state.value != NetworkState.CONNECTED) {
                Logger.d(TAG) { "连接不可用，跳过本次指标上报" }
                return
            }

            val sent = client.send(
                WsCodec.metricsReport(
                    sessionId = report.sessionId,
                    durationMs = report.durationMs,
                    turns = report.turns,
                    vadFrames = report.vadFrames,
                    metrics = report.metrics,
                    timestampMs = Time.wallClockMs(),
                ),
            )

            if (sent) {
                Logger.i(TAG) {
                    "已上报会话指标：时长 ${report.durationMs}ms，" +
                        "${report.turns} 轮，" +
                        "打断 ${report.metrics.bargeInCount} 次，" +
                        "抢话率 ${"%.0f".format(report.metrics.falseTurnEndRate * 100)}%"
                }
            } else {
                Logger.d(TAG) { "指标上报未发出（连接已关闭）" }
            }
        } catch (t: Throwable) {
            // 上报失败绝不能影响对话
            Logger.w(TAG, t) { "指标上报失败，已忽略" }
        }
    }

    private companion object {
        const val TAG = "MetricsReporter"
    }
}
