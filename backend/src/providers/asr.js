/**
 * ASR Provider（方案 §16 / §17 / §43）。
 *
 * 客户端只连本服务，**不直连任何 ASR 供应商** ——
 * 换供应商、隐藏密钥、做限流与成本控制都在这一层完成（方案 §38）。
 *
 * 上行的时序（与客户端 `RemoteAsrProvider` 对齐）：
 * ```text
 * audio.start { sessionId, seq, sampleRateHz, channels, encoding }
 * Binary Frame × N（裸 PCM，方案 §40）
 * audio.end   { sessionId, seq }
 * ```
 */

import { hasSpeechEnergy, pcmToWav } from './wav.js';

/** 一段语音的识别结果。 */
export class Transcript {
  constructor(text, isFinal, confidence = 0.9, startTimeMs = 0, endTimeMs = 0) {
    this.text = text;
    this.isFinal = isFinal;
    this.confidence = confidence;
    this.startTimeMs = startTimeMs;
    this.endTimeMs = endTimeMs;
  }
}

/**
 * 所有 ASR 实现都要满足的接口。
 *
 * 方法都是「同步返回、不抛异常」的：一条音频出问题不该把整个会话打掉（方案 §84）。
 */
export class AsrProvider {
  get name() {
    return 'base';
  }

  /**
   * 会话开始。
   *
   * `hooks.onPartial(partial)` 是**按会话**注册的中间结果出口。
   * 之所以不放在构造函数里：一个 provider 实例同时服务多条连接，
   * 全局回调会把 A 的识别结果发到 B 的屏幕上。
   *
   * @param {string} _sessionId
   * @param {{ onPartial?: (partial: { text: string, isFinal: boolean, confidence: number }) => void }} [_hooks]
   */
  openSession(_sessionId, _hooks) {}

  /** 会话结束，释放该会话的资源。 */
  closeSession(_sessionId) {}

  /**
   * 一段话开始。
   *
   * `format` 来自客户端的 `audio.start`（方案 §40）。
   * 必须用它，不能写死 16kHz —— 有些设备录 48kHz，
   * 按 16kHz 写进 WAV 头会变成「慢放三倍」的音频，转写结果是一堆乱码，
   * 而报错信息里完全看不出原因。
   *
   * @param {string} _sessionId
   * @param {{ sampleRateHz?: number, channels?: number }} [_format]
   */
  beginUtterance(_sessionId, _format) {}

  /**
   * 推入一块 PCM。
   *
   * **同步返回、不抛异常**：音频管道不能被网络请求堵住。
   * 中间结果通过 `openSession` 注册的 `onPartial` 异步送出。
   */
  pushAudio(_sessionId, _pcm) {
    return null;
  }

  /**
   * 一段话结束，返回最终识别结果。
   *
   * 是异步的 —— 真实转写要走一次网络请求。
   * @returns {Promise<Transcript|null>} 没识别出内容就返回 null（噪音 / 静音）
   */
  async endUtterance(_sessionId) {
    return null;
  }
}

/** 16-bit 小端 PCM 的均方根，取值 0..1。 */
export function rms(pcm) {
  if (pcm.length < 2) return 0;
  let sum = 0;
  const samples = Math.floor(pcm.length / 2);
  for (let i = 0; i < samples; i++) {
    const value = pcm.readInt16LE(i * 2) / 32768;
    sum += value * value;
  }
  return Math.sqrt(sum / samples);
}

/**
 * 离线用的假 ASR（方案 §99 要求 12）。
 *
 * 它**不真的做语音识别**，而是：
 * ```text
 * 1. 统计这一段的能量
 * 2. 能量低于阈值 → 返回 null（模拟「这是噪音/静音，没有内容」）
 * 3. 能量够 → 从脚本里取下一句作为识别结果
 * ```
 *
 * 这样做的价值：让整条链路（VAD → ASR → TurnDetector → LLM → TTS）能在
 * **没有真实供应商、没有密钥**的情况下完整跑通并被观察。
 *
 * 第 2 条不是凑数：它保证了「静音不该触发识别」这个真实行为也被覆盖，
 * 否则联调时会看到一个永远在自言自语的 AI。
 */
export class MockAsrProvider extends AsrProvider {
  constructor(options = {}) {
    super();
    this.script = options.script ?? [
      '爸爸今天给我买了一个奥特曼',
      '它有大大的眼睛和红色的身体',
      '然后我们就一起去公园玩了',
      '我今天在幼儿园画了一只恐龙',
      '老师说我画得特别好',
    ];
    this.silenceRms = options.silenceRms ?? 0.01;
    /** 每段话至少要有多少毫秒的有效音频才认为「真的说了话」。 */
    this.minSpeechMs = options.minSpeechMs ?? 120;
    this.sessions = new Map();
    this.cursor = 0;
  }

  get name() {
    return 'mock';
  }

  openSession(sessionId) {
    this.sessions.set(sessionId, {});
  }

  closeSession(sessionId) {
    this.sessions.delete(sessionId);
  }

  beginUtterance(sessionId) {
    this.sessions.set(sessionId, {
      bytes: 0,
      speechBytes: 0,
      partialSent: false,
      startMs: Date.now(),
    });
  }

  pushAudio(sessionId, pcm) {
    const state = this.sessions.get(sessionId);
    if (!state) return null;

    state.bytes += pcm.length;
    if (rms(pcm) >= this.silenceRms) {
      state.speechBytes += pcm.length;
    }

    // 说够一小会儿就吐一个中间结果，让客户端的 partial 链路也被真实走到。
    // 这里刻意只给前半句：真实的 ASR partial 就是「还会变」的。
    const speechMs = (state.speechBytes / 2 / 16000) * 1000;
    if (!state.partialSent && speechMs >= this.minSpeechMs) {
      state.partialSent = true;
      const line = this.script[this.cursor % this.script.length];
      return new Transcript(line.slice(0, Math.max(2, Math.floor(line.length / 2))), false, 0.55);
    }
    return null;
  }

  endUtterance(sessionId) {
    const state = this.sessions.get(sessionId);
    this.sessions.delete(sessionId);
    if (!state) return null;

    const speechMs = (state.speechBytes / 2 / 16000) * 1000;
    if (speechMs < this.minSpeechMs) {
      // 咳嗽 / 笑声 / 碰桌子 / 电视声 —— 没有内容，不该触发回复（方案 §62）
      return null;
    }

    const line = this.script[this.cursor % this.script.length];
    this.cursor++;
    const endMs = Date.now() - state.startMs;
    return new Transcript(line, true, 0.92, 0, endMs);
  }
}


/**
 * 真实的 ASR：走 OpenAI 兼容的转写接口。
 *
 * 覆盖 OpenAI / SiliconFlow / Groq / 自建 Whisper 等 ——
 * 它们都提供 `POST {base}/audio/transcriptions`（multipart 上传音频文件）。
 *
 * ## 与流式协议的适配
 *
 * 客户端上行的是**流式 PCM**，而转写接口是**批式**的（要完整音频文件）。
 * 这里做两层适配：
 *
 * ```text
 * 说话过程中：每隔 interimIntervalMs 把「到目前为止的音频」送去转写一次，
 *             结果通过 openSession 注册的 onPartial 回调下发 ——
 *             这样孩子能看到自己的话在屏幕上长出来
 * 说完之后：  把完整音频送去转写，结果作为 final 返回
 * ```
 *
 * 中途转写是**尽力而为**：它失败了不影响最终结果，只是少了中间反馈。
 * 默认间隔 1500ms —— 再短会明显增加成本，再长孩子会觉得没反应。
 *
 * ## 两道本地过滤
 *
 * 1. 静音不送（`hasSpeechEnergy`）—— 转写模型对静音输入经常「编」出内容；
 * 2. 太短的片段不送 —— 少于 300ms 的音频转写不出有意义的东西。
 */
export class OpenAiCompatibleAsrProvider extends AsrProvider {
  constructor(options = {}) {
    super();
    this.apiKey = options.apiKey;
    this.endpoint = options.endpoint;
    this.model = options.model ?? 'whisper-1';
    this.language = options.language ?? 'zh';
    this.sampleRateHz = options.sampleRateHz ?? 16000;
    this.interimIntervalMs = options.interimIntervalMs ?? 1500;
    this.timeoutMs = options.timeoutMs ?? 8000;
    /** 短于这个时长的音频不值得送去转写。 */
    this.minDurationMs = options.minDurationMs ?? 300;
    this.logger = options.logger ?? { info: () => {}, warn: () => {} };
    this.sessions = new Map();
  }

  get name() {
    return `openai-compat:${this.model}`;
  }

  get available() {
    return Boolean(this.endpoint);
  }

  openSession(sessionId, hooks = {}) {
    this.sessions.set(sessionId, {
      chunks: [],
      bytes: 0,
      lastInterimBytes: 0,
      interimInFlight: false,
      onPartial: hooks.onPartial,
      sampleRateHz: this.sampleRateHz,
      channels: 1,
    });
  }

  closeSession(sessionId) {
    this.sessions.delete(sessionId);
  }

  beginUtterance(sessionId, format = {}) {
    // 保留 openSession 注册的回调 —— 一段话结束时不能把出口丢掉
    const previous = this.sessions.get(sessionId);
    this.sessions.set(sessionId, {
      chunks: [],
      bytes: 0,
      lastInterimBytes: 0,
      interimInFlight: false,
      onPartial: previous?.onPartial,
      // 以客户端声明的格式为准（见基类注释），没声明才退回默认值
      sampleRateHz: format.sampleRateHz ?? previous?.sampleRateHz ?? this.sampleRateHz,
      channels: format.channels ?? previous?.channels ?? 1,
    });
  }

  pushAudio(sessionId, pcm) {
    const state = this.sessions.get(sessionId);
    if (!state) return null;

    state.chunks.push(pcm);
    state.bytes += pcm.length;

    // 中途转写：到点了就发一次，**不等待**（不能堵住音频管道）
    if (this.interimIntervalMs > 0 && !state.interimInFlight) {
      const elapsedMs = (state.bytes / 2 / state.sampleRateHz) * 1000;
      const lastMs = (state.lastInterimBytes / 2 / state.sampleRateHz) * 1000;
      if (elapsedMs - lastMs >= this.interimIntervalMs) {
        state.lastInterimBytes = state.bytes;
        state.interimInFlight = true;
        const snapshot = Buffer.concat(state.chunks);
        this.#transcribe(snapshot, state)
          .then((text) => {
            // 用**状态对象的身份**判断这段结果还新不新鲜：
            // beginUtterance / closeSession 都会把 Map 里的条目换掉，
            // 换掉了就说明这段话已经结束或会话已经关了，结果没有意义。
            if (!text || this.sessions.get(sessionId) !== state) return;
            state.onPartial?.({ text, isFinal: false, confidence: 0.5 });
          })
          .catch(() => {})
          .finally(() => {
            // 只在条目还是同一个时才复位，避免把新一轮的标志位改掉
            if (this.sessions.get(sessionId) === state) state.interimInFlight = false;
          });
      }
    }

    return null;
  }

  async endUtterance(sessionId) {
    const state = this.sessions.get(sessionId);
    this.sessions.delete(sessionId);
    if (!state || state.bytes === 0) return null;

    const audio = Buffer.concat(state.chunks);
    const durationMs = (audio.length / 2 / state.sampleRateHz) * 1000;

    // 太短 → 转写不出有意义的东西，而且会浪费一次请求
    if (durationMs < this.minDurationMs) {
      this.logger.info?.(`音频只有 ${Math.round(durationMs)}ms，跳过转写`);
      return null;
    }
    // 静音 → 转写模型对静音输入经常「编」出内容
    if (!hasSpeechEnergy(audio)) {
      this.logger.info?.('这一段没有语音能量，跳过转写');
      return null;
    }

    const text = await this.#transcribe(audio, state);
    if (!text) return null;
    return new Transcript(text, true, 0.9, 0, Math.round(durationMs));
  }

  async #transcribe(pcm, format) {
    if (!this.available) return null;

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.timeoutMs);
    try {
      // 采样率必须来自 state（客户端声明），不能写死 ——
      // 头写错了接口不会报错，只会返回一段毫不相干的文字。
      const wav = pcmToWav(pcm, {
        sampleRateHz: format?.sampleRateHz ?? this.sampleRateHz,
        channels: format?.channels ?? 1,
      });

      const form = new FormData();
      form.append('file', new Blob([wav], { type: 'audio/wav' }), 'utterance.wav');
      form.append('model', this.model);
      if (this.language) form.append('language', this.language);

      const headers = {};
      if (this.apiKey) headers.authorization = `Bearer ${this.apiKey}`;

      const response = await fetch(this.endpoint, {
        method: 'POST',
        headers,
        body: form,
        signal: controller.signal,
      });

      if (!response.ok) {
        const body = await response.text().catch(() => '');
        throw new Error(`ASR HTTP ${response.status} ${body.slice(0, 200)}`);
      }

      const body = await response.json();
      const text = String(body?.text ?? '').trim();
      return text || null;
    } catch (error) {
      // 识别失败不该让会话中断 —— 上层会当作「这一段没有文本」
      this.logger.warn?.(`转写失败：${error.message}`);
      return null;
    } finally {
      clearTimeout(timer);
    }
  }
}
