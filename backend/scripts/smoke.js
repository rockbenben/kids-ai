/**
 * 协议冒烟测试（方案 §110 场景 A 的最小版本）。
 *
 * 用真实的 WebSocket 连接，按客户端的顺序走完一整轮：
 * ```text
 * session.start → audio.start → PCM → audio.end
 *               → speech.partial / speech.final
 *               → turn.completed → ai.decision / delta / done
 *               → tts.request → Binary PCM → tts.finished
 * ```
 *
 * 它验证的是**服务端真的在监听、协议真的对得上** ——
 * 单元测试用的是内存里的假 transport，测不出「端口没起来」「入口判断写错」这类问题。
 *
 * 用法：
 * ```bash
 * node src/index.js &        # 或 npm start
 * node scripts/smoke.js
 * ```
 */

import { WebSocket } from 'ws';

const URL = process.env.SMOKE_URL ?? 'ws://127.0.0.1:8080/ws?sessionId=smoke_test';
const TIMEOUT_MS = 15000;

/** 造一段 16kHz / mono / 16-bit 的「人声」（带能量，否则会被当成噪音）。 */
function pcm(ms, amplitude) {
  const samples = Math.round((ms / 1000) * 16000);
  const buffer = Buffer.alloc(samples * 2);
  for (let i = 0; i < samples; i++) {
    const value = Math.sin((2 * Math.PI * 300 * i) / 16000) * amplitude;
    buffer.writeInt16LE(Math.round(value * 32767), i * 2);
  }
  return buffer;
}

function main() {
  const ws = new WebSocket(URL);
  const received = [];
  let audioFrames = 0;
  let audioBytes = 0;
  let finished = false;

  const timer = setTimeout(() => {
    console.error('✗ 超时：链路没有走完');
    console.error('  已收到：', received.map((m) => m.type).join(' → '));
    process.exit(1);
  }, TIMEOUT_MS);

  const done = (code) => {
    if (finished) return;
    finished = true;
    clearTimeout(timer);

    console.log('');
    console.log('下行消息序列：');
    for (const message of received) {
      const action = message.action ? ` (${message.action})` : '';
      const text = message.text ? ` "${message.text}"` : '';
      console.log(`  ${message.type}${action}${text}`);
    }
    console.log('');
    console.log(`音频帧：${audioFrames} 块 / ${audioBytes} 字节`);

    const types = received.map((m) => m.type);
    const required = ['session.started', 'speech.final', 'ai.response.done', 'tts.finished'];
    const missing = required.filter((type) => !types.includes(type));

    if (missing.length > 0) {
      console.error(`✗ 缺少必要消息：${missing.join(', ')}`);
      process.exit(1);
    }
    if (audioBytes === 0) {
      console.error('✗ 没有收到任何音频');
      process.exit(1);
    }

    console.log('');
    console.log('✓ 整条链路走通');
    ws.close();
    setTimeout(() => process.exit(code), 100);
  };

  ws.on('open', () => {
    ws.send(JSON.stringify({ type: 'session.start', sessionId: 'smoke_test' }));
  });

  ws.on('error', (error) => {
    console.error(`✗ 连接失败：${error.message}`);
    console.error('  确认后端已经启动：npm start');
    process.exit(1);
  });

  ws.on('message', (data, isBinary) => {
    if (isBinary) {
      audioFrames++;
      audioBytes += data.length;
      return;
    }

    const message = JSON.parse(data.toString());
    received.push(message);

    switch (message.type) {
      case 'session.started':
        ws.send(
          JSON.stringify({
            type: 'audio.start',
            sessionId: 'smoke_test',
            seq: 1,
            sampleRateHz: 16000,
            channels: 1,
            encoding: 'pcm_s16le',
          }),
        );
        ws.send(pcm(600, 0.3), { binary: true });
        ws.send(JSON.stringify({ type: 'audio.end', sessionId: 'smoke_test', seq: 2 }));
        break;

      case 'speech.final':
        // 真实客户端在这一步会先跑 TurnDetector，确认说完了才发 turn.completed
        ws.send(
          JSON.stringify({
            type: 'turn.completed',
            sessionId: 'smoke_test',
            seq: 1,
            text: message.text,
            payload: { systemPrompt: '你是给 4~6 岁孩子聊天的伙伴。', turnId: 1 },
          }),
        );
        break;

      case 'ai.response.done':
        if (message.action === 'silent') {
          done(0);
          return;
        }
        ws.send(
          JSON.stringify({
            type: 'tts.request',
            sessionId: 'smoke_test',
            seq: 1,
            text: message.text,
            payload: { speechRate: 1.0 },
          }),
        );
        break;

      case 'tts.finished':
        // 模拟 barge-in：让服务端停下
        ws.send(JSON.stringify({ type: 'tts.stop', sessionId: 'smoke_test', seq: 1 }));
        done(0);
        break;

      default:
        break;
    }
  });
}

main();
