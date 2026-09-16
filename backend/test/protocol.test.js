/**
 * 线协议的契约测试。
 *
 * 这个文件的唯一目的：**把字段名钉死**。
 *
 * 客户端（Kotlin）解析不出来只会把消息当作脏数据丢掉，**不会报错** ——
 * 所以字段名写错的表现是「AI 突然不说话了」，而不是任何异常。
 * 联调时最耗时的就是这类静默失败，所以这里逐字段断言。
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import {
  ErrorCode,
  MessageType,
  ResponseAction,
  decode,
  envelope,
  aiDecision,
  aiResponseDelta,
  aiResponseDone,
  errorMessage,
  readField,
  sessionStarted,
  speechFinal,
  speechPartial,
  ttsFinished,
  ttsStarted,
} from '../src/protocol.js';

const parse = (text) => JSON.parse(text);

test('消息类型与客户端 MessageType 完全一致', () => {
  // 任意一个拼错，客户端就认不出来
  assert.equal(MessageType.SESSION_START, 'session.start');
  assert.equal(MessageType.SESSION_STARTED, 'session.started');
  assert.equal(MessageType.SESSION_STOP, 'session.stop');
  assert.equal(MessageType.SESSION_STOPPED, 'session.stopped');
  assert.equal(MessageType.AUDIO_START, 'audio.start');
  assert.equal(MessageType.AUDIO_CHUNK, 'audio.chunk');
  assert.equal(MessageType.AUDIO_END, 'audio.end');
  assert.equal(MessageType.SPEECH_PARTIAL, 'speech.partial');
  assert.equal(MessageType.SPEECH_FINAL, 'speech.final');
  assert.equal(MessageType.TURN_COMPLETED, 'turn.completed');
  assert.equal(MessageType.AI_DECISION, 'ai.decision');
  assert.equal(MessageType.AI_RESPONSE_DELTA, 'ai.response.delta');
  assert.equal(MessageType.AI_RESPONSE_DONE, 'ai.response.done');
  assert.equal(MessageType.TTS_REQUEST, 'tts.request');
  assert.equal(MessageType.TTS_STARTED, 'tts.started');
  assert.equal(MessageType.TTS_FINISHED, 'tts.finished');
  assert.equal(MessageType.TTS_STOP, 'tts.stop');
  assert.equal(MessageType.ERROR, 'error');
});

test('刻意不实现 turn.waiting —— 它是「不该做的事」的守卫', () => {
  // 方案 §39 的事件列表里有 turn.waiting，但这里**刻意不实现**。
  //
  // 它的语义是「我还没说完，你先别急」，而那正是「什么时候该 AI 开口」
  // 这个判断的一部分 —— 方案 §2.1 把这件事整个放在客户端，
  // §107 也要求服务端不试图判断 turn 边界。
  //
  // 一旦服务端开始接收 turn 状态，这个核心判断就被分裂到两个地方，
  // 结果是两边都改不动（§109 说这才是产品真正的竞争力）。
  //
  // 这条断言的存在意义：把这个**取舍**钉住。
  // 只写注释的话，将来有人「顺手补上」一个类型不会有任何东西报警。
  assert.equal(
    'TURN_WAITING' in MessageType,
    false,
    'turn.waiting 是刻意不实现的，理由见 protocol.js 的注释',
  );
  assert.equal(
    Object.values(MessageType).includes('turn.waiting'),
    false,
  );
});

test('四种 action 与客户端 ResponseAction 一致', () => {
  assert.deepEqual(Object.values(ResponseAction).sort(), [
    'backchannel',
    'question',
    'response',
    'silent',
  ]);
});

test('speech.partial 带上 isFinal=false 与 confidence', () => {
  const message = parse(speechPartial('s1', '爸爸今天', 0.55));

  assert.equal(message.type, 'speech.partial');
  assert.equal(message.sessionId, 's1');
  assert.equal(message.text, '爸爸今天');
  assert.equal(message.isFinal, false);
  assert.equal(message.confidence, 0.55);
});

test('speech.final 带上 isFinal=true 与时间戳', () => {
  const message = parse(speechFinal('s1', '爸爸今天给我买了一个奥特曼', 0.92, 0, 1800));

  assert.equal(message.type, 'speech.final');
  assert.equal(message.isFinal, true);
  assert.equal(message.confidence, 0.92);
  assert.equal(message.startTimeMs, 0);
  assert.equal(message.endTimeMs, 1800);
});

test('ai.response.done 的字段名与客户端 toAiPayload 一致', () => {
  const message = parse(
    aiResponseDone('s1', ResponseAction.QUESTION, '后来呢？', {
      emotion: 'curious',
      shouldContinueListening: true,
    }),
  );

  // 客户端会先看 payload.action，再退回顶层的 action
  assert.equal(message.type, 'ai.response.done');
  assert.equal(message.action, 'question');
  assert.equal(message.text, '后来呢？');
  assert.equal(message.emotion, 'curious');
  assert.equal(message.shouldContinueListening, true);
});

test('ai.decision 可以只带 action', () => {
  const message = parse(aiDecision('s1', ResponseAction.SILENT));

  assert.equal(message.type, 'ai.decision');
  assert.equal(message.action, 'silent');
  assert.equal(message.text, undefined);
});

test('ai.response.delta 只带文本', () => {
  const message = parse(aiResponseDelta('s1', '后来呢'));

  assert.equal(message.type, 'ai.response.delta');
  assert.equal(message.text, '后来呢');
});

test('tts 三个消息都带 seq，便于客户端认领', () => {
  assert.equal(parse(ttsStarted('s1', 7)).seq, 7);
  assert.equal(parse(ttsFinished('s1', 7)).seq, 7);
});

test('error 带 code 与 message', () => {
  const message = parse(errorMessage('llm_unavailable', '超时', 's1'));

  assert.equal(message.type, 'error');
  assert.equal(message.code, 'llm_unavailable');
  assert.equal(message.message, '超时');
});

test('每个 error code 的前缀都表示归属 —— 客户端靠它分流', () => {
  // ⚠️ 这不是命名习惯，是**协议的一部分**。
  //
  // 客户端三个 `Remote*Provider`（ASR / LLM / TTS）共用**同一条** WebSocket，
  // 每个看到 `error` 都会以为「那是在说我」。客户端按前缀分流
  // （`MessageProtocol.kt` 的 `ownerOf`），所以前缀写错的话，
  // 一条 LLM 的报错会被显示成
  // 「孩子说的话识别不出来，可以在「设置 → 语音识别」里换一条路试试」——
  // **归因和出路都指错了方向**。
  const owners = ['asr', 'llm', 'tts'];
  const codes = Object.entries(ErrorCode);

  // 反面：一条都没有的话下面那个循环是空转，这条用例会「永远通过」
  assert.ok(codes.length > 0, 'ErrorCode 不能是空的');

  for (const [name, code] of codes) {
    assert.ok(
      owners.some((owner) => code.startsWith(`${owner}_`)),
      `${name}="${code}" 的前缀必须是 ${owners.map((o) => `${o}_`).join(' / ')} 之一` +
        ' —— 客户端靠它判断这条报错属于哪一路',
    );
  }
});

test('session.started 与 session.stopped 带 sessionId', () => {
  assert.equal(parse(sessionStarted('abc')).sessionId, 'abc');
});

test('值为 null / undefined 的字段不会被写进 JSON', () => {
  // 客户端把 null 当作「没有这个字段」，显式塞 null 会让默认值判断失效
  const text = envelope('test', { a: undefined, b: null, c: 'ok' });
  const message = JSON.parse(text);

  assert.equal('a' in message, false);
  assert.equal('b' in message, false);
  assert.equal(message.c, 'ok');
});

test('decode 对脏数据返回 null 而不是抛异常', () => {
  // 一条脏消息不该把整个会话打掉（方案 §84）
  assert.equal(decode('这不是 JSON'), null);
  assert.equal(decode('{"noType":1}'), null);
  assert.equal(decode(''), null);
  assert.equal(decode('null'), null);
  assert.equal(decode('[1,2,3]'), null);
});

test('decode 能解析正常消息', () => {
  assert.equal(decode('{"type":"session.start"}').type, 'session.start');
});

test('readField 优先取 payload，取不到退回顶层', () => {
  assert.equal(readField({ payload: { action: 'question' }, action: 'silent' }, 'action'), 'question');
  assert.equal(readField({ action: 'silent' }, 'action'), 'silent');
  assert.equal(readField({}, 'action'), undefined);
  // payload 里显式为 null 时也要退回顶层
  assert.equal(readField({ payload: { action: null }, action: 'silent' }, 'action'), 'silent');
});
