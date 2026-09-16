/**
 * 线协议（方案 §39 / §40 / §41）。
 *
 * 这个文件与客户端的 `network/MessageProtocol.kt` **一一对应**。
 * 两边任何一边改了字段名，联调就会静默失败（客户端解析不出来只会当作脏数据丢掉），
 * 所以这里把字段名集中在一处，并用测试钉住。
 *
 * 约定：
 * - 文本消息一律是 JSON，字段名用 camelCase（与 Kotlin 的 @SerialName 对齐）
 * - 音频一律走 **Binary Frame**，不做 Base64（方案 §40）
 */

export const MessageType = Object.freeze({
  SESSION_START: 'session.start',
  SESSION_STARTED: 'session.started',
  SESSION_STOP: 'session.stop',
  SESSION_STOPPED: 'session.stopped',

  AUDIO_START: 'audio.start',
  /**
   * 方案 §39 里列了这个类型，但 **§40 明确否决了它**：
   * 「实际生产环境建议用 Binary WebSocket Frame 发送 PCM」，
   * 并写了「不要把 PCM Base64 后塞进 JSON」。
   *
   * 保留这个常量**不是为了将来用它**，而是为了让测试能写下
   * 「我们绝不用 JSON 传音频」这句断言（见 `RemoteAsrProviderTest`）——
   * 用裸字符串写那句断言就没人知道它守的是哪条设计决定。
   *
   * ⚠️ 谁要是真的开始发这个类型，先回去读 §40。
   */
  AUDIO_CHUNK: 'audio.chunk',
  AUDIO_END: 'audio.end',

  SPEECH_STARTED: 'speech.started',
  SPEECH_PARTIAL: 'speech.partial',
  SPEECH_FINAL: 'speech.final',

  /**
   * 只保留 `turn.completed`（客户端判定「孩子说完了」，方案 §2.1）。
   *
   * 方案 §39 的事件列表里还有一个 `turn.waiting`，**这里刻意不实现**：
   * 它的语义是「我还没说完，你先别急」，而那正是「什么时候该 AI 开口」
   * 这个判断的一部分 —— 方案 §2.1 把这件事**整个**放在客户端，
   * §107 也要求服务端不试图判断 turn 边界。
   *
   * 一旦服务端开始接收 turn 状态，这个核心判断就被分裂到两个地方，
   * 结果是两边都改不动（方案 §109 说这才是产品真正的竞争力）。
   */
  TURN_COMPLETED: 'turn.completed',

  AI_THINKING: 'ai.thinking',
  AI_DECISION: 'ai.decision',
  AI_RESPONSE_DELTA: 'ai.response.delta',
  AI_RESPONSE_DONE: 'ai.response.done',
  /**
   * 方案 §39 的简写形式，等价于 [AI_RESPONSE_DONE]。
   *
   * 本后端**从不发送**它（§57 要求流式，所以用 delta + done 两个事件）。
   * 保留是因为客户端要认这个写法，好接别的后端实现 ——
   * 客户端那条分支有测试覆盖。
   */
  AI_RESPONSE: 'ai.response',

  TTS_STARTED: 'tts.started',
  TTS_REQUEST: 'tts.request',
  /**
   * 与 [AUDIO_CHUNK] 同理：§39 列了它，§40 否决了它。
   * 合成出来的音频同样走 Binary Frame。
   */
  TTS_CHUNK: 'tts.chunk',
  TTS_FINISHED: 'tts.finished',
  /** 客户端 barge-in 时发来，让服务端停止下发。 */
  TTS_STOP: 'tts.stop',

  /**
   * 会话指标上报（方案 §58）。
   * 只带数字，不含任何文本或音频。
   */
  METRICS_REPORT: 'metrics.report',

  ERROR: 'error',
});

/** 方案 §29 的四种 action。客户端无法识别的值会保守地当作 silent。 */
export const ResponseAction = Object.freeze({
  SILENT: 'silent',
  BACKCHANNEL: 'backchannel',
  QUESTION: 'question',
  RESPONSE: 'response',
});

/**
 * 拼一个下行信封。
 *
 * 只写有值的字段：客户端把 `null` 当作「没有这个字段」，
 * 显式塞 `null` 会让某些字段的默认值判断失效。
 */
export function envelope(type, fields = {}) {
  const out = { type };
  for (const [key, value] of Object.entries(fields)) {
    if (value !== undefined && value !== null) out[key] = value;
  }
  return JSON.stringify(out);
}

export function sessionStarted(sessionId) {
  return envelope(MessageType.SESSION_STARTED, { sessionId });
}

export function sessionStopped(sessionId) {
  return envelope(MessageType.SESSION_STOPPED, { sessionId });
}

export function speechStarted(sessionId, seq) {
  return envelope(MessageType.SPEECH_STARTED, { sessionId, seq });
}

export function speechPartial(sessionId, text, confidence = 0.6) {
  return envelope(MessageType.SPEECH_PARTIAL, {
    sessionId,
    text,
    isFinal: false,
    confidence,
  });
}

export function speechFinal(sessionId, text, confidence = 0.92, startTimeMs = 0, endTimeMs = 0) {
  return envelope(MessageType.SPEECH_FINAL, {
    sessionId,
    text,
    isFinal: true,
    confidence,
    startTimeMs,
    endTimeMs,
  });
}

/** 先说「我打算怎么回」，让客户端能提前准备（方案 §29）。 */
export function aiDecision(sessionId, action, emotion) {
  return envelope(MessageType.AI_DECISION, { sessionId, action, emotion });
}

export function aiResponseDelta(sessionId, text) {
  return envelope(MessageType.AI_RESPONSE_DELTA, { sessionId, text });
}

export function aiResponseDone(sessionId, action, text, options = {}) {
  return envelope(MessageType.AI_RESPONSE_DONE, {
    sessionId,
    action,
    text,
    emotion: options.emotion,
    shouldContinueListening: options.shouldContinueListening ?? true,
  });
}

export function ttsStarted(sessionId, seq) {
  return envelope(MessageType.TTS_STARTED, { sessionId, seq });
}

export function ttsFinished(sessionId, seq) {
  return envelope(MessageType.TTS_FINISHED, { sessionId, seq });
}

export function errorMessage(code, message, sessionId) {
  return envelope(MessageType.ERROR, { sessionId, code, message });
}

/**
 * 服务端报错的 `code`。
 *
 * ## ⚠️ 前缀表示**归属**，这不是命名习惯，是协议的一部分
 *
 * ```text
 * asr_*  语音识别
 * llm_*  对话模型
 * tts_*  语音合成
 * ```
 *
 * 客户端三个 `Remote*Provider`（ASR / LLM / TTS）**共用同一条 WebSocket**，
 * 每个都订阅了这条连接的消息。没有归属信息的话，每个看到 `error`
 * 都会以为「那是在说我」—— 实测过：后端发 `llm_unavailable`
 * （用户的对话密钥填错了），客户端把它显示成
 * 「孩子说的话识别不出来，可以在「设置 → 语音识别」里换一条路试试」，
 * **归因和出路都指错了方向**。
 *
 * 客户端按前缀分流（见 `MessageProtocol.kt` 的 `ownerOf`），
 * 所以**这个前缀是硬约束**，由 `test/protocol.test.js` 守着 ——
 * 加新 code 时前缀写错，那条用例会红。
 */
export const ErrorCode = Object.freeze({
  LLM_UNAVAILABLE: 'llm_unavailable',
  TTS_FAILED: 'tts_failed',
});

/**
 * 解析上行消息。
 *
 * 与客户端一样：解析失败返回 `null` 而不是抛异常 ——
 * 一条脏消息不该把整个会话打掉（方案 §84）。
 */
export function decode(raw) {
  try {
    const parsed = JSON.parse(raw);
    if (typeof parsed?.type !== 'string') return null;
    return parsed;
  } catch {
    return null;
  }
}

/** 从 payload 里取字段，取不到再退回顶层（与客户端 `toAiPayload()` 的规则一致）。 */
export function readField(message, key) {
  const fromPayload = message?.payload?.[key];
  if (fromPayload !== undefined && fromPayload !== null) return fromPayload;
  return message?.[key];
}
