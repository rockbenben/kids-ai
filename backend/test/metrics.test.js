/**
 * 指标聚合（方案 §58 / §59）。
 *
 * 这个文件里最重要的是**隐私那一条**：
 * 指标上报是最容易顺手塞进用户内容的地方（「加个 lastUserText 方便排查」），
 * 所以聚合器必须从类型层面就存不下 —— 而不是靠代码评审守住。
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import { MetricsAggregator } from '../src/metrics.js';

function report(overrides = {}) {
  return {
    durationMs: 60_000,
    turns: 10,
    vadFrames: 3000,
    bargeInCount: 2,
    lastBargeInLatencyMs: 40,
    // ⚠️ 这个值是**客户端报上来的**，不是后端该知道的常量。
    // 它原来是 300（方案 §63 的旧要求），而客户端早改过两次了 ——
    // 把它写进 fixture 会让「后端跟着客户端走」这件事看起来像是写死的。
    // 现在用客户端当前的值，并且有一条用例专门验「跟着变」。
    bargeInBudgetMs: 1_200,
    lastSpeechToResponseMs: 1200,
    responseLatencySamples: 8,
    spokenTurns: 8,
    interruptedTurns: 2,
    falseTurnEndRate: 0.25,
    ...overrides,
  };
}

test('空聚合器给出全 0 而不是 undefined', () => {
  const summary = new MetricsAggregator().summary();

  assert.equal(summary.sessions, 0);
  assert.equal(summary.turns, 0);
  assert.equal(summary.bargeIn.count, 0);
  assert.equal(summary.bargeIn.latencyMs.samples, 0);
  assert.equal(summary.speechToResponse.latencyMs.avg, 0);
  assert.equal(summary.falseTurnEnd.rate, 0);
});

test('累加多场会话', () => {
  const metrics = new MetricsAggregator();
  metrics.ingest(report());
  metrics.ingest(report());

  const summary = metrics.summary();
  assert.equal(summary.sessions, 2);
  assert.equal(summary.turns, 20);
  assert.equal(summary.bargeIn.count, 4);
  assert.equal(summary.falseTurnEnd.spokenTurns, 16);
  assert.equal(summary.falseTurnEnd.interruptedTurns, 4);
  assert.equal(summary.falseTurnEnd.rate, 0.25);
});

test('空会话不进统计', () => {
  // 点开又立刻退出不该把平均值拉好看
  const metrics = new MetricsAggregator();
  assert.equal(metrics.ingest(report({ turns: 0, bargeInCount: 0, spokenTurns: 0 })), false);
  assert.equal(metrics.summary().sessions, 0);
});

test('脏数据不会崩，也不会污染统计', () => {
  const metrics = new MetricsAggregator();

  assert.equal(metrics.ingest(null), false);
  assert.equal(metrics.ingest('不是对象'), false);
  assert.equal(metrics.ingest({ turns: 'abc', bargeInCount: -5 }), false);

  // 非法值当 0 处理，不会让统计变成 NaN
  metrics.ingest(report({ turns: 'abc', vadFrames: null }));
  const summary = metrics.summary();
  assert.equal(summary.turns, 0);
  assert.ok(Number.isFinite(summary.falseTurnEnd.rate));
});

// ---------------------------------------------------------------------------
// ★ 隐私：这一组是重点
// ---------------------------------------------------------------------------

test('上报里夹带的用户内容会被忽略并记录下来', () => {
  const metrics = new MetricsAggregator();

  metrics.ingest(
    report({
      // 有人为了排查问题顺手加上的字段 —— 正是要挡住的东西
      lastUserText: '爸爸今天给我买了一个奥特曼',
      lastAiText: '后来呢？',
      rawAudio: 'AAAA',
      childName: '小明',
    }),
  );

  const summary = metrics.summary();
  assert.deepEqual(
    [...summary.rejectedFields].sort(),
    ['childName', 'lastAiText', 'lastUserText', 'rawAudio'],
  );

  // 关键：这些内容**没有被存进任何地方**
  const serialized = JSON.stringify(summary);
  assert.equal(serialized.includes('奥特曼'), false);
  assert.equal(serialized.includes('小明'), false);
  assert.equal(serialized.includes('AAAA'), false);
});

test('聚合结果里不可能出现文本', () => {
  const metrics = new MetricsAggregator();
  metrics.ingest(report());

  const serialized = JSON.stringify(metrics.summary());

  // 所有叶子值要么是数字，要么是布尔/数组；不该出现任何中文字符
  assert.equal(/[\u4e00-\u9fa5]/.test(serialized), false, `聚合结果里出现了中文：${serialized}`);
});

test('正常上报不会误报「有字段被拒绝」', () => {
  const metrics = new MetricsAggregator();
  metrics.ingest(report());

  assert.deepEqual(metrics.summary().rejectedFields, []);
});

// ---------------------------------------------------------------------------
// 分位数
// ---------------------------------------------------------------------------

test('给出平均之外的分位数 —— 只看平均值会盖住尾部延迟', () => {
  const metrics = new MetricsAggregator();
  for (const latency of [800, 900, 1000, 1100, 3000]) {
    metrics.ingest(report({ lastSpeechToResponseMs: latency }));
  }

  const stats = metrics.summary().speechToResponse.latencyMs;
  assert.equal(stats.samples, 5);
  assert.equal(stats.avg, 1360);
  assert.equal(stats.p50, 1000);
  assert.equal(stats.p95, 3000);
  assert.equal(stats.max, 3000);
});

test('样本量有上限，不会无限涨（方案 §106）', () => {
  const metrics = new MetricsAggregator({ maxSamples: 10 });
  for (let i = 0; i < 100; i++) {
    metrics.ingest(report({ lastSpeechToResponseMs: 1000 + i }));
  }

  const stats = metrics.summary().speechToResponse.latencyMs;
  assert.equal(stats.samples, 10, '只保留最近的样本');
  assert.equal(stats.max, 1099, '保留的是最新的那批');
});

// ---------------------------------------------------------------------------
// §63 的预算 —— ⚠️ 预算**由客户端给**，后端不假设任何数字
// ---------------------------------------------------------------------------

test('统计打断是否落在客户端给的预算内', () => {
  const metrics = new MetricsAggregator();
  // 每次一场、每场 1 次打断 —— 这样「场次」和「打断次数」不会混在一起。
  // 延迟取三个跨在 1200 两边的值，保证「在预算内」和「超预算」都真的被走到。
  metrics.ingest(report({ bargeInCount: 1, lastBargeInLatencyMs: 40 }));
  metrics.ingest(report({ bargeInCount: 1, lastBargeInLatencyMs: 620 }));
  metrics.ingest(report({ bargeInCount: 1, lastBargeInLatencyMs: 1_500 }));

  const bargeIn = metrics.summary().bargeIn;
  assert.equal(bargeIn.count, 3);
  assert.equal(bargeIn.withinBudget, 2);
  assert.equal(bargeIn.withinBudgetRate, 0.6667);
  assert.equal(bargeIn.budgetUnknown, 0);
});

test('客户端跟着预算一起变，后端不写死数字', () => {
  // ⚠️ 这条守的是**不许再出现 `|| 300` 那种默认值**。
  //
  // 客户端把预算从 300 改成 700、又改成 1200（真机反馈驱动），
  // 而这里原来写死 `|| 300` —— 一个**过期的编出来的数**：
  // 用它算出来的 withinBudget 会把正常的打断记成超预算，看板上出现假告警。
  const metrics = new MetricsAggregator();
  metrics.ingest(report({ bargeInCount: 1, lastBargeInLatencyMs: 620, bargeInBudgetMs: 1_200 }));

  assert.equal(metrics.summary().bargeIn.withinBudget, 1, '620ms 在 1200ms 预算内');

  // 同一个延迟、预算收紧到 500 → 超预算。判据完全跟着客户端走。
  const strict = new MetricsAggregator();
  strict.ingest(report({ bargeInCount: 1, lastBargeInLatencyMs: 620, bargeInBudgetMs: 500 }));

  assert.equal(strict.summary().bargeIn.withinBudget, 0, '620ms 超出 500ms 预算');
});

test('上报里没有预算时不判，也不假装它超了预算', () => {
  // 这条是上面那条的**反面**：没有预算就不能编一个出来。
  // 编一个的话，看板上分不清「打断变慢了」和「客户端没报预算」。
  const metrics = new MetricsAggregator();
  metrics.ingest(report({ bargeInCount: 1, lastBargeInLatencyMs: 40, bargeInBudgetMs: undefined }));

  const bargeIn = metrics.summary().bargeIn;
  assert.equal(bargeIn.count, 1);
  assert.equal(bargeIn.withinBudget, 0, '判不了就不能算「在预算内」');
  assert.equal(bargeIn.budgetUnknown, 1, '但要单独计数，否则看板看不出是为什么');
  // 延迟样本照样要收 —— 那和预算无关
  assert.equal(bargeIn.latencyMs.samples, 1);
});

test('没有打断时预算达标率是 0 而不是 NaN', () => {
  const metrics = new MetricsAggregator();
  metrics.ingest(report({ bargeInCount: 0 }));

  const bargeIn = metrics.summary().bargeIn;
  assert.equal(bargeIn.count, 0);
  assert.equal(bargeIn.withinBudgetRate, 0);
});

test('reset 会清空全部累计', () => {
  const metrics = new MetricsAggregator();
  metrics.ingest(report());
  metrics.reset();

  const summary = metrics.summary();
  assert.equal(summary.sessions, 0);
  assert.equal(summary.turns, 0);
  assert.equal(summary.bargeIn.latencyMs.samples, 0);
});
