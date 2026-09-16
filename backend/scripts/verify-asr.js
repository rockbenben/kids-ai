/**
 * 真实 ASR 路径的端到端验证。
 *
 * 单元测试用的是被替换掉的 `fetch`，它测不出「服务端真的把 WAV 发对了」。
 * 这个脚本用一个**本地假转写服务**顶替真实供应商，把整条链路真跑一遍：
 * ```text
 * WebSocket 客户端 → 后端 → 本地假转写接口（校验收到的 WAV）→ 后端 → speech.final
 * ```
 *
 * 它回答的是两个单元测试回答不了的问题：
 * ```text
 * 1. 没有真实密钥的情况下，OpenAI 兼容转写这条路真的能走通吗？
 * 2. 客户端声明 48kHz 时，服务端真的按 48kHz 写 WAV 头了吗？
 *    （写错的话接口不报错，只是识别出乱码 —— 从日志里完全看不出来）
 * ```
 *
 * 用法：
 * ```bash
 * node scripts/verify-asr.js
 * ```
 * 不需要任何密钥，也不联网。
 */

import http from 'node:http';
import { WebSocket } from 'ws';

import { buildProviders } from '../src/index.js';
import { createServer } from '../src/server.js';

/** 假转写服务会返回这句话，最后要断言它原样出现在 speech.final 里。 */
const FAKE_TRANSCRIPT = '今天我和小狗去公园玩了';

const CLIENT_SAMPLE_RATE = 48000; // 故意不用 16000，好验证格式有没有被透传

function pcm(ms, amplitude, sampleRateHz = CLIENT_SAMPLE_RATE) {
  const samples = Math.round((ms / 1000) * sampleRateHz);
  const buffer = Buffer.alloc(samples * 2);
  for (let i = 0; i < samples; i++) {
    const value = Math.sin((2 * Math.PI * 300 * i) / sampleRateHz) * amplitude;
    buffer.writeInt16LE(Math.round(value * 32767), i * 2);
  }
  return buffer;
}

function listen(server, port = 0) {
  return new Promise((resolve) => {
    server.listen(port, '127.0.0.1', () => resolve(server.address().port));
  });
}

/** 假转写服务：记录收到的每一次请求，原样检查上传的 WAV。 */
function startFakeAsr() {
  const requests = [];

  const server = http.createServer((request, response) => {
    const chunks = [];
    request.on('data', (chunk) => chunks.push(chunk));
    request.on('end', () => {
      const body = Buffer.concat(chunks);

      // 把 WAV 头解析出来 —— 这才是这个脚本存在的意义
      const wavOffset = body.indexOf('RIFF');
      const wav = wavOffset >= 0 ? body.subarray(wavOffset) : Buffer.alloc(0);
      requests.push({
        url: request.url,
        authorization: request.headers.authorization,
        contentType: request.headers['content-type'] ?? '',
        bodyBytes: body.length,
        isWav: wav.length >= 44 && wav.toString('ascii', 0, 4) === 'RIFF' && wav.toString('ascii', 8, 12) === 'WAVE',
        sampleRateHz: wav.length >= 44 ? wav.readUInt32LE(24) : null,
        channels: wav.length >= 44 ? wav.readUInt16LE(22) : null,
        bitsPerSample: wav.length >= 44 ? wav.readUInt16LE(34) : null,
        dataBytes: wav.length >= 44 ? wav.readUInt32LE(40) : null,
        hasModelField: body.includes(Buffer.from('name="model"')),
      });

      response.writeHead(200, { 'content-type': 'application/json' });
      response.end(JSON.stringify({ text: FAKE_TRANSCRIPT }));
    });
  });

  return { server, requests };
}

const failures = [];
function check(condition, label) {
  if (condition) {
    console.log(`  ✓ ${label}`);
  } else {
    console.log(`  ✗ ${label}`);
    failures.push(label);
  }
}

async function main() {
  const fake = startFakeAsr();
  const asrPort = await listen(fake.server);

  // ---- 装配：只配 ASR，其它保持 mock -------------------------------------
  const env = {
    ASR_PROVIDER: 'custom',
    ASR_BASE_URL: `http://127.0.0.1:${asrPort}/v1/audio/transcriptions`,
    ASR_MODEL: 'whisper-1',
  };
  const { asr, llm, tts, degradations } = buildProviders({
    real: false,
    env,
    logger: { info: () => {}, warn: () => {} },
  });

  console.log('');
  console.log('装配结果：');
  console.log(`  ASR  ${asr.name}`);
  console.log(`  LLM  ${llm.name}`);
  console.log(`  TTS  ${tts.name}`);
  console.log('');
  console.log('检查项：');

  check(asr.name.startsWith('openai-compat:'), '配了 ASR_BASE_URL 后用的是真实 ASR，不是 mock');
  check(
    !degradations.some((d) => d.includes('ASR')),
    'ASR 不出现在降级列表里',
  );

  // ---- 起后端，连一条真实 WebSocket --------------------------------------
  const wsServer = createServer({
    asr,
    llm,
    tts,
    logger: { info: () => {}, warn: () => {} },
    path: '/ws',
  });

  const httpServer = http.createServer((request, response) => {
    response.writeHead(404);
    response.end();
  });
  httpServer.on('upgrade', (request, socket, head) => {
    wsServer.handleUpgrade(request, socket, head);
  });
  const wsPort = await listen(httpServer);

  const received = [];
  const speechFinal = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('超时：没等到 speech.final')), 10000);
    const socket = new WebSocket(`ws://127.0.0.1:${wsPort}/ws?sessionId=verify_asr`);

    socket.on('open', () => {
      socket.send(JSON.stringify({ type: 'session.start', sessionId: 'verify_asr' }));
    });

    socket.on('message', (data, isBinary) => {
      if (isBinary) return;
      const message = JSON.parse(data.toString());
      received.push(message);

      if (message.type === 'session.started') {
        // 声明 48kHz —— 服务端必须按这个值写 WAV 头
        socket.send(
          JSON.stringify({
            type: 'audio.start',
            sessionId: 'verify_asr',
            seq: 1,
            sampleRateHz: CLIENT_SAMPLE_RATE,
            channels: 1,
            encoding: 'pcm_s16le',
          }),
        );
        socket.send(pcm(800, 0.3), { binary: true });
        socket.send(JSON.stringify({ type: 'audio.end', sessionId: 'verify_asr', seq: 2 }));
      }

      if (message.type === 'speech.final') {
        clearTimeout(timer);
        socket.close();
        resolve(message);
      }
    });

    socket.on('error', (error) => {
      clearTimeout(timer);
      reject(error);
    });
  });

  // ---- 断言 ---------------------------------------------------------------
  check(speechFinal.text === FAKE_TRANSCRIPT, `speech.final 的文本来自转写接口：「${speechFinal.text}」`);

  const withText = received.filter((m) => m.type === 'speech.partial' || m.type === 'speech.final');
  check(withText.length > 0, '识别结果真的下发到了客户端');

  const startedAt = received.findIndex((m) => m.type === 'speech.started');
  const finalAt = received.findIndex((m) => m.type === 'speech.final');
  check(startedAt >= 0 && startedAt < finalAt, 'speech.started 在 speech.final 之前');

  check(fake.requests.length === 1, `转写接口被调用了 1 次（实际 ${fake.requests.length} 次）`);

  const request = fake.requests[0];
  if (request) {
    console.log('');
    console.log('转写请求：');
    console.log(`  URL           ${request.url}`);
    console.log(`  Content-Type  ${request.contentType.split(';')[0]}`);
    console.log(`  请求体        ${request.bodyBytes} 字节`);
    console.log(`  WAV 头        ${request.isWav ? '合法' : '非法'} / ${request.sampleRateHz}Hz / ${request.channels}ch / ${request.bitsPerSample}bit`);
    console.log('');
    check(request.contentType.startsWith('multipart/form-data'), '用的是 multipart 上传（转写接口的标准形态）');
    check(request.isWav, '上传的是合法的 WAV 文件（不是裸 PCM）');
    check(
      request.sampleRateHz === CLIENT_SAMPLE_RATE,
      `WAV 头里的采样率是客户端声明的 ${CLIENT_SAMPLE_RATE}Hz，不是写死的 16000Hz`,
    );
    check(request.channels === 1, '单声道');
    check(request.bitsPerSample === 16, '16-bit');
    check(request.hasModelField, '请求里带了 model 字段');
    // 800ms @ 48kHz / 16-bit / 单声道 = 48000 × 0.8 × 2 = 76800 字节
    const expectedDataBytes = Math.round((800 / 1000) * CLIENT_SAMPLE_RATE) * 2;
    check(
      request.dataBytes === expectedDataBytes,
      `data 块长度与「800ms @ ${CLIENT_SAMPLE_RATE}Hz」相符（期望 ${expectedDataBytes}，实际 ${request.dataBytes}）`,
    );
  }

  // ---- 收尾 ---------------------------------------------------------------
  httpServer.close();
  fake.server.close();

  console.log('');
  if (failures.length > 0) {
    console.error(`✗ ${failures.length} 项检查未通过`);
    process.exit(1);
  }
  console.log('✓ 真实 ASR 路径端到端走通（未使用任何密钥）');
  process.exit(0);
}

main().catch((error) => {
  console.error(`✗ ${error.message}`);
  process.exit(1);
});
