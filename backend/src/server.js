/**
 * WebSocket 服务（方案 §38 / §107）。
 *
 * ```text
 * Android → 一个 WebSocket → 本服务 → ASR / LLM / TTS
 * ```
 *
 * 为什么不让 Android 直连多个 AI 服务（方案 §38）：
 * 换模型、换供应商、隐藏密钥、做日志、做限流、做成本控制 —— 全都会变成改客户端。
 */

import { WebSocketServer } from 'ws';
import { ConversationSession } from './session.js';
import { decode } from './protocol.js';

export function createServer({ asr, llm, tts, metrics, logger = console, path = '/ws' }) {
  const wss = new WebSocketServer({ noServer: true });

  wss.on('connection', (socket, request) => {
    const sessionId = extractSessionId(request) ?? `session_${Date.now().toString(36)}`;
    let binaryFrames = 0;

    const session = new ConversationSession({
      sessionId,
      transport: {
        sendText: (text) => {
          if (socket.readyState === socket.OPEN) socket.send(text);
        },
        sendBinary: (buffer) => {
          if (socket.readyState === socket.OPEN) socket.send(buffer, { binary: true });
        },
      },
      asr,
      llm,
      tts,
      logger,
      onMetrics: metrics ? (report) => metrics.ingest(report) : undefined,
    });

    logger.info?.(`连接建立 sessionId=${sessionId}`);

    socket.on('message', (data, isBinary) => {
      if (isBinary) {
        binaryFrames++;
        session.handleBinary(Buffer.isBuffer(data) ? data : Buffer.from(data));
        return;
      }

      const message = decode(data.toString());
      if (!message) {
        logger.warn?.('收到无法解析的消息，已忽略');
        return;
      }
      session.handleText(message);
    });

    socket.on('close', () => {
      session.close();
      logger.info?.(`连接关闭 sessionId=${sessionId} binaryFrames=${binaryFrames}`);
    });

    socket.on('error', (error) => {
      logger.warn?.(`socket 错误 sessionId=${sessionId}：${error.message}`);
    });
  });

  return {
    wss,
    path,
    handleUpgrade(request, socket, head) {
      wss.handleUpgrade(request, socket, head, (ws) => {
        wss.emit('connection', ws, request);
      });
    },
  };
}

/** 允许通过 `?sessionId=` 指定，便于后端把同一轮的日志串起来（方案 §41）。 */
function extractSessionId(request) {
  try {
    const url = new URL(request.url ?? '/', 'http://localhost');
    return url.searchParams.get('sessionId');
  } catch {
    return null;
  }
}
