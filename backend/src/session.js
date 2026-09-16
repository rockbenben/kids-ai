/**
 * 一条连接对应一个会话（方案 §107 的 Conversation Session）。
 *
 * 它只做编排，不做判断：
 * ```text
 * 孩子说完没有 → 客户端 TurnDetector 决定（方案 §2.1）
 * 要不要回复   → LLM Provider 决定（方案 §27）
 * 安全过滤     → 客户端 SafetyFilter 决定（方案 §53）
 * ```
 * 服务端**不重复**做安全过滤，也不试图判断 turn 边界 ——
 * 那会把「什么时候该 AI 开口」这个核心判断分裂到两个地方，两边都改不动。
 */

import {
  ErrorCode,
  MessageType,
  errorMessage,
  readField,
  sessionStarted,
  sessionStopped,
  speechFinal,
  speechPartial,
  speechStarted,
  aiDecision,
  aiResponseDelta,
  aiResponseDone,
  ttsStarted,
  ttsFinished,
} from './protocol.js';

export class ConversationSession {
  /**
   * @param {{
   *   sessionId: string,
   *   transport: { sendText: (s: string) => void, sendBinary: (b: Buffer) => void },
   *   asr: import('./providers/asr.js').AsrProvider,
   *   llm: import('./providers/llm.js').LlmProvider,
   *   tts: import('./providers/tts.js').TtsProvider,
   *   logger?: { info: Function, warn: Function },
   *   onMetrics?: (report: object) => void,
   * }} deps
   */
  constructor({ sessionId, transport, asr, llm, tts, logger, onMetrics }) {
    this.sessionId = sessionId;
    this.transport = transport;
    this.asr = asr;
    this.llm = llm;
    this.tts = tts;
    this.logger = logger ?? { info: () => {}, warn: () => {} };
    /** 指标上报的出口，由 server 注入。未注入时直接丢弃。 */
    this.onMetrics = onMetrics;

    this.audioSeq = 0;
    /**
     * 第几段话。每收到一次 audio.start 自增。
     *
     * 存在的理由是一个真实竞态：`endUtterance` 现在要等一次网络请求，
     * 而孩子在这期间完全可能又开始说下一句（barge-in）。
     * 旧结果回来时必须能被认出来并丢掉 ——
     * 否则上一句的识别结果会插进新一轮对话里，表现是「AI 答非所问」。
     */
    this.utteranceSeq = 0;
    this.closed = false;
    /** speech.started 每段话只发一次，且在第一个 partial 之前。 */
    this.speechStartedSent = false;
    /** 正在流式下发的 TTS；新请求或 tts.stop 会取消它。 */
    this.ttsAbort = null;
  }

  // -----------------------------------------------------------------------
  // 上行
  // -----------------------------------------------------------------------

  handleText(raw) {
    const message = raw;
    switch (message.type) {
      case MessageType.SESSION_START:
        // onPartial 是**按会话**注册的：同一个 provider 实例服务多条连接，
        // 回调里必须绑定到本会话，否则会把别的孩子的识别结果发过来。
        this.asr.openSession(this.sessionId, {
          onPartial: (partial) => this.handlePartial(partial),
        });
        this.send(sessionStarted(this.sessionId));
        return;

      case MessageType.SESSION_STOP:
        this.asr.closeSession(this.sessionId);
        this.cancelTts();
        this.send(sessionStopped(this.sessionId));
        return;

      case MessageType.AUDIO_START:
        // 孩子开口了 —— 如果 AI 正在说话，这里就是 barge-in。
        // 客户端会同步停掉本地播放；服务端也必须立刻停止下发，
        // 否则残留的音频帧会被下一轮当成自己的音频收走。
        this.cancelTts();
        // 新的一段话开始，speech.started 的「已发」标记在这里复位
        this.speechStartedSent = false;
        this.utteranceSeq++;
        // 把客户端声明的音频格式透传下去：真实 ASR 需要它来写正确的 WAV 头
        this.asr.beginUtterance(this.sessionId, {
          sampleRateHz: message.sampleRateHz ?? undefined,
          channels: message.channels ?? undefined,
        });
        return;

      case MessageType.AUDIO_END:
        // 异步：真实转写要走一次网络请求。
        // 这里刻意不 await（handleText 是同步的），但要接住异常 ——
        // 一段音频识别失败绝不能把整条连接打掉（方案 §84）。
        this.handleUtteranceEnd().catch((error) => {
          this.logger.warn(`识别结束处理失败：${error?.message ?? error}`);
        });
        return;

      case MessageType.TURN_COMPLETED:
        this.handleTurnCompleted(message);
        return;

      case MessageType.TTS_REQUEST:
        this.handleTtsRequest(message);
        return;

      case MessageType.TTS_STOP:
        this.cancelTts();
        return;

      case MessageType.METRICS_REPORT:
        // 指标上报（方案 §58）。只交给聚合器，服务端不落任何用户内容。
        // 刻意不回任何消息 —— 上报不该影响对话，客户端也是发了就不管。
        this.onMetrics?.({
          ...(message.payload ?? {}),
          sessionId: message.sessionId,
        });
        return;

      default:
        // 未知消息只记日志，不影响会话（方案 §84）
        this.logger.warn(`未知消息类型：${message.type}`);
    }
  }

  handleBinary(pcm) {
    // mock provider 是同步吐中间结果的，真实 provider 走 onPartial 回调。
    // 两条路径都汇到 handlePartial，协议输出只有一份实现。
    const partial = this.asr.pushAudio(this.sessionId, pcm);
    if (partial) this.handlePartial(partial);
  }

  /**
   * 中间识别结果。
   *
   * speech.started 必须在第一个 partial **之前**发出 ——
   * 它的语义是「检测到有人开始说话」。
   * 曾经把它写在识别结束时，于是客户端会先收到中间结果、再收到「开始说话」，
   * 顺序反了，任何按这个顺序做状态判断的逻辑都会错。
   */
  handlePartial(partial) {
    if (this.closed || !partial?.text) return;
    if (!this.speechStartedSent) {
      this.speechStartedSent = true;
      this.send(speechStarted(this.sessionId, this.audioSeq++));
    }
    this.send(speechPartial(this.sessionId, partial.text, partial.confidence));
  }

  // -----------------------------------------------------------------------
  // 识别结束
  // -----------------------------------------------------------------------

  async handleUtteranceEnd() {
    const seq = this.utteranceSeq;
    const transcript = await this.asr.endUtterance(this.sessionId);

    // 等待期间连接可能已经关了 —— 这时发出去也没人收
    if (this.closed) return;
    // 等待期间孩子又开始说下一句了 —— 这一段的结果已经过期，丢掉
    if (this.utteranceSeq !== seq) {
      this.logger.info('这一段的结果回来时已经过期（孩子又说了一句），丢弃');
      return;
    }

    if (!transcript) {
      // 方案 §62：咳嗽 / 笑声 / 碰撞 / 电视声 —— 没有识别文本。
      // 客户端也不会因此调用 LLM（它在 onTurnEnded 里做了空文本短路），
      // 这里什么都不发即可。
      this.logger.info('这一段没有识别出内容（疑似噪音），不下发结果');
      return;
    }

    // 短句可能一个 partial 都没产生，这里补上，保证 speech.started 一定先于 final
    if (!this.speechStartedSent) {
      this.speechStartedSent = true;
      this.send(speechStarted(this.sessionId, this.audioSeq++));
    }
    this.send(
      speechFinal(
        this.sessionId,
        transcript.text,
        transcript.confidence,
        transcript.startTimeMs,
        transcript.endTimeMs,
      ),
    );
  }

  // -----------------------------------------------------------------------
  // 决策
  // -----------------------------------------------------------------------

  async handleTurnCompleted(message) {
    const userPrompt = message.text ?? '';
    const turnId = message.seq ?? readField(message, 'turnId') ?? 0;
    const systemPrompt = message.payload?.systemPrompt ?? '';

    this.send(aiThinking(this.sessionId));

    let decision;
    try {
      decision = await this.llm.decide({ systemPrompt, userPrompt, turnId });
    } catch (error) {
      // 方案 §66：LLM 不可用不能让对话卡住。回一句短反馈，让会话继续。
      //
      // ⚠️ **原文只进日志，过线的那句必须是不含上游内容的。**
      //
      // `error.message` 由 provider 保证是安全的（`providers/llm.js` 里
      // 上游响应体挂在 `error.upstreamBody` 上，不进 message）——
      // 因为这条消息会经 `errorMessage(...)` 发给客户端，在客户端进
      // **降级横幅 → 「复制诊断信息」**，而那份报告是用户要**贴出去**的。
      // 上游的错误体里经常有密钥回显（OpenAI 的 401 就是
      // 「Incorrect API key provided: sk-…」）。
      this.logger.warn(
        `LLM 失败：${error.message}${error.upstreamBody ? ` —— ${error.upstreamBody}` : ''}`,
      );
      this.send(errorMessage(ErrorCode.LLM_UNAVAILABLE, error.message, this.sessionId));
      decision = { action: 'backchannel', text: '嗯，我想听你继续说。', emotion: 'warm' };
    }

    if (!decision || decision.action === 'silent') {
      // 方案 §27：保持沉默也是一种正确的回应
      this.send(aiResponseDone(this.sessionId, 'silent', '', { shouldContinueListening: true }));
      return;
    }

    this.send(aiDecision(this.sessionId, decision.action, decision.emotion));

    // 流式片段：客户端可以据此更早启动 TTS（方案 §57）
    const text = String(decision.text ?? '');
    for (const piece of splitForStreaming(text)) {
      this.send(aiResponseDelta(this.sessionId, piece));
    }

    this.send(
      aiResponseDone(this.sessionId, decision.action, text, {
        emotion: decision.emotion,
        shouldContinueListening: decision.shouldContinueListening ?? true,
      }),
    );
  }

  // -----------------------------------------------------------------------
  // 语音合成
  // -----------------------------------------------------------------------

  async handleTtsRequest(message) {
    const seq = message.seq ?? 0;
    const text = String(message.text ?? '').trim();
    if (!text) {
      this.send(ttsFinished(this.sessionId, seq));
      return;
    }

    // 同一时刻只允许一路 TTS：新请求会顶掉旧的
    this.cancelTts();
    const controller = new AbortController();
    this.ttsAbort = controller;

    this.send(ttsStarted(this.sessionId, seq));

    try {
      const options = {
        voiceId: message.payload?.voiceId,
        speechRate: message.payload?.speechRate,
      };

      for await (const chunk of this.tts.synthesize(text, options)) {
        if (controller.signal.aborted || this.closed) return;
        if (chunk?.length) this.transport.sendBinary(chunk);
      }

      if (!controller.signal.aborted) {
        this.send(ttsFinished(this.sessionId, seq));
      }
    } catch (error) {
      // 同 LLM 那条：原文（含 `upstreamBody`）只进日志，过线的那句不含上游内容。
      // ⚠️ 这一条和上面那条必须**一起**改 —— 一条规矩只在它第一次出现的地方落实，
      // 等于没有这条规矩（`providers/tts.js` 目前的消息本来就不带响应体，
      // 但这里跟着一起守，免得将来有人给 TTS 加上 body 时只有一半被守住）。
      this.logger.warn(
        `TTS 失败：${error.message}${error.upstreamBody ? ` —— ${error.upstreamBody}` : ''}`,
      );
      this.send(errorMessage(ErrorCode.TTS_FAILED, error.message, this.sessionId));
      this.send(ttsFinished(this.sessionId, seq));
    } finally {
      if (this.ttsAbort === controller) this.ttsAbort = null;
    }
  }

  /** 停止正在下发的 TTS。幂等。 */
  cancelTts() {
    if (!this.ttsAbort) return;
    this.ttsAbort.abort();
    this.ttsAbort = null;
  }

  // -----------------------------------------------------------------------

  close() {
    this.closed = true;
    this.cancelTts();
    this.asr.closeSession(this.sessionId);
  }

  send(text) {
    if (this.closed) return;
    this.transport.sendText(text);
  }
}

/** 按标点切成几段，模拟流式输出。 */
export function splitForStreaming(text) {
  if (!text) return [];
  const parts = text.match(/[^。！？!?，,；;]+[。！？!?，,；;]?/g) ?? [text];
  return parts.filter((part) => part.length > 0);
}

function aiThinking(sessionId) {
  return JSON.stringify({ type: MessageType.AI_THINKING, sessionId });
}
