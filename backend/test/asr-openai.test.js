/**
 * 真实 ASR（OpenAI 兼容转写）的测试。
 *
 * 这一层最容易出的错**不是**「代码跑不起来」，而是「跑起来了但结果是错的」：
 * ```text
 * WAV 头写错采样率 → 接口 200，返回一段毫不相干的文字（最难查）
 * 回调注册在全局   → A 的识别结果显示在 B 的屏幕上
 * 静音也送去转写   → 模型对静音输入会「编」出内容，AI 开始自言自语
 * ```
 * 所以下面测的主要是这几件事，而不是「happy path 能跑通」。
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import { OpenAiCompatibleAsrProvider } from '../src/providers/asr.js';
import { hasSpeechEnergy, pcmToWav, WAV_HEADER_BYTES } from '../src/providers/wav.js';

/** 造一段 PCM。sampleRate 决定时长，所以两种采样率下「同样的字节数」时长不同。 */
function pcm(ms, amplitude, sampleRateHz = 16000) {
  const samples = Math.round((ms / 1000) * sampleRateHz);
  const buffer = Buffer.alloc(samples * 2);
  for (let i = 0; i < samples; i++) {
    const value = Math.sin((2 * Math.PI * 300 * i) / sampleRateHz) * amplitude;
    buffer.writeInt16LE(Math.round(value * 32767), i * 2);
  }
  return buffer;
}

/**
 * 把全局 fetch 换掉，并记录每次请求。
 *
 * 返回 `{ calls, restore }` —— 每个测试自己 restore，避免相互影响。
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

/** 从 multipart 请求体里把 WAV 文件抠出来，用于检查头部。 */
async function extractWav(options) {
  const form = options.body;
  const file = form.get('file');
  const bytes = Buffer.from(await file.arrayBuffer());
  return { wav: bytes, name: file.name, type: file.type, form };
}

function makeProvider(overrides = {}) {
  return new OpenAiCompatibleAsrProvider({
    endpoint: 'https://asr.test/v1/audio/transcriptions',
    apiKey: 'sk-test',
    model: 'whisper-1',
    // 关掉中途转写，让每个测试只关心一件事
    interimIntervalMs: 0,
    logger: { info: () => {}, warn: () => {} },
    ...overrides,
  });
}

// ---------------------------------------------------------------------------
// WAV 封装
// ---------------------------------------------------------------------------

test('WAV 头是合法的 44 字节 PCM 头', () => {
  const raw = pcm(100, 0.5);
  const wav = pcmToWav(raw, { sampleRateHz: 16000, channels: 1 });

  assert.equal(wav.length, WAV_HEADER_BYTES + raw.length);
  assert.equal(wav.toString('ascii', 0, 4), 'RIFF');
  assert.equal(wav.toString('ascii', 8, 12), 'WAVE');
  assert.equal(wav.toString('ascii', 12, 16), 'fmt ');
  assert.equal(wav.toString('ascii', 36, 40), 'data');

  // RIFF 块大小 = 文件总长 - 前 8 字节（写错的话有些解码器直接拒收）
  assert.equal(wav.readUInt32LE(4), wav.length - 8);
  assert.equal(wav.readUInt32LE(16), 16, 'fmt 块长度固定 16');
  assert.equal(wav.readUInt16LE(20), 1, '格式码 1 = PCM');
  assert.equal(wav.readUInt16LE(22), 1, '单声道');
  assert.equal(wav.readUInt32LE(24), 16000);
  assert.equal(wav.readUInt32LE(28), 16000 * 2, 'byteRate = 采样率 × 块对齐');
  assert.equal(wav.readUInt16LE(32), 2, '块对齐 = 声道数 × 位深/8');
  assert.equal(wav.readUInt16LE(34), 16, '位深');
  assert.equal(wav.readUInt32LE(40), raw.length, 'data 块长度 = 裸 PCM 长度');
});

test('WAV 头里的采样率跟着参数走 —— 写死 16k 会让 48k 录音变成慢放', () => {
  const raw = pcm(100, 0.5, 48000);
  const wav = pcmToWav(raw, { sampleRateHz: 48000, channels: 1 });

  assert.equal(wav.readUInt32LE(24), 48000);
  assert.equal(wav.readUInt32LE(28), 48000 * 2);
});

test('hasSpeechEnergy：静音为 false，有人声为 true', () => {
  assert.equal(hasSpeechEnergy(Buffer.alloc(3200)), false);
  assert.equal(hasSpeechEnergy(pcm(200, 0.001)), false);
  assert.equal(hasSpeechEnergy(pcm(200, 0.3)), true);
  assert.equal(hasSpeechEnergy(Buffer.alloc(0)), false, '空输入不该被当成有声音');
});

// ---------------------------------------------------------------------------
// 转写链路
// ---------------------------------------------------------------------------

test('正常的一段话：送 WAV 上去，拿回文本', async () => {
  const { calls, restore } = stubFetch(() => jsonResponse({ text: '  爸爸今天给我买了一个奥特曼  ' }));
  try {
    const asr = makeProvider();
    asr.openSession('s1', {});
    asr.beginUtterance('s1', { sampleRateHz: 16000 });

    // pushAudio 必须是同步的 —— 它跑在音频管道的热路径上，不能被网络堵住
    const sync = asr.pushAudio('s1', pcm(800, 0.3));
    assert.equal(sync, null, '真实 provider 的 pushAudio 不返回中间结果');

    const transcript = await asr.endUtterance('s1');
    assert.equal(calls.length, 1);
    assert.equal(transcript.text, '爸爸今天给我买了一个奥特曼', '两端的空白要去掉');
    assert.equal(transcript.isFinal, true);

    const { wav, name, type, form } = await extractWav(calls[0].options);
    assert.equal(name, 'utterance.wav');
    assert.equal(type, 'audio/wav');
    assert.equal(wav.toString('ascii', 0, 4), 'RIFF');
    assert.equal(form.get('model'), 'whisper-1');
    assert.equal(form.get('language'), 'zh');
    assert.equal(calls[0].options.headers.authorization, 'Bearer sk-test');
  } finally {
    restore();
  }
});

test('WAV 头用的是客户端声明的采样率，不是默认值', async () => {
  // 这是真实会发生的 bug：设备录 48kHz，服务端按 16kHz 写头，
  // 接口不报错，只是识别出一堆乱码 —— 从日志里完全看不出原因。
  const { calls, restore } = stubFetch(() => jsonResponse({ text: '你好' }));
  try {
    const asr = makeProvider();
    asr.openSession('s1', {});
    asr.beginUtterance('s1', { sampleRateHz: 48000, channels: 1 });
    asr.pushAudio('s1', pcm(500, 0.3, 48000));

    await asr.endUtterance('s1');

    const { wav } = await extractWav(calls[0].options);
    assert.equal(wav.readUInt32LE(24), 48000);
  } finally {
    restore();
  }
});

test('静音不送转写 —— 模型会对静音「编」出内容', async () => {
  const { calls, restore } = stubFetch(() => jsonResponse({ text: '谢谢观看' }));
  try {
    const asr = makeProvider();
    asr.openSession('s1', {});
    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(1000, 0.0)); // 纯静音，时长够

    const transcript = await asr.endUtterance('s1');
    assert.equal(transcript, null);
    assert.equal(calls.length, 0, '静音不该产生任何请求');
  } finally {
    restore();
  }
});

test('太短的音频不送转写 —— 转不出有意义的东西，还浪费一次请求', async () => {
  const { calls, restore } = stubFetch(() => jsonResponse({ text: '嗯' }));
  try {
    const asr = makeProvider();
    asr.openSession('s1', {});
    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(100, 0.5)); // 100ms < minDurationMs(300)

    const transcript = await asr.endUtterance('s1');
    assert.equal(transcript, null);
    assert.equal(calls.length, 0);
  } finally {
    restore();
  }
});

test('接口报错时返回 null 而不是抛异常 —— 一段音频失败不该打掉会话（方案 §84）', async () => {
  const { restore } = stubFetch(() => new Response('rate limited', { status: 429 }));
  try {
    const asr = makeProvider();
    asr.openSession('s1', {});
    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(800, 0.3));

    const transcript = await asr.endUtterance('s1');
    assert.equal(transcript, null);
  } finally {
    restore();
  }
});

test('接口返回空文本时也当作「没有内容」', async () => {
  const { restore } = stubFetch(() => jsonResponse({ text: '   ' }));
  try {
    const asr = makeProvider();
    asr.openSession('s1', {});
    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(800, 0.3));

    assert.equal(await asr.endUtterance('s1'), null);
  } finally {
    restore();
  }
});

test('没配 endpoint 时 available 为 false，且不发请求', async () => {
  const { calls, restore } = stubFetch(() => jsonResponse({ text: '不该发生' }));
  try {
    const asr = new OpenAiCompatibleAsrProvider({ endpoint: null });
    assert.equal(asr.available, false);

    asr.openSession('s1', {});
    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(800, 0.3));
    assert.equal(await asr.endUtterance('s1'), null);
    assert.equal(calls.length, 0);
  } finally {
    restore();
  }
});

// ---------------------------------------------------------------------------
// 中途转写与跨会话隔离
// ---------------------------------------------------------------------------

test('说话过程中会送出 partial，且用的是本会话注册的回调', async () => {
  const { restore } = stubFetch(() => jsonResponse({ text: '爸爸今天' }));
  try {
    const asr = makeProvider({ interimIntervalMs: 300 });
    const received = [];
    asr.openSession('s1', { onPartial: (p) => received.push(p) });
    asr.beginUtterance('s1', { sampleRateHz: 16000 });

    asr.pushAudio('s1', pcm(500, 0.3)); // 500ms > 300ms → 触发一次中途转写
    await new Promise((r) => setImmediate(r)); // 让异步转写落地

    assert.equal(received.length, 1);
    assert.equal(received[0].text, '爸爸今天');
    assert.equal(received[0].isFinal, false);
  } finally {
    restore();
  }
});

test('partial 不会串到别的会话 —— 一个 provider 同时服务多条连接', async () => {
  // 曾经把回调放在构造函数上。那样 A 说的话会显示在 B 的屏幕上，
  // 而且是**静默**发生的：两边都不报错，只是内容对不上。
  const { restore } = stubFetch((url, options) => {
    // 用请求体长度区分是谁的音频，好断言「谁的回调收到谁的结果」
    return jsonResponse({ text: '来自A' });
  });
  try {
    const asr = makeProvider({ interimIntervalMs: 300 });
    const receivedA = [];
    const receivedB = [];

    asr.openSession('A', { onPartial: (p) => receivedA.push(p) });
    asr.openSession('B', { onPartial: (p) => receivedB.push(p) });
    asr.beginUtterance('A', { sampleRateHz: 16000 });

    asr.pushAudio('A', pcm(500, 0.3));
    await new Promise((r) => setImmediate(r));

    assert.equal(receivedA.length, 1);
    assert.equal(receivedB.length, 0, 'B 不该收到 A 的中间结果');
  } finally {
    restore();
  }
});

test('beginUtterance 之后回调还在 —— 一段话结束时不能把出口丢掉', async () => {
  const { restore } = stubFetch(() => jsonResponse({ text: '第一句' }));
  try {
    const asr = makeProvider({ interimIntervalMs: 300 });
    const received = [];
    asr.openSession('s1', { onPartial: (p) => received.push(p) });

    // 说两句，中间不重新 openSession
    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(500, 0.3));
    await new Promise((r) => setImmediate(r));

    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(500, 0.3));
    await new Promise((r) => setImmediate(r));

    assert.equal(received.length, 2, `第二段话也该有中间结果：${JSON.stringify(received)}`);
  } finally {
    restore();
  }
});

test('上一段话的中间结果回来晚了会被丢掉 —— 孩子可能已经开始说下一句', async () => {
  let release;
  const gate = new Promise((resolve) => { release = resolve; });
  const { restore } = stubFetch(async () => {
    await gate;
    return jsonResponse({ text: '上一句' });
  });
  try {
    const asr = makeProvider({ interimIntervalMs: 300 });
    const received = [];
    asr.openSession('s1', { onPartial: (p) => received.push(p) });

    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(500, 0.3)); // 触发中途转写，但请求被 gate 卡住

    // 请求还没回来，孩子又说了一句（barge-in）
    asr.beginUtterance('s1', { sampleRateHz: 16000 });

    release();
    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));

    assert.equal(received.length, 0, '过期的中间结果不该被送出来');
  } finally {
    restore();
  }
});

test('会话关闭后，在途的中间结果不会被送出', async () => {
  let release;
  const gate = new Promise((resolve) => { release = resolve; });
  const { restore } = stubFetch(async () => {
    await gate;
    return jsonResponse({ text: '已经没人听了' });
  });
  try {
    const asr = makeProvider({ interimIntervalMs: 300 });
    const received = [];
    asr.openSession('s1', { onPartial: (p) => received.push(p) });
    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(500, 0.3));

    asr.closeSession('s1');
    release();
    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));

    assert.equal(received.length, 0);
  } finally {
    restore();
  }
});

test('endUtterance 会把这一段从会话表里摘掉，重复调用不会再发请求', async () => {
  const { calls, restore } = stubFetch(() => jsonResponse({ text: '只有一次' }));
  try {
    const asr = makeProvider();
    asr.openSession('s1', {});
    asr.beginUtterance('s1', { sampleRateHz: 16000 });
    asr.pushAudio('s1', pcm(800, 0.3));

    await asr.endUtterance('s1');
    assert.equal(await asr.endUtterance('s1'), null);
    assert.equal(calls.length, 1);
  } finally {
    restore();
  }
});

test('没有 beginUtterance 就 endUtterance 不会炸', async () => {
  const { calls, restore } = stubFetch(() => jsonResponse({ text: '不该发生' }));
  try {
    const asr = makeProvider();
    assert.equal(await asr.endUtterance('不存在'), null);
    assert.equal(calls.length, 0);
  } finally {
    restore();
  }
});
