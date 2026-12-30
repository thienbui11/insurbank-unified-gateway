import assert from 'node:assert/strict';
import test from 'node:test';
import { all } from './fixtures.mjs';
import { STRANDS, moneyPath, strands } from '../../main/resources/static/claim-view.js';
import { headAt, strandOrder } from '../../main/resources/static/ribbon.js';

const counts = (order) => order.reduce((sum, { node }) => ({ ...sum, [node]: (sum[node] ?? 0) + 1 }), {});

test('mỗi mốc tách đúng số sợi, không sợi nào rời hai lần', () => {
  const order = strandOrder([{ node: 1, count: 3 }, { node: 2, count: 8 }, { node: 3, count: 5 }]);
  assert.deepEqual(counts(order), { 1: 3, 2: 8, 3: 5 });
  assert.equal(new Set(order.map((o) => o.strand)).size, 16);
  for (const { strand } of order) assert.ok(strand >= 0 && strand < STRANDS);
});

test('các sợi rời trải quanh dải, không làm thủng một mảng', () => {
  for (let count = 5; count <= 20; count++) {
    const gone = strandOrder([{ node: 2, count }]).map((o) => o.strand).sort((a, b) => a - b);
    const gaps = gone.map((strand, i) => (i ? strand - gone[i - 1] : strand + STRANDS - gone.at(-1)));
    assert.ok(Math.max(...gaps) <= 12, `${count} sợi: khoảng trống ${Math.max(...gaps)}`);
  }
});

test('thêm khoản ở mốc sau không đổi những sợi đã rời ở mốc trước', () => {
  const before = strandOrder([{ node: 2, count: 8 }]);
  const after = strandOrder([{ node: 2, count: 8 }, { node: 3, count: 2 }]);
  assert.deepEqual(after.slice(0, 8), before);
});

test('mọi hồ sơ mẫu đều vẽ được', () => {
  for (const [name, { claim }] of Object.entries(all)) {
    const path = claim.assessment && moneyPath(claim);
    if (path) assert.ok(strandOrder(strands(path)).length <= STRANDS, name);
  }
});

test('vị trí đầu dải: phần nguyên là mốc, phần lẻ là đoạn đường tới mốc sau', () => {
  const nodes = [0, 100, 200, 400, 600];
  assert.equal(headAt(0, nodes, 700), 0);
  assert.equal(headAt(1.5, nodes, 700), 150);
  assert.equal(headAt(3, nodes, 700), 400);
  assert.equal(headAt(4, nodes, 700), 700, 'tiền tới nơi thì dải chạy hết bề ngang');
});
