/**
 * 把裸 PCM 包成 WAV。
 *
 * 为什么需要：客户端上行的是**裸 PCM**（方案 §40，不做 Base64），
 * 而各家转写 API 要的是「一个音频文件」。中间需要加一层 WAV 头。
 *
 * 纯函数、无依赖，可以直接单测 —— 44 字节的头很容易写错，
 * 而写错的表现是「接口返回 400 或者识别出一堆噪音」，不容易定位。
 */

/** WAV 头固定 44 字节（标准 PCM 形态）。 */
export const WAV_HEADER_BYTES = 44;

/**
 * @param {Buffer} pcm 裸 PCM，16-bit 小端
 * @param {{ sampleRateHz?: number, channels?: number }} [format]
 * @returns {Buffer} 完整的 WAV 字节
 */
export function pcmToWav(pcm, format = {}) {
  const sampleRateHz = format.sampleRateHz ?? 16000;
  const channels = format.channels ?? 1;
  const bitsPerSample = 16;
  const blockAlign = (channels * bitsPerSample) / 8;
  const byteRate = sampleRateHz * blockAlign;

  const header = Buffer.alloc(WAV_HEADER_BYTES);
  header.write('RIFF', 0, 'ascii');
  // RIFF chunk size = 整个文件 - 前 8 字节
  header.writeUInt32LE(WAV_HEADER_BYTES - 8 + pcm.length, 4);
  header.write('WAVE', 8, 'ascii');

  header.write('fmt ', 12, 'ascii');
  header.writeUInt32LE(16, 16); // fmt chunk 长度
  header.writeUInt16LE(1, 20); // PCM
  header.writeUInt16LE(channels, 22);
  header.writeUInt32LE(sampleRateHz, 24);
  header.writeUInt32LE(byteRate, 28);
  header.writeUInt16LE(blockAlign, 32);
  header.writeUInt16LE(bitsPerSample, 34);

  header.write('data', 36, 'ascii');
  header.writeUInt32LE(pcm.length, 40);

  return Buffer.concat([header, pcm]);
}

/**
 * 判断这段 PCM 值不值得送去转写。
 *
 * 全是静音的话送过去只会浪费一次请求，还可能拿回一句幻觉出来的文本
 * （转写模型对静音输入经常「编」出内容）。所以先在本地筛一道。
 *
 * @returns {boolean}
 */
export function hasSpeechEnergy(pcm, threshold = 0.008) {
  if (pcm.length < 2) return false;
  const samples = Math.floor(pcm.length / 2);
  let sum = 0;
  for (let i = 0; i < samples; i++) {
    const value = pcm.readInt16LE(i * 2) / 32768;
    sum += value * value;
  }
  return Math.sqrt(sum / samples) >= threshold;
}
