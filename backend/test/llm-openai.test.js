/**
 * 真实 LLM（OpenAI 兼容对话）的测试。
 *
 * ## 这个文件守的是什么
 *
 * 最要紧的一条**不是**「能不能调通」，而是 **「上游的报错原文不能过线」**：
 * 上游的错误响应体里**经常有密钥回显**（OpenAI 的 401 就是
 * 「Incorrect API key provided: sk-proj-…」），而 `providers/llm.js` 原来
 * 把它的前 200 个字符拼进了 `Error.message`。
 *
 * 那条 message 的去路是：
 * ```text
 * providers/llm.js  →  session.js 的 catch  →  errorMessage('llm_unavailable', …)
 *   →  客户端  →  降级横幅  →  「复制诊断信息」  →  用户**贴出去**
 * ```
 * 客户端那边早就想到这一层了（`DirectOpenAiLlmProvider.failure()` 的注释写着
 * 「报错里可能带密钥回显」，而且那条只进日志）—— 后端漏了同一件事。
 *
 * ⚠️ **必须打真的 provider**：手搓一个 `{ decide: async () => { throw … } }`
 * 的替身是**验不出**这条的 —— 那样测的是「session 拿到一个守规矩的 error 会怎么做」，
 * 而缺陷在 provider 那一行 `throw` 上。实测：用手搓替身时，把 body 嵌回 message
 * **全绿**（变异没被抓住）。
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import { OpenAiCompatibleLlmProvider } from '../src/providers/llm.js';
import { ResponseAction } from '../src/protocol.js';

/** 让 provider 变成 available 的最小 env。 */
const ENV = {
  LLM_PROVIDER: 'custom',
  LLM_BASE_URL: 'https://llm.test/v1/chat/completions',
  LLM_MODEL: 'test-model',
  LLM_API_KEY: 'sk-test-key',
};

/**
 * 换掉全局 fetch，并记录每次请求。
 *
 * 与 `asr-openai.test.js` 同一个做法：每个测试自己 restore，避免相互影响。
 */
function stubFetch(handler) {
  const original = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (url, options) => {
    calls.push({ url, options });
    return handler(url, options);
  };
  return { calls, restore: () => { globalThis.fetch = original; } };
}

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

/** 上游正常的回复：`content` 里是我们要的 JSON。 */
function decisionResponse(decision) {
  return jsonResponse({
    choices: [{ message: { content: JSON.stringify(decision) } }],
  });
}

function makeProvider(overrides = {}) {
  return new OpenAiCompatibleLlmProvider({ env: ENV, timeoutMs: 2_000, ...overrides });
}

test('正常回复会被解析成决策', async () => {
  // ⚠️ 这条是**下面那条的反面**。没有它的话，「provider 一调用就抛一个
  // 干净的错误」也能让「报错原文不过线」通过 —— 那样等于什么都没验。
  const stub = stubFetch(() =>
    decisionResponse({ action: 'response', text: '哇，恐龙有多大呀？', emotion: 'warm' }),
  );
  try {
    const decision = await makeProvider().decide({
      systemPrompt: '你是给小朋友讲故事的',
      userPrompt: '恐龙有多大？',
    });

    assert.equal(decision.action, ResponseAction.RESPONSE);
    assert.equal(decision.text, '哇，恐龙有多大呀？');
    // 请求要带上模型与密钥 —— 否则真实调用会 401，而这里测的是成功路径
    const sent = JSON.parse(stub.calls[0].options.body);
    assert.equal(sent.model, 'test-model');
    assert.equal(stub.calls[0].options.headers.authorization, 'Bearer sk-test-key');
  } finally {
    stub.restore();
  }
});

test('上游报错时，响应体不能进 message —— 它可能回显密钥', async () => {
  // OpenAI 的 401 响应体长这样（真实形状）。
  const upstreamBody = JSON.stringify({
    error: {
      message: 'Incorrect API key provided: sk-proj-SECRET123456. You can find your API key at https://platform.openai.com/account/api-keys.',
      type: 'invalid_request_error',
      code: 'invalid_api_key',
    },
  });
  const stub = stubFetch(() => new Response(upstreamBody, {
    status: 401,
    headers: { 'content-type': 'application/json' },
  }));

  try {
    let caught;
    try {
      await makeProvider().decide({ systemPrompt: 's', userPrompt: 'u' });
      assert.fail('401 必须抛出，不能静默');
    } catch (error) {
      caught = error;
    }

    // ① 过线的那句话里不能有任何上游内容
    assert.equal(
      caught.message.includes('sk-proj-SECRET123456'),
      false,
      `密钥片段不能进 message（它会进用户要贴出去的诊断报告），实际：${caught.message}`,
    );
    assert.equal(
      caught.message.includes('Incorrect API key'),
      false,
      `整段上游文案都不该出现，实际：${caught.message}`,
    );
    assert.equal(
      caught.message.includes('platform.openai.com'),
      false,
      `上游给的链接同理，实际：${caught.message}`,
    );

    // ② 但**状态码要留着** —— 否则用户和服务端日志都看不出是哪一类失败
    assert.ok(
      caught.message.includes('401'),
      `要留住状态码，否则这句话就成了一句空话，实际：${caught.message}`,
    );

    // ③ 原文不能丢：它得挂在 error 上，给日志用
    //    （`session.js` 的 catch 会把它打进服务端日志）
    assert.ok(
      String(caught.upstreamBody).includes('sk-proj-SECRET123456'),
      `原文要给日志留着，否则真出问题时无从下手，实际：${caught.upstreamBody}`,
    );
  } finally {
    stub.restore();
  }
});
