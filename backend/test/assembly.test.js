/**
 * Provider 装配与供应商目录的测试。
 *
 * 这一层不产出任何「AI 能力」，但它决定了一件对排查极其重要的事：
 * **用户能不能自己看出「为什么没有反应」。**
 *
 * 降级如果只体现在日志里、或者干脆不体现，用户看到的现象就是
 * 「我说话它不理我」，而真正的原因可能是「ASR 没配密钥」。
 * 所以「降级必须被明确报出来」这件事本身要测住。
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import { buildProviders } from '../src/index.js';
import { resolveAsrProvider, resolveLlmProvider, asrCatalogSummary, catalogSummary } from '../src/providers/catalog.js';

const silentLogger = { info: () => {}, warn: () => {}, log: () => {} };

// ---------------------------------------------------------------------------
// LLM 目录
// ---------------------------------------------------------------------------

test('LLM：选了供应商但不给密钥 → 不可用，且原因里说清了缺什么', () => {
  const resolved = resolveLlmProvider({ LLM_PROVIDER: 'deepseek' });

  assert.equal(resolved.available, false);
  assert.equal(resolved.endpoint, 'https://api.deepseek.com/chat/completions');
  assert.match(resolved.reason, /LLM_API_KEY/);
});

test('LLM：供应商 + 密钥齐全 → 可用，模型用默认值', () => {
  const resolved = resolveLlmProvider({ LLM_PROVIDER: 'deepseek', LLM_API_KEY: 'sk-x' });

  assert.equal(resolved.available, true);
  assert.equal(resolved.model, 'deepseek-chat');
  assert.equal(resolved.apiKey, 'sk-x');
});

test('LLM：未知供应商 → 不可用，且把可选值列出来', () => {
  const resolved = resolveLlmProvider({ LLM_PROVIDER: '不存在的供应商', LLM_API_KEY: 'sk-x' });

  assert.equal(resolved.available, false);
  assert.match(resolved.reason, /deepseek/);
});

test('LLM：自定义供应商可以不要密钥（本地推理 / Ollama）', () => {
  const resolved = resolveLlmProvider({
    LLM_PROVIDER: 'custom',
    LLM_BASE_URL: 'http://192.168.1.9:11434/v1/chat/completions',
    LLM_MODEL: 'qwen2.5',
  });

  assert.equal(resolved.available, true, '本地推理不该强制要密钥');
});

test('LLM：自定义供应商没给 base url → 不可用，原因指明缺哪个变量', () => {
  const resolved = resolveLlmProvider({ LLM_PROVIDER: 'custom', LLM_MODEL: 'x' });

  assert.equal(resolved.available, false);
  assert.match(resolved.reason, /LLM_BASE_URL/);
});

// ---------------------------------------------------------------------------
// ASR 目录
// ---------------------------------------------------------------------------

test('ASR：什么都没配 → 不可用，原因说明要设什么', () => {
  const resolved = resolveAsrProvider({});

  assert.equal(resolved.available, false);
  assert.match(resolved.reason, /ASR_BASE_URL/);
});

test('ASR：选了供应商 + 密钥 → 可用', () => {
  const resolved = resolveAsrProvider({ ASR_PROVIDER: 'siliconflow', ASR_API_KEY: 'sk-y' });

  assert.equal(resolved.available, true);
  assert.equal(resolved.endpoint, 'https://api.siliconflow.cn/v1/audio/transcriptions');
  assert.equal(resolved.model, 'FunAudioLLM/SenseVoiceSmall');
});

test('ASR：没给 ASR_API_KEY 时可以复用 LLM_API_KEY（同一家的情形很常见）', () => {
  const resolved = resolveAsrProvider({ ASR_PROVIDER: 'groq', LLM_API_KEY: 'sk-shared' });

  assert.equal(resolved.available, true);
  assert.equal(resolved.apiKey, 'sk-shared');
});

test('ASR：选了供应商但没密钥 → 不可用', () => {
  const resolved = resolveAsrProvider({ ASR_PROVIDER: 'openai' });

  assert.equal(resolved.available, false);
  assert.match(resolved.reason, /ASR_API_KEY/);
});

test('ASR：自建 Whisper 不需要密钥', () => {
  const resolved = resolveAsrProvider({
    ASR_PROVIDER: 'custom',
    ASR_BASE_URL: 'http://127.0.0.1:8000/v1/audio/transcriptions',
  });

  assert.equal(resolved.available, true);
});

test('ASR：未知供应商 → 不可用，且列出可选值', () => {
  const resolved = resolveAsrProvider({ ASR_PROVIDER: 'whisper-local' });

  assert.equal(resolved.available, false);
  assert.match(resolved.reason, /siliconflow/);
});

// ---------------------------------------------------------------------------
// 目录摘要
// ---------------------------------------------------------------------------

test('目录摘要不含任何密钥', () => {
  const llm = catalogSummary();
  const asr = asrCatalogSummary();

  assert.ok(llm.length >= 5);
  assert.ok(asr.length >= 3);

  for (const entry of [...llm, ...asr]) {
    const serialized = JSON.stringify(entry);
    assert.equal(serialized.includes('apiKeyEnv'), false, `不该暴露环境变量名：${serialized}`);
    assert.equal('apiKey' in entry, false);
  }
});

test('目录摘要里每个 ASR 供应商都给出了默认模型', () => {
  for (const entry of asrCatalogSummary()) {
    assert.ok(entry.defaultModel, `${entry.id} 缺少默认模型`);
  }
});

// ---------------------------------------------------------------------------
// 装配
// ---------------------------------------------------------------------------

test('什么都没配：ASR / LLM / TTS 全是 mock，且降级原因可见', () => {
  const { asr, llm, tts, degradations } = buildProviders({ real: false, env: {}, logger: silentLogger });

  assert.equal(asr.name, 'mock');
  assert.equal(llm.name, 'mock');
  assert.equal(tts.name, 'mock');

  // ASR 的降级必须排在最前面 —— 它是「AI 没反应」的根因
  assert.match(degradations[0], /ASR/);
  assert.ok(degradations.some((d) => /ASR_BASE_URL/.test(d)), `降级原因要说清缺什么：${degradations}`);
});

test('配了 ASR 但没加 --real：ASR 用真的，LLM/TTS 仍是 mock', () => {
  // ASR 不依赖 --real。没有它，孩子说的话根本进不来，
  // 后面的 LLM 再强也没用 —— 这是最该先接通的一环。
  const { asr, llm, degradations } = buildProviders({
    real: false,
    env: { ASR_PROVIDER: 'groq', ASR_API_KEY: 'sk-y' },
    logger: silentLogger,
  });

  assert.match(asr.name, /^openai-compat:/);
  assert.equal(llm.name, 'mock');
  assert.equal(degradations.some((d) => /ASR/.test(d)), false, `ASR 不该出现在降级里：${degradations}`);
  assert.ok(degradations.some((d) => /--real/.test(d)));
});

test('全部配齐 + --real：三个 provider 都是真的，没有降级项', () => {
  const { asr, llm, tts, degradations } = buildProviders({
    real: true,
    env: {
      ASR_PROVIDER: 'groq',
      ASR_API_KEY: 'sk-y',
      LLM_PROVIDER: 'deepseek',
      LLM_API_KEY: 'sk-x',
      TTS_API_KEY: 'sk-z',
      TTS_ENDPOINT: 'https://tts.test/speak',
    },
    logger: silentLogger,
  });

  assert.match(asr.name, /^openai-compat:/);
  assert.match(llm.name, /^deepseek:/);
  assert.notEqual(tts.name, 'mock');
  assert.deepEqual(degradations, [], `不该有降级项：${degradations}`);
});

test('ASR 配了供应商但缺密钥 → 退回 mock，且原因是「缺密钥」而不是「没配」', () => {
  // 这两种情况的排查方向完全不同：一个是「我忘了配」，
  // 一个是「我配了但变量名写错了」。原因必须能区分开。
  const { asr, degradations } = buildProviders({
    real: false,
    env: { ASR_PROVIDER: 'openai' },
    logger: silentLogger,
  });

  assert.equal(asr.name, 'mock');
  assert.ok(
    degradations.some((d) => /ASR_API_KEY/.test(d)),
    `要说清是缺密钥：${degradations}`,
  );
});
