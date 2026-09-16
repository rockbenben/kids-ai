/**
 * Provider 的行为测试。
 *
 * mock 不是「随便返回点东西」—— 它们要能让整条链路被真实地观察，
 * 所以行为本身也要被测住：静音不该出文本、不是每句话都该回、音频要是合法 PCM。
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import { MockAsrProvider, rms } from '../src/providers/asr.js';
import { MockLlmProvider, isQuestion } from '../src/providers/llm.js';
import { MockTtsProvider } from '../src/providers/tts.js';
import { ResponseAction } from '../src/protocol.js';

/** 造一段 16kHz/mono/16-bit 的 PCM。 */
function pcm(ms, amplitude) {
  const samples = Math.round((ms / 1000) * 16000);
  const buffer = Buffer.alloc(samples * 2);
  for (let i = 0; i < samples; i++) {
    const value = Math.sin((2 * Math.PI * 300 * i) / 16000) * amplitude;
    buffer.writeInt16LE(Math.round(value * 32767), i * 2);
  }
  return buffer;
}

// ---------------------------------------------------------------------------
// ASR
// ---------------------------------------------------------------------------

test('rms 对静音返回 0，对满幅信号接近 1', () => {
  assert.equal(rms(Buffer.alloc(1000)), 0);
  assert.ok(rms(pcm(100, 1.0)) > 0.6);
});

test('ASR：能量太低时不出文本（方案 §62）', () => {
  const asr = new MockAsrProvider();
  asr.openSession('s1');
  asr.beginUtterance('s1');
  asr.pushAudio('s1', pcm(500, 0.001));

  // 咳嗽 / 笑声 / 碰桌子 —— 没有内容，不该触发回复
  assert.equal(asr.endUtterance('s1'), null);
});

test('ASR：说够了就给出 final 文本', () => {
  const asr = new MockAsrProvider();
  asr.openSession('s1');
  asr.beginUtterance('s1');
  asr.pushAudio('s1', pcm(600, 0.3));

  const transcript = asr.endUtterance('s1');
  assert.ok(transcript);
  assert.equal(transcript.isFinal, true);
  assert.ok(transcript.text.length > 0);
});

test('ASR：说话过程中会先给 partial，且 partial 比 final 短', () => {
  const asr = new MockAsrProvider();
  asr.openSession('s1');
  asr.beginUtterance('s1');

  const partial = asr.pushAudio('s1', pcm(400, 0.3));
  assert.ok(partial, '应当先给出中间结果');
  assert.equal(partial.isFinal, false);

  const final = asr.endUtterance('s1');
  assert.ok(final.text.length > partial.text.length, 'final 应当比 partial 完整');
});

test('ASR：连续两段话不会给出同一句', () => {
  const asr = new MockAsrProvider();
  asr.openSession('s1');

  asr.beginUtterance('s1');
  asr.pushAudio('s1', pcm(600, 0.3));
  const first = asr.endUtterance('s1');

  asr.beginUtterance('s1');
  asr.pushAudio('s1', pcm(600, 0.3));
  const second = asr.endUtterance('s1');

  assert.notEqual(first.text, second.text);
});

test('ASR：没有 beginUtterance 时 pushAudio 不会崩', () => {
  const asr = new MockAsrProvider();
  assert.equal(asr.pushAudio('不存在的会话', pcm(100, 0.3)), null);
  assert.equal(asr.endUtterance('不存在的会话'), null);
});

// ---------------------------------------------------------------------------
// LLM
// ---------------------------------------------------------------------------

test('isQuestion 能认出孩子的提问', () => {
  assert.equal(isQuestion('为什么天空是蓝色的？'), true);
  assert.equal(isQuestion('这个怎么玩呀'), true);
  assert.equal(isQuestion('今天天气很好'), false);
});

test('LLM：空文本一律沉默', async () => {
  const llm = new MockLlmProvider();
  const decision = await llm.decide({ userPrompt: '' });

  assert.equal(decision.action, ResponseAction.SILENT);
});

test('LLM：孩子提问时给出回答而不是追问（方案 §110 场景 G）', async () => {
  const llm = new MockLlmProvider();
  const decision = await llm.decide({ userPrompt: '为什么天空是蓝色的？' });

  assert.equal(decision.action, ResponseAction.RESPONSE);
  assert.ok(decision.text.length > 0);
});

test('LLM：很短的一句用 backchannel 接住', async () => {
  const llm = new MockLlmProvider();
  const decision = await llm.decide({ userPrompt: '好玩' });

  assert.equal(decision.action, ResponseAction.BACKCHANNEL);
});

test('LLM：孩子在讲故事时用追问让他继续（方案 §110 场景 E）', async () => {
  const llm = new MockLlmProvider();
  const decision = await llm.decide({ userPrompt: '我今天在幼儿园画了一只恐龙' });

  assert.equal(decision.action, ResponseAction.QUESTION);
});

test('LLM：不是每句话都该回（方案 §27）', async () => {
  const llm = new MockLlmProvider({ silentEvery: 2 });
  const actions = [];
  for (let i = 0; i < 4; i++) {
    const decision = await llm.decide({ userPrompt: '然后我们就去公园玩了' });
    actions.push(decision.action);
  }

  assert.ok(actions.includes(ResponseAction.SILENT), `应当出现过沉默：${actions}`);
});

test('LLM：回复都很短，不会被客户端裁掉（方案 §99 要求 7）', async () => {
  const llm = new MockLlmProvider();
  const inputs = [
    '为什么天空是蓝色的？',
    '什么恐龙最厉害呀',
    '我今天在幼儿园画了一只恐龙',
    '好玩',
  ];

  for (const userPrompt of inputs) {
    const decision = await llm.decide({ userPrompt });
    assert.ok(
      [...decision.text].length <= 80,
      `「${userPrompt}」的回复有 ${[...decision.text].length} 字，会被客户端裁掉`,
    );
  }
});

test('LLM：输出能直接 JSON 序列化成客户端期望的形状', async () => {
  const llm = new MockLlmProvider();
  const decision = await llm.decide({ userPrompt: '我今天很开心' });
  const json = JSON.parse(JSON.stringify(decision.toJSON()));

  assert.ok(Object.values(ResponseAction).includes(json.action));
  assert.equal(typeof json.text, 'string');
  assert.equal(typeof json.should_continue_listening, 'boolean');
});

// ---------------------------------------------------------------------------
// TTS
// ---------------------------------------------------------------------------

test('TTS：输出是合法的 16-bit 小端 PCM', async () => {
  const tts = new MockTtsProvider();
  const chunks = [];
  for await (const chunk of tts.synthesize('后来呢？')) chunks.push(chunk);

  assert.ok(chunks.length > 0);
  for (const chunk of chunks) {
    assert.equal(chunk.length % 2, 0, '16-bit PCM 的字节数必须是偶数');
  }
});

test('TTS：时长随文本长度增长，且与语速成反比', async () => {
  const tts = new MockTtsProvider();

  const short = await collectBytes(tts, '嗯嗯。');
  const long = await collectBytes(tts, '后来呢？我想听你继续说下去呀。');
  assert.ok(long > short, '文本越长音频越长');

  const fast = await collectBytes(tts, '后来呢？我想听你继续说下去呀。', { speechRate: 2 });
  assert.ok(fast < long, '语速越快音频越短');
});

test('TTS：有淡入淡出，首尾不会突然跳变（避免爆音）', async () => {
  const tts = new MockTtsProvider();
  const chunks = [];
  for await (const chunk of tts.synthesize('你好呀')) chunks.push(chunk);

  const all = Buffer.concat(chunks);
  const first = Math.abs(all.readInt16LE(0));
  assert.ok(first < 32767 * 0.2, `首个采样振幅过大（${first}），会有爆音`);
});

test('TTS：空文本不产生音频', async () => {
  const tts = new MockTtsProvider();
  assert.equal(await collectBytes(tts, ''), 0);
});

async function collectBytes(provider, text, options = {}) {
  let total = 0;
  for await (const chunk of provider.synthesize(text, options)) total += chunk.length;
  return total;
}
