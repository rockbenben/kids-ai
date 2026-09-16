/**
 * 会话编排的端到端测试。
 *
 * 这里跑的是**真实的协议流**：构造与客户端完全一样的上行消息，
 * 断言服务端下发的每一条消息。所以它能同时验证两件事：
 * ```text
 * 1. 服务端的编排逻辑对不对
 * 2. 协议字段有没有写歪（写歪的话客户端会静默丢弃，最难查）
 * ```
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import { ConversationSession, splitForStreaming } from '../src/session.js';
import { MockAsrProvider } from '../src/providers/asr.js';
import { MockLlmProvider } from '../src/providers/llm.js';
import { MockTtsProvider } from '../src/providers/tts.js';
import { MessageType, ResponseAction } from '../src/protocol.js';

function pcm(ms, amplitude) {
  const samples = Math.round((ms / 1000) * 16000);
  const buffer = Buffer.alloc(samples * 2);
  for (let i = 0; i < samples; i++) {
    buffer.writeInt16LE(Math.round(Math.sin((2 * Math.PI * 300 * i) / 16000) * amplitude * 32767), i * 2);
  }
  return buffer;
}

/** 记录下发的所有消息，方便逐条断言。 */
function createHarness(overrides = {}) {
  const texts = [];
  const binaries = [];

  const session = new ConversationSession({
    sessionId: 'session_test',
    transport: {
      sendText: (text) => texts.push(JSON.parse(text)),
      sendBinary: (buffer) => binaries.push(buffer),
    },
    asr: overrides.asr ?? new MockAsrProvider(),
    llm: overrides.llm ?? new MockLlmProvider(),
    tts: overrides.tts ?? new MockTtsProvider(),
    logger: { info: () => {}, warn: () => {} },
    onMetrics: overrides.onMetrics,
  });

  /**
   * 等异步的收尾动作落地。
   *
   * `audio.end` 之后服务端要等一次 `endUtterance()`（真实实现是网络请求），
   * 所以 final 是**异步**发出的。任何「发完 audio.end 就断言」的测试
   * 都必须先 flush，否则断言的是「还没发生的事」。
   */
  const flush = () => new Promise((resolve) => setImmediate(resolve));

  return {
    session,
    texts,
    binaries,
    flush,
    types: () => texts.map((m) => m.type),
    lastOfType: (type) => [...texts].reverse().find((m) => m.type === type),
    /** 走完「孩子说了一句完整的话」 */
    async speak(text = '爸爸今天给我买了一个奥特曼', amplitude = 0.3) {
      session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 1 });
      session.handleBinary(pcm(600, amplitude));
      session.handleText({ type: MessageType.AUDIO_END, sessionId: 'session_test', seq: 2 });
      await flush();
      return text;
    },
  };
}

// ---------------------------------------------------------------------------
// 会话生命周期
// ---------------------------------------------------------------------------

test('session.start 回 session.started', () => {
  const h = createHarness();
  h.session.handleText({ type: MessageType.SESSION_START, sessionId: 'session_test' });

  assert.deepEqual(h.types(), [MessageType.SESSION_STARTED]);
  assert.equal(h.texts[0].sessionId, 'session_test');
});

test('session.stop 回 session.stopped', () => {
  const h = createHarness();
  h.session.handleText({ type: MessageType.SESSION_STOP, sessionId: 'session_test' });

  assert.deepEqual(h.types(), [MessageType.SESSION_STOPPED]);
});

test('未知消息只被忽略，不影响会话', () => {
  const h = createHarness();
  h.session.handleText({ type: 'some.future.message' });

  assert.deepEqual(h.types(), []);
});

// ---------------------------------------------------------------------------
// 识别链路
// ---------------------------------------------------------------------------

test('一段有人声的语音会先给 partial 再给 final', async () => {
  const h = createHarness();
  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 1 });
  h.session.handleBinary(pcm(600, 0.3));
  h.session.handleText({ type: MessageType.AUDIO_END, sessionId: 'session_test', seq: 2 });
  await h.flush();

  const types = h.types();
  assert.ok(types.includes(MessageType.SPEECH_PARTIAL), `应当有 partial：${types}`);
  assert.ok(types.includes(MessageType.SPEECH_FINAL), `应当有 final：${types}`);

  const final = h.lastOfType(MessageType.SPEECH_FINAL);
  assert.equal(final.isFinal, true);
  assert.ok(final.text.length > 0);
});

test('speech.started 必须出现在 partial 之前', async () => {
  // 它的语义是「检测到有人开始说话」。
  // 曾经写在识别结束时，于是客户端先收到中间结果、再收到「开始说话」——
  // 顺序反了，任何按这个顺序做状态判断的逻辑都会错。
  const h = createHarness();
  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 1 });
  h.session.handleBinary(pcm(600, 0.3));
  h.session.handleText({ type: MessageType.AUDIO_END, sessionId: 'session_test', seq: 2 });
  await h.flush();

  const types = h.types();
  const startedAt = types.indexOf(MessageType.SPEECH_STARTED);
  const partialAt = types.indexOf(MessageType.SPEECH_PARTIAL);
  const finalAt = types.indexOf(MessageType.SPEECH_FINAL);

  assert.ok(startedAt >= 0, `应当有 speech.started：${types}`);
  assert.ok(startedAt < partialAt, `speech.started 必须在 partial 之前：${types}`);
  assert.ok(startedAt < finalAt, `speech.started 必须在 final 之前：${types}`);
});

test('speech.started 每段话只发一次', async () => {
  const h = createHarness();
  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 1 });
  h.session.handleBinary(pcm(300, 0.3));
  h.session.handleBinary(pcm(300, 0.3));
  h.session.handleText({ type: MessageType.AUDIO_END, sessionId: 'session_test', seq: 2 });
  await h.flush();

  const count = h.types().filter((t) => t === MessageType.SPEECH_STARTED).length;
  assert.equal(count, 1, `每段话只该发一次：${h.types()}`);
});

test('只有噪音时不下发任何识别结果（方案 §62）', async () => {
  const h = createHarness();
  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 1 });
  h.session.handleBinary(pcm(400, 0.001));
  h.session.handleText({ type: MessageType.AUDIO_END, sessionId: 'session_test', seq: 2 });
  // 必须 flush：不 flush 的话「没有 final」是假的 —— 它只是还没发出来
  await h.flush();

  const types = h.types();
  assert.equal(types.includes(MessageType.SPEECH_FINAL), false, `噪音不该有 final：${types}`);
});

// ---------------------------------------------------------------------------
// 决策链路
// ---------------------------------------------------------------------------

test('turn.completed 会走完 ai.thinking → ai.decision → delta → done', async () => {
  const h = createHarness();

  await h.session.handleTurnCompleted({
    type: MessageType.TURN_COMPLETED,
    sessionId: 'session_test',
    seq: 1,
    text: '我今天在幼儿园画了一只恐龙',
  });

  const types = h.types();
  assert.equal(types[0], MessageType.AI_THINKING);
  assert.ok(types.includes(MessageType.AI_DECISION));
  assert.ok(types.includes(MessageType.AI_RESPONSE_DELTA));
  assert.equal(types[types.length - 1], MessageType.AI_RESPONSE_DONE);

  const done = h.lastOfType(MessageType.AI_RESPONSE_DONE);
  assert.equal(done.action, ResponseAction.QUESTION);
  assert.ok(done.text.length > 0);
  assert.equal(done.shouldContinueListening, true);
});

test('决策为 silent 时不下发文本（方案 §27）', async () => {
  const h = createHarness({ llm: new MockLlmProvider({ silentEvery: 1 }) });

  await h.session.handleTurnCompleted({
    type: MessageType.TURN_COMPLETED,
    sessionId: 'session_test',
    seq: 1,
    text: '然后我们就回家了',
  });

  const done = h.lastOfType(MessageType.AI_RESPONSE_DONE);
  assert.equal(done.action, ResponseAction.SILENT);
  assert.equal(done.text, '');
  assert.equal(h.types().includes(MessageType.AI_DECISION), false, 'silent 不该有 ai.decision');
});

test('LLM 失败时给一句兜底反馈并报错，会话不中断（方案 §66）', async () => {
  const brokenLlm = {
    name: 'broken',
    decide: async () => {
      throw new Error('超时');
    },
  };
  const h = createHarness({ llm: brokenLlm });

  await h.session.handleTurnCompleted({
    type: MessageType.TURN_COMPLETED,
    sessionId: 'session_test',
    seq: 1,
    text: '我今天很开心',
  });

  assert.ok(h.types().includes(MessageType.ERROR));
  const done = h.lastOfType(MessageType.AI_RESPONSE_DONE);
  assert.ok(done, '必须仍然给出一个决策，否则客户端会卡在 Thinking');
  assert.ok(done.text.length > 0, '兜底话术不能是空的');
});

test('上游报错时，过线的是 error.message 而不是原文', async () => {
  // ⚠️ 这条**只**守 session.js 那一行 `this.send(errorMessage(…, error.message, …))`：
  // 它验的是「发出去的是 message，不是 upstreamBody」。
  //
  // ## 它**抓不到** provider 那一行的缺陷 —— 别把它当成主守卫
  //
  // 这里的替身是手搓的（我们自己把 `upstreamBody` 挂上去），所以
  // `providers/llm.js` 里那个真正的坑（把响应体拼进 message）**绕过它**。
  // 实测：用手搓替身时，把 body 嵌回 message **全绿**。
  //
  // provider 那一侧的守卫在 `test/llm-openai.test.js`（打真的 provider +
  // 替身 fetch，返回一个带密钥回显的 401）。
  const leakedKey = 'Incorrect API key provided: sk-proj-SECRET123456';
  const brokenLlm = {
    name: 'broken',
    decide: async () => {
      const error = new Error('上游模型服务返回 HTTP 401');
      error.upstreamBody = leakedKey;
      throw error;
    },
  };
  const h = createHarness({ llm: brokenLlm });

  await h.session.handleTurnCompleted({
    type: MessageType.TURN_COMPLETED,
    sessionId: 'session_test',
    seq: 1,
    text: '我今天很开心',
  });

  const error = h.lastOfType(MessageType.ERROR);
  assert.ok(error, '要报错');
  assert.equal(
    String(error.message).includes('sk-proj-SECRET123456'),
    false,
    `过线的不能是 upstreamBody，实际：${error.message}`,
  );
  assert.ok(
    String(error.message).includes('401'),
    `状态码要留着，实际：${error.message}`,
  );
});

test('流式片段拼起来等于完整回复', () => {
  const text = '听起来你很开心呀，后来呢？';
  assert.equal(splitForStreaming(text).join(''), text);
});

// ---------------------------------------------------------------------------
// 语音合成
// ---------------------------------------------------------------------------

test('tts.request 会流式下发 PCM 并以 tts.finished 收尾', async () => {
  const h = createHarness();

  await h.session.handleTtsRequest({
    type: MessageType.TTS_REQUEST,
    sessionId: 'session_test',
    seq: 9,
    text: '后来呢？',
  });

  assert.equal(h.types()[0], MessageType.TTS_STARTED);
  assert.equal(h.types()[h.types().length - 1], MessageType.TTS_FINISHED);
  assert.ok(h.binaries.length > 0, '必须有音频帧');

  const total = h.binaries.reduce((sum, b) => sum + b.length, 0);
  assert.ok(total > 0);
  assert.equal(h.lastOfType(MessageType.TTS_FINISHED).seq, 9);

  // 音频**只能**走 Binary Frame，不能塞进 JSON（方案 §40）。
  //
  // 方案 §39 的事件列表里有 tts.chunk / audio.chunk，但 §40 明确否决了它：
  // 「不要把 PCM Base64 后塞进 JSON」。这条断言就是那次取舍的守卫 ——
  // 没有它的话，将来有人「顺手」加一个 JSON 音频事件也不会有任何东西报警。
  assert.equal(
    h.types().includes(MessageType.TTS_CHUNK),
    false,
    `TTS 音频不该出现在 JSON 消息里：${h.types()}`,
  );
  assert.equal(
    h.types().includes(MessageType.AUDIO_CHUNK),
    false,
    `音频不该出现在 JSON 消息里：${h.types()}`,
  );
});

test('空文本的 tts.request 直接收尾，不产生音频', async () => {
  const h = createHarness();

  await h.session.handleTtsRequest({
    type: MessageType.TTS_REQUEST,
    sessionId: 'session_test',
    seq: 1,
    text: '   ',
  });

  assert.deepEqual(h.types(), [MessageType.TTS_FINISHED]);
  assert.equal(h.binaries.length, 0);
});

test('TTS 失败时报错并仍然收尾，客户端不会一直等（方案 §67）', async () => {
  const brokenTts = {
    name: 'broken',
    // eslint-disable-next-line require-yield
    async *synthesize() {
      throw new Error('合成失败');
    },
  };
  const h = createHarness({ tts: brokenTts });

  await h.session.handleTtsRequest({
    type: MessageType.TTS_REQUEST,
    sessionId: 'session_test',
    seq: 1,
    text: '你好',
  });

  assert.ok(h.types().includes(MessageType.ERROR));
  assert.equal(h.types()[h.types().length - 1], MessageType.TTS_FINISHED);
});

// ---------------------------------------------------------------------------
// 指标上报（方案 §58）
// ---------------------------------------------------------------------------

test('metrics.report 会交给聚合器，且只带数字', () => {
  const received = [];
  const h = createHarness({ onMetrics: (report) => received.push(report) });

  h.session.handleText({
    type: MessageType.METRICS_REPORT,
    sessionId: 'session_test',
    payload: {
      durationMs: 60_000,
      turns: 10,
      bargeInCount: 2,
      lastBargeInLatencyMs: 40,
      spokenTurns: 8,
      interruptedTurns: 2,
    },
  });

  assert.equal(received.length, 1);
  assert.equal(received[0].turns, 10);
  assert.equal(received[0].sessionId, 'session_test');
});

test('指标上报不会回任何消息 —— 它不该影响对话', () => {
  const h = createHarness({ onMetrics: () => {} });

  h.session.handleText({
    type: MessageType.METRICS_REPORT,
    sessionId: 'session_test',
    payload: { turns: 1, bargeInCount: 0, spokenTurns: 1 },
  });

  assert.deepEqual(h.types(), []);
});

test('没有注入聚合器时，指标上报被安静地丢掉', () => {
  const h = createHarness();
  h.session.handleText({
    type: MessageType.METRICS_REPORT,
    sessionId: 'session_test',
    payload: { turns: 1 },
  });

  assert.deepEqual(h.types(), []);
});

// ---------------------------------------------------------------------------
// Barge-in：这一组是这次联调补上的协议缺口
// ---------------------------------------------------------------------------

test('tts.stop 会立刻停止下发', async () => {
  const h = createHarness({ tts: slowTts() });

  const running = h.session.handleTtsRequest({
    type: MessageType.TTS_REQUEST,
    sessionId: 'session_test',
    seq: 1,
    text: '其实恐龙生活在很久很久以前',
  });

  await tick(60);
  const framesBeforeStop = h.binaries.length;
  assert.ok(framesBeforeStop > 0, '应当已经开始下发');

  h.session.handleText({ type: MessageType.TTS_STOP, sessionId: 'session_test' });
  await running;

  await tick(80);
  assert.equal(h.binaries.length, framesBeforeStop, 'tts.stop 之后不该再有音频帧');
});

test('孩子开口（audio.start）会顶掉正在下发的 TTS —— 这就是 barge-in', async () => {
  const h = createHarness({ tts: slowTts() });

  const running = h.session.handleTtsRequest({
    type: MessageType.TTS_REQUEST,
    sessionId: 'session_test',
    seq: 1,
    text: '其实恐龙生活在很久很久以前',
  });

  await tick(60);
  const framesBefore = h.binaries.length;

  // 孩子打断了
  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 2 });
  await running;

  await tick(80);
  assert.equal(h.binaries.length, framesBefore, '打断之后不该继续下发旧音频');
});

test('新的 tts.request 会顶掉上一路', async () => {
  const h = createHarness({ tts: slowTts() });

  const first = h.session.handleTtsRequest({
    type: MessageType.TTS_REQUEST,
    sessionId: 'session_test',
    seq: 1,
    text: '第一句话很长很长很长',
  });
  await tick(60);

  const second = h.session.handleTtsRequest({
    type: MessageType.TTS_REQUEST,
    sessionId: 'session_test',
    seq: 2,
    text: '第二句话',
  });

  await Promise.all([first, second]);

  // 第二路必须正常收尾
  const finishes = h.texts.filter((m) => m.type === MessageType.TTS_FINISHED);
  assert.ok(finishes.some((m) => m.seq === 2), '新的那一路要正常收尾');
});

test('会话关闭时会停掉正在下发的 TTS（方案 §103 要求 11）', async () => {
  const h = createHarness({ tts: slowTts() });

  const running = h.session.handleTtsRequest({
    type: MessageType.TTS_REQUEST,
    sessionId: 'session_test',
    seq: 1,
    text: '其实恐龙生活在很久很久以前',
  });

  await tick(60);
  const framesBefore = h.binaries.length;

  h.session.close();
  await running;

  await tick(80);
  assert.equal(h.binaries.length, framesBefore, '关闭之后不该继续下发');
});

// ---------------------------------------------------------------------------
// 异步识别的时序
// ---------------------------------------------------------------------------

/**
 * 一个「转写很慢」的 ASR。
 *
 * 真实转写要走一次网络请求（几百毫秒到几秒），而孩子在这期间完全可能
 * 又开始说下一句。这类竞态只有把识别做成异步之后才会出现，
 * 所以必须有一个能人为控制返回时机的假 provider 来覆盖它。
 */
function slowAsr() {
  const pending = [];
  return {
    name: 'slow',
    openSession() {},
    closeSession() {},
    beginUtterance() {},
    pushAudio() {
      return null;
    },
    endUtterance() {
      return new Promise((resolve) => pending.push(resolve));
    },
    /** 让「上一段话」的识别结果现在返回。 */
    resolveNext(text) {
      const resolve = pending.shift();
      resolve?.(text ? { text, isFinal: true, confidence: 0.9, startTimeMs: 0, endTimeMs: 800 } : null);
    },
    get pendingCount() {
      return pending.length;
    },
  };
}

test('识别结果回来时孩子已经说了下一句 —— 旧结果被丢弃', async () => {
  // 不丢的话，上一句的文本会插进新一轮里，表现是「AI 答非所问」，
  // 而且两边日志都看不出问题。
  const asr = slowAsr();
  const h = createHarness({ asr });

  // 第一段话
  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 1 });
  h.session.handleBinary(pcm(600, 0.3));
  h.session.handleText({ type: MessageType.AUDIO_END, sessionId: 'session_test', seq: 2 });

  // 识别还没回来，孩子又开始说第二段（barge-in）
  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 3 });

  // 现在第一段的结果才回来
  asr.resolveNext('爸爸今天给我买了一个奥特曼');
  await h.flush();
  await h.flush();

  const finals = h.texts.filter((m) => m.type === MessageType.SPEECH_FINAL);
  assert.equal(finals.length, 0, `过期的 final 不该下发：${JSON.stringify(h.types())}`);
});

test('识别结果回来时连接已经关了 —— 不下发任何东西', async () => {
  const asr = slowAsr();
  const h = createHarness({ asr });

  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 1 });
  h.session.handleBinary(pcm(600, 0.3));
  h.session.handleText({ type: MessageType.AUDIO_END, sessionId: 'session_test', seq: 2 });

  const before = h.texts.length;
  h.session.close();
  asr.resolveNext('爸爸今天给我买了一个奥特曼');
  await h.flush();
  await h.flush();

  assert.equal(h.texts.length, before, '关闭之后不该再发消息');
});

test('识别结果是 null 时（噪音 / 静音）不下发 final，但 speech.started 已经在 partial 时发过', async () => {
  const asr = slowAsr();
  const h = createHarness({ asr });

  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 1 });
  h.session.handleBinary(pcm(600, 0.3));
  h.session.handleText({ type: MessageType.AUDIO_END, sessionId: 'session_test', seq: 2 });

  asr.resolveNext(null);
  await h.flush();

  const types = h.types();
  assert.equal(types.includes(MessageType.SPEECH_FINAL), false, `不该有 final：${types}`);
  assert.equal(types.includes(MessageType.SPEECH_PARTIAL), false, `也不该凭空有 partial：${types}`);
});

test('识别抛异常时不会打掉会话（方案 §84）', async () => {
  const asr = {
    name: 'boom',
    openSession() {},
    closeSession() {},
    beginUtterance() {},
    pushAudio() {
      return null;
    },
    endUtterance() {
      return Promise.reject(new Error('转写服务炸了'));
    },
  };
  const h = createHarness({ asr });

  h.session.handleText({ type: MessageType.AUDIO_START, sessionId: 'session_test', seq: 1 });
  h.session.handleBinary(pcm(600, 0.3));
  h.session.handleText({ type: MessageType.AUDIO_END, sessionId: 'session_test', seq: 2 });
  await h.flush();
  await h.flush();

  // 会话还能继续用
  await h.session.handleTurnCompleted({
    type: MessageType.TURN_COMPLETED,
    sessionId: 'session_test',
    seq: 3,
    text: '我今天在幼儿园画了一只恐龙',
  });
  assert.ok(
    h.types().includes(MessageType.AI_RESPONSE_DONE),
    `会话应当还能继续：${h.types()}`,
  );
});

test('audio.start 里声明的音频格式会透传给 ASR', () => {
  // 真实 ASR 靠它写 WAV 头。不透传的话，48kHz 录音会被当成 16kHz 转写。
  const seen = [];
  const asr = {
    name: 'spy',
    openSession() {},
    closeSession() {},
    beginUtterance(sessionId, format) {
      seen.push({ sessionId, format });
    },
    pushAudio() {
      return null;
    },
    endUtterance() {
      return null;
    },
  };
  const h = createHarness({ asr });

  h.session.handleText({
    type: MessageType.AUDIO_START,
    sessionId: 'session_test',
    seq: 1,
    sampleRateHz: 48000,
    channels: 1,
    encoding: 'pcm_s16le',
  });

  assert.equal(seen.length, 1);
  assert.equal(seen[0].format.sampleRateHz, 48000);
  assert.equal(seen[0].format.channels, 1);
});

test('session.start 会给 ASR 注册一个本会话的 partial 出口', () => {
  const hooks = [];
  const asr = {
    name: 'spy',
    openSession(sessionId, h) {
      hooks.push({ sessionId, hooks: h });
    },
    closeSession() {},
    beginUtterance() {},
    pushAudio() {
      return null;
    },
    endUtterance() {
      return null;
    },
  };
  const h = createHarness({ asr });
  h.session.handleText({ type: MessageType.SESSION_START, sessionId: 'session_test' });

  assert.equal(hooks.length, 1);
  assert.equal(typeof hooks[0].hooks.onPartial, 'function', '必须注册 onPartial');

  // 回调真的能把消息发出去
  hooks[0].hooks.onPartial({ text: '爸爸今天', isFinal: false, confidence: 0.5 });
  const partial = h.lastOfType(MessageType.SPEECH_PARTIAL);
  assert.equal(partial.text, '爸爸今天');
  assert.equal(h.lastOfType(MessageType.SPEECH_STARTED).sessionId, 'session_test');
});

// ---------------------------------------------------------------------------

/** 每 20ms 吐一块的 TTS，用来观察「能不能被打断」。 */
function slowTts() {
  return {
    name: 'slow',
    async *synthesize() {
      for (let i = 0; i < 60; i++) {
        await new Promise((resolve) => setTimeout(resolve, 20));
        yield Buffer.alloc(640);
      }
    },
  };
}

function tick(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}
