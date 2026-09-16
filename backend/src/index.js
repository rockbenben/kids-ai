/**
 * 入口：按配置装配 Provider，起 WebSocket 服务。
 *
 * 默认全部用 **mock** —— 不配任何密钥就能跑通整条链路：
 * ```bash
 * npm start
 * ```
 * 客户端构建时加 `-Pkidsai.serverUrl=ws://<你的局域网 IP>:8080/ws` 即可连上。
 *
 * 接真实供应商时通过环境变量切换，**密钥只留在服务端**（方案 §45）：
 * ```bash
 * LLM_API_KEY=... TTS_API_KEY=... TTS_ENDPOINT=... npm start -- --real
 * ```
 */

import http from 'node:http';
import { pathToFileURL } from 'node:url';
import { createServer } from './server.js';
import { MetricsAggregator } from './metrics.js';
import { asrCatalogSummary, catalogSummary, resolveAsrProvider } from './providers/catalog.js';
import { MockAsrProvider, OpenAiCompatibleAsrProvider } from './providers/asr.js';
import { MockLlmProvider, OpenAiCompatibleLlmProvider } from './providers/llm.js';
import { MockTtsProvider, HttpPcmTtsProvider } from './providers/tts.js';

const PORT = Number(process.env.PORT ?? 8080);
const HOST = process.env.HOST ?? '0.0.0.0';
const WS_PATH = process.env.WS_PATH ?? '/ws';

export function buildProviders({ real = false, env = process.env, logger = console } = {}) {
  // ---- ASR ----------------------------------------------------------------
  // 没有 ASR 就没有对话：孩子说的话根本进不来，后面的 LLM 再强也没用。
  // 所以这一项**不依赖 --real**，只要配了就用真的。
  const asrConfig = resolveAsrProvider(env);
  const realAsr = new OpenAiCompatibleAsrProvider({
    apiKey: asrConfig.apiKey,
    endpoint: asrConfig.endpoint,
    model: asrConfig.model,
    language: env.ASR_LANGUAGE ?? 'zh',
    logger,
  });
  const asr = asrConfig.available && realAsr.available ? realAsr : new MockAsrProvider();

  // ---- LLM / TTS ----------------------------------------------------------
  const realLlm = new OpenAiCompatibleLlmProvider({ env });
  const realTts = new HttpPcmTtsProvider({ env });

  const llm = real && realLlm.available ? realLlm : new MockLlmProvider();
  const tts = real && realTts.available ? realTts : new MockTtsProvider();

  /**
   * 每一处降级的原因。
   *
   * 这些必须是**能直接看到的** —— 「为什么没用真模型」如果只能靠猜，
   * 排查成本会非常高，而且很容易被误判成「代码有问题」。
   *
   * 顺序按对体验的影响排：ASR 在最前面，因为它是「AI 有没有反应」的根因。
   */
  const degradations = [];
  if (!asrConfig.available) {
    degradations.push(
      `ASR 降级为 mock（AI 会答非所问，因为它听到的是固定台词）：${asrConfig.reason}`,
    );
  }
  if (!real) {
    degradations.push('未加 --real，LLM/TTS 使用 mock（离线可跑，但不是真 AI）');
  } else {
    if (!realLlm.available) degradations.push(`LLM 降级为 mock：${realLlm.unavailableReason}`);
    if (!realTts.available) degradations.push('TTS 降级为 mock：未配置 TTS_API_KEY / TTS_ENDPOINT');
  }

  return { asr, llm, tts, degradations };
}

/**
 * `/health` 的响应体。
 *
 * 抽成函数是为了能被测试钉住 —— **客户端依赖这里的字段名**：
 * ```text
 * asr           客户端靠它判断「后端是不是在跑 mock」（是的话屏幕上的文字
 *               是固定台词，不是孩子说的话）
 * degradations  客户端把每一条显示在对话页的横幅上
 * ```
 *
 * 改字段名不会报错，只会让客户端**静默**丢掉这些信息 ——
 * 而丢掉之后的表现就是用户最熟悉的那句「识别不对，但不知道哪不对」。
 */
export function buildHealthResponse({ asr, llm, tts, wsPath, degradations }) {
  return {
    ok: true,
    asr,
    llm,
    tts,
    wsPath,
    /** 每一处降级的原因。为空表示全部按预期工作。 */
    degradations,
  };
}

function main() {
  const real = process.argv.includes('--real');
  const { asr, llm, tts, degradations } = buildProviders({ real });
  const metrics = new MetricsAggregator();

  const server = http.createServer((request, response) => {
    // 一个极简的健康检查，方便确认客户端连的是不是这里
    if (request.url === '/health') {
      response.writeHead(200, { 'content-type': 'application/json' });
      response.end(
        JSON.stringify(buildHealthResponse({ asr: asr.name, llm: llm.name, tts: tts.name, wsPath: WS_PATH, degradations })),
      );
      return;
    }
    // 质量指标（方案 §58 / §59）。
    // 只返回聚合后的数字 —— 服务端根本没有存过用户内容，所以这里也不可能有。
    if (request.url === '/metrics') {
      response.writeHead(200, { 'content-type': 'application/json' });
      response.end(JSON.stringify(metrics.summary(), null, 2));
      return;
    }

    // 可选的 AI 供应商目录（**不含任何密钥**），方便配置时查看
    if (request.url === '/catalog') {
      response.writeHead(200, { 'content-type': 'application/json' });
      response.end(
        JSON.stringify({ llm: catalogSummary(), asr: asrCatalogSummary() }, null, 2),
      );
      return;
    }

    response.writeHead(404);
    response.end();
  });

  const wsServer = createServer({ asr, llm, tts, metrics, path: WS_PATH });

  server.on('upgrade', (request, socket, head) => {
    const url = new URL(request.url ?? '/', 'http://localhost');
    if (url.pathname !== WS_PATH) {
      socket.destroy();
      return;
    }
    wsServer.handleUpgrade(request, socket, head);
  });

  server.listen(PORT, HOST, () => {
    console.log('儿童 AI 语音聊天 · 参考 Backend');
    console.log(`  监听      ws://${HOST}:${PORT}${WS_PATH}`);
    console.log(`  健康检查  http://${HOST}:${PORT}/health`);
    console.log(`  ASR       ${asr.name}`);
    console.log(`  LLM       ${llm.name}`);
    console.log(`  TTS       ${tts.name}`);
    console.log(`  质量指标  http://${HOST}:${PORT}/metrics`);
    if (degradations.length > 0) {
      console.log('');
      console.log('⚠️  降级项：');
      for (const d of degradations) console.log(`    · ${d}`);
      console.log('');
      console.log('接真实模型：');
      console.log('    ASR_PROVIDER=siliconflow ASR_API_KEY=sk-... \\');
      console.log('    LLM_PROVIDER=deepseek LLM_API_KEY=sk-... \\');
      console.log('    npm start -- --real');
      console.log('    可用供应商见  http://' + HOST + ':' + PORT + '/catalog');
    }
    console.log('');
    console.log('客户端构建时指定地址：');
    console.log(`  ./gradlew :app:assembleDebug -Pkidsai.serverUrl=ws://<局域网 IP>:${PORT}${WS_PATH}`);
  });

  const shutdown = () => {
    console.log('\n正在关闭…');
    server.close(() => process.exit(0));
    setTimeout(() => process.exit(0), 1000).unref();
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
}

// 只有直接运行时才起服务，被测试 import 时不会。
//
// 这里必须用 pathToFileURL：手工拼 `file://${path}` 在 Windows 上会少一个斜杠
// （正确形式是 file:///D:/...），于是 main() 永远不执行 ——
// 表现是「服务起来了但什么都没打印，端口也没监听」，很难一眼看出来。
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main();
}
