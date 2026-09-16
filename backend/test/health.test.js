/**
 * `/health` 的响应契约。
 *
 * ## 为什么单独一个文件
 *
 * 客户端**依赖这里的字段名**：
 * ```text
 * asr           用来判断「后端是不是在跑 mock」——
 *               是的话屏幕上的文字是固定台词，不是孩子说的话
 * degradations  会被逐条显示在对话页的横幅上
 * ```
 *
 * 改字段名不会报错，客户端只会**静默**丢掉这些信息 ——
 * 而丢掉之后的表现就是用户最熟悉的那句「识别不对，但不知道哪不对」。
 *
 * 所以这些字段名要像线协议一样被钉死。
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import { buildHealthResponse, buildProviders } from '../src/index.js';

const silentLogger = { info: () => {}, warn: () => {}, log: () => {} };

test('字段名是客户端依赖的契约', () => {
  const payload = buildHealthResponse({
    asr: 'mock',
    llm: 'deepseek:deepseek-chat',
    tts: 'http',
    wsPath: '/ws',
    degradations: ['ASR 降级为 mock：没配 ASR_BASE_URL'],
  });

  assert.equal(payload.ok, true);
  assert.equal(payload.asr, 'mock');
  assert.equal(payload.llm, 'deepseek:deepseek-chat');
  assert.equal(payload.tts, 'http');
  assert.equal(payload.wsPath, '/ws');
  assert.deepEqual(payload.degradations, ['ASR 降级为 mock：没配 ASR_BASE_URL']);
});

test('只暴露这几个字段，不多带东西', () => {
  // 多带字段的风险很具体：将来有人顺手把 provider 的 endpoint 或 apiKeyEnv
  // 塞进来 —— 那等于把服务端配置暴露给任何能访问 /health 的人。
  const payload = buildHealthResponse({
    asr: 'a',
    llm: 'b',
    tts: 'c',
    wsPath: '/ws',
    degradations: [],
  });

  assert.deepEqual(Object.keys(payload).sort(), [
    'asr', 'degradations', 'llm', 'ok', 'tts', 'wsPath',
  ]);
});

test('降级项是字符串数组，客户端可以直接显示', () => {
  const { degradations } = buildProviders({ real: false, env: {}, logger: silentLogger });

  assert.ok(Array.isArray(degradations));
  for (const item of degradations) {
    assert.equal(typeof item, 'string', `降级项必须是字符串：${JSON.stringify(item)}`);
    assert.ok(item.length > 0, '不该有空字符串 —— 空的一行在界面上看起来像渲染出错');
  }
});

test('后端跑 mock ASR 时 asr 字段就是 mock —— 客户端据此提醒用户', () => {
  const { asr, degradations } = buildProviders({ real: false, env: {}, logger: silentLogger });

  assert.equal(asr.name, 'mock');
  // 客户端会检查 health.asr === 'mock'，然后显示一条
  // 「屏幕上的文字是固定台词，不是孩子说的话」。
  // 后端这边同时也要在 degradations 里说明原因，两条信息互补：
  // 一条讲现象（字不对），一条讲怎么修（去配 ASR_BASE_URL）。
  assert.ok(
    degradations.some((d) => d.includes('ASR')),
    `降级项里要说清 ASR 的情况：${degradations}`,
  );
});

test('配好真实供应商时 asr 字段是真实名字、降级项为空', () => {
  const { asr, degradations } = buildProviders({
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
  assert.equal(degradations.length, 0, `配齐了不该有降级项：${degradations}`);
});
