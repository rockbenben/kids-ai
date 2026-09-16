/**
 * TTS Provider（方案 §33 / §57 / §100）。
 *
 * 必须**流式**返回 PCM：方案 §57 要求首块音频 < 700ms，
 * 等整段合成完再传，首字延迟就等于整段合成时间。
 *
 * 输出格式与客户端约定一致：**16kHz / mono / 16-bit 小端 PCM**，
 * 通过 Binary Frame 下发（方案 §40，不做 Base64）。
 */

export class TtsProvider {
  get name() {
    return 'base';
  }

  /**
   * @param {string} text
   * @param {{ voiceId?: string, speechRate?: number }} options
   * @returns {AsyncIterable<Buffer>} PCM 块
   */
  // eslint-disable-next-line require-yield
  async *synthesize(_text, _options = {}) {
    throw new Error('not implemented');
  }
}

const SAMPLE_RATE = 16000;

/**
 * 离线用的假 TTS（方案 §99 要求 12）。
 *
 * 它不合成人声，而是生成一段**柔和的提示音**：
 * ```text
 * 时长 ≈ 每个字 90ms（再按语速缩放）
 * 音高在两个字之间交替，首尾做淡入淡出，避免爆音
 * ```
 *
 * 为什么不做成静音：静音没法验证「AI 到底有没有开口」，
 * 也听不出打断是否及时。这段提示音虽然明显是合成的，
 * 但**时长是真实的** —— 所以 barge-in 的时序、播放是否被截断都能真的观察到。
 *
 * 接真实供应商时替换掉这个类即可，接口不用动。
 */
export class MockTtsProvider extends TtsProvider {
  constructor(options = {}) {
    super();
    this.msPerChar = options.msPerChar ?? 90;
    this.amplitude = options.amplitude ?? 0.12;
    this.chunkMs = options.chunkMs ?? 40;
  }

  get name() {
    return 'mock';
  }

  async *synthesize(text, options = {}) {
    const trimmed = String(text ?? '').trim();
    // 空文本不该合成出任何东西。会话层也会短路，但 Provider 自己也要守住 ——
    // 否则一旦有人直接调它，就会得到一段「凭空多出来的」音频。
    if (!trimmed) return;

    const rate = Number(options.speechRate) > 0 ? Number(options.speechRate) : 1;
    const chars = [...trimmed].length;
    const totalMs = Math.min(6000, Math.round((chars * this.msPerChar) / rate));

    const chunkSamples = Math.round((this.chunkMs / 1000) * SAMPLE_RATE);
    const totalSamples = Math.round((totalMs / 1000) * SAMPLE_RATE);

    let written = 0;
    while (written < totalSamples) {
      const count = Math.min(chunkSamples, totalSamples - written);
      const buffer = Buffer.alloc(count * 2);

      for (let i = 0; i < count; i++) {
        const index = written + i;
        const progress = index / totalSamples;

        // 两个字一换音高，听感上像在「说话」而不是一根长鸣
        const pitch = Math.floor(progress * Math.max(1, chars)) % 2 === 0 ? 440 : 554;
        const fade = Math.min(1, Math.min(progress, 1 - progress) * 12);
        const sample = Math.sin((2 * Math.PI * pitch * index) / SAMPLE_RATE) * this.amplitude * fade;

        buffer.writeInt16LE(Math.max(-32768, Math.min(32767, Math.round(sample * 32767))), i * 2);
      }

      written += count;
      yield buffer;
    }
  }
}

/**
 * 真实 TTS 的接入点。
 *
 * 红线（方案 §45）：密钥只在这里读。
 *
 * 注意：多数云端 TTS 返回的是 MP3/OGG，而客户端只吃裸 PCM。
 * 接真实供应商时需要在这一层做**解码 + 重采样**，
 * 不要把这个负担丢给客户端 —— 那会让 Android 侧多背一个解码库。
 *
 * 这段代码未经联调验证，接真实供应商时请手工验证一轮。
 */
export class HttpPcmTtsProvider extends TtsProvider {
  constructor(options = {}) {
    super();
    // 与 LLM / ASR 保持一致：允许注入 env。
    // 直接读 process.env 会让这个 provider 无法在测试里被配置，
    // 于是「配齐了所有密钥」这种场景根本测不了。
    const env = options.env ?? process.env;
    this.apiKey = options.apiKey ?? env.TTS_API_KEY;
    this.endpoint = options.endpoint ?? env.TTS_ENDPOINT;
    this.timeoutMs = options.timeoutMs ?? 6000;
  }

  get name() {
    return 'http-pcm';
  }

  get available() {
    return Boolean(this.apiKey && this.endpoint);
  }

  async *synthesize(text, options = {}) {
    if (!this.available) throw new Error('TTS_API_KEY / TTS_ENDPOINT 未配置');

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.timeoutMs);
    try {
      const response = await fetch(this.endpoint, {
        method: 'POST',
        headers: {
          'content-type': 'application/json',
          authorization: `Bearer ${this.apiKey}`,
        },
        body: JSON.stringify({
          text,
          voice: options.voiceId,
          sampleRate: SAMPLE_RATE,
          format: 'pcm_s16le',
        }),
        signal: controller.signal,
      });

      if (!response.ok) throw new Error(`TTS HTTP ${response.status}`);
      if (!response.body) throw new Error('TTS 没有返回流');

      for await (const chunk of response.body) {
        yield Buffer.from(chunk);
      }
    } finally {
      clearTimeout(timer);
    }
  }
}
