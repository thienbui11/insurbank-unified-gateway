import assert from 'node:assert/strict';
import test from 'node:test';
import { all, queueItem } from './fixtures.mjs';
import { claimView, ocrView, vnd } from '../../main/resources/static/claim-view.js';
import { ago, nextView, queueView, screenOf } from '../../main/resources/static/queue-view.js';

const REVIEWER = '5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a02';
const OFFICER = '5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a01';
const NOW = Date.parse('2026-12-31T08:00:00Z');
const MINUTE = 60_000;

/** Câu trả lời của API cho một danh sách hồ sơ mẫu, người xem là người duyệt. */
function queueOf(names, { me = REVIEWER, total, decidable, change = () => {} } = {}) {
  const items = names.map((name) => {
    const item = queueItem(all[name].claim);
    change(item, name);
    return item;
  });
  const mine = items.filter((item) => item.submittedBy === me).length;
  return { total: total ?? items.length, decidable: decidable ?? items.length - mine, items };
}
const rowOf = (name, change) => queueView({ queue: queueOf([name], { change }), me: REVIEWER, now: NOW }).rows[0];
/** Số tiền dùng khoảng trắng không ngắt trước ₫; test viết khoảng trắng thường cho dễ đọc. */
const plain = (text) => text?.replaceAll('\u00a0', ' ') ?? null;
const words = (row) => [plain(row.amount), plain(row.amountNote), row.reason, row.detail, row.tone];

test('trang nào mở theo địa chỉ và quyền', () => {
  const noRight = 'Tài khoản của bạn không có quyền duyệt hồ sơ.';
  const badId = 'Mã hồ sơ có dạng CLM-2026-0123456789AB';
  for (const [target, canApprove, screen, id, notice] of [
    ['', true, 'queue', null, null],
    ['', false, 'submit', null, null],
    ['duyet', true, 'queue', null, null],
    ['duyet', false, 'submit', null, noRight],
    ['nop', true, 'submit', null, null],
    ['nop', false, 'submit', null, null],
    ['clm-2026-7b3c7bf41fdc', false, 'claim', 'CLM-2026-7B3C7BF41FDC', null],
    ['CLM-2026-7B3C7BF41FDC', true, 'claim', 'CLM-2026-7B3C7BF41FDC', null],
    ['abc', true, 'submit', null, badId],
    ['abc', false, 'submit', null, badId],
  ]) {
    assert.deepEqual(screenOf(target, canApprove), { screen, id, notice }, `${target} ${canApprove}`);
  }
});

/* Mỗi dòng của bảng 7.2 trong thiết kế: tiền, ghi chú dưới tiền, lý do, chi tiết, màu. */
for (const [name, ...expected] of [
  ['e3Awaiting', '960.000 ₫', 'hóa đơn 1.200.000', 'Hóa đơn có câu ra lệnh cho AI', 'Khám ngoại trú ngày 12/11/2026, điểm nghi ngờ 30', 'wait'],
  ['h5Awaiting', 'Cần nhập số tiền', 'tối đa 55.200.000', 'Mức nghi ngờ gian lận là 45', 'Nhập viện ngày 24/10/2026, điểm nghi ngờ 45', 'wait'],
  ['h4Awaiting', 'Chỉ được từ chối', 'hóa đơn 42.250.000', 'Mức nghi ngờ gian lận là 70', 'Nhập viện ngày 11/10/2026, điểm nghi ngờ 70', 'stop'],
  ['e3Duplicate', 'Chỉ được từ chối', 'hóa đơn 1.200.000', `Hóa đơn đã được duyệt chi ở hồ sơ ${all.e3.claim.claimId}`, 'Khám ngoại trú ngày 12/11/2026, điểm nghi ngờ 30', 'stop'],
  ['e3Blurred', 'Chỉ được từ chối', null, 'Chưa đủ căn cứ để chi', 'Khám ngoại trú ngày 12/11/2026', 'stop'],
]) {
  test(`một dòng của ${name}`, () => assert.deepEqual(words(rowOf(name)), expected));
}

test('báo cáo không đọc được: vẫn có một dòng, không nói là chỉ được từ chối', () => {
  assert.deepEqual(words(rowOf('e3Awaiting', (item) => { item.assessment = null; })),
    ['Chưa có số', null, 'Không đọc được báo cáo thẩm định, cần báo bộ phận kỹ thuật', 'Khám ngoại trú ngày 12/11/2026', 'stop']);
});

test('danh sách và trang hồ sơ nói cùng một điều về mọi hồ sơ mẫu đang chờ', () => {
  const waiting = Object.entries(all).filter(([, { claim }]) => claim.status === 'AWAITING_REVIEW');
  assert.ok(waiting.length >= 8);
  for (const [name, { claim, ocr, payout }] of waiting) {
    const row = rowOf(name);
    const v = claimView({ claim, ocr: ocrView(ocr.status === 410 ? 410 : 200, ocr), payout, canApprove: true, me: REVIEWER });
    assert.equal(row.id, v.id, name);
    assert.equal(row.amount === 'Chỉ được từ chối', v.review.mode === 'rejectOnly', name);
    if (v.review.suggested !== null) assert.equal(row.amount, vnd(v.review.suggested), name);
    if (v.review.mode === 'approve') assert.ok(v.note.startsWith(row.reason), `${name}: ${v.note} / ${row.reason}`);
  }
});

test('lý do còn lại: không có dữ liệu tài khoản, chưa xác nhận hóa đơn, không rõ', () => {
  const clean = (item) => Object.assign(item.assessment, { signals: [], fraudScore: 10 });
  assert.equal(rowOf('e3Awaiting', (item) => { clean(item); item.behaviorStatus = 'UNAVAILABLE'; }).reason, 'Không lấy được dữ liệu tài khoản từ ngân hàng');
  assert.equal(rowOf('e3Awaiting', (item) => { clean(item); item.invoice.check = 'UNVERIFIED'; }).reason, 'Chưa xác nhận được với hệ thống hóa đơn điện tử');
  assert.equal(rowOf('e3Awaiting', (item) => { clean(item); item.invoice.check = 'VERIFIED'; }).reason, 'Hồ sơ này cần người duyệt');
});

test('hồ sơ của chính người xem nằm riêng và không tính vào số chờ mình', () => {
  const queue = queueOf(['e3Awaiting', 'h4Awaiting', 'h5Awaiting'], {
    change: (item, name) => { item.submittedBy = name === 'h5Awaiting' ? REVIEWER : OFFICER; },
  });
  const view = queueView({ queue, me: REVIEWER, now: NOW });
  assert.equal(view.headline, '2 hồ sơ chờ bạn duyệt');
  assert.equal(view.count, 2);
  assert.deepEqual(view.rows.map((row) => row.id), ['e3Awaiting', 'h4Awaiting'].map((name) => all[name].claim.claimId));
  assert.deepEqual(view.own.map((row) => row.id), [all.h5Awaiting.claim.claimId]);
  assert.equal(plain(view.own[0].amount), 'Cần nhập số tiền');
});

test('chỉ còn hồ sơ tự nộp: tiêu đề nói không có gì chờ mình, nhóm cuối vẫn hiện', () => {
  const view = queueView({ queue: queueOf(['e3Awaiting'], { me: OFFICER }), me: OFFICER, now: NOW });
  assert.equal(view.headline, 'Không có hồ sơ nào chờ bạn duyệt');
  assert.equal(view.note, 'Hồ sơ mới cần người duyệt sẽ tự hiện ở đây.');
  assert.deepEqual([view.count, view.rows.length, view.own.length], [0, 0, 1]);
});

test('không có hồ sơ nào', () => {
  assert.deepEqual(queueView({ queue: { total: 0, decidable: 0, items: [] }, me: REVIEWER, now: NOW }), {
    headline: 'Không có hồ sơ nào chờ bạn duyệt', note: 'Hồ sơ mới cần người duyệt sẽ tự hiện ở đây.', count: 0, more: null, rows: [], own: [],
  });
});

test('dòng phụ nói hồ sơ lâu nhất đã chờ bao lâu, đổi theo giờ', () => {
  const at = (minutes) => queueView({
    queue: queueOf(['e3Awaiting', 'h4Awaiting'], { change: (item, name) => { item.createdAt = new Date(NOW - (name === 'e3Awaiting' ? minutes : 0) * MINUTE).toISOString(); } }),
    me: REVIEWER, now: NOW,
  }).note;
  assert.equal(at(134), 'Hồ sơ lâu nhất nộp 2 giờ 14 phút trước.');
  assert.equal(at(0), 'Hồ sơ lâu nhất vừa được nộp.');
});

test('hồ sơ thiếu số tiền, điểm, tín hiệu, hoặc assessment là null, vẫn có một dòng, không in undefined hay NaN', () => {
  const changes = {
    'không có tín hiệu': (item) => { item.assessment.signals = []; },
    'không có điểm': (item) => { item.assessment.fraudScore = null; },
    'không có số tiền': (item) => { Object.assign(item.assessment, { claimedAmount: null, coveredAmount: null, approvedAmount: null }); },
    'không có điều khoản': (item) => { item.assessment.citedClauses = []; },
    'không có báo cáo': (item) => { item.assessment = null; },
    'hồ sơ trước V7': (item) => { item.invoice = null; item.behaviorStatus = null; },
    'quyền lợi lạ': (item) => { item.benefit = 'NEW_BENEFIT'; },
    'tín hiệu lạ': (item) => { item.assessment.signals = ['NEW_SIGNAL']; },
  };
  for (const name of ['e3Awaiting', 'h4Awaiting', 'h5Awaiting', 'e3Duplicate', 'e3Blurred']) {
    for (const [what, change] of Object.entries(changes)) {
      const row = rowOf(name, (item) => { if (item.assessment) change(item); });
      const text = [row.amount, row.amountNote ?? '', row.reason, row.detail].join(' | ');
      assert.ok(row.amount && row.reason && row.detail, `${name}, ${what}`);
      assert.doesNotMatch(text, /undefined|NaN|null|\[object|chưa tính được/, `${name}, ${what}`);
    }
  }
});

test('thời gian: vừa xong, phút, giờ, ngày; đồng hồ máy chạy chậm thì không ra số âm', () => {
  const past = (minutes) => ago(new Date(NOW - minutes * MINUTE).toISOString(), NOW);
  assert.equal(past(0), 'vừa xong');
  assert.equal(past(-5), 'vừa xong');
  assert.equal(past(1), '1 phút trước');
  assert.equal(past(48), '48 phút trước');
  assert.equal(past(60), '1 giờ trước');
  assert.equal(past(134), '2 giờ 14 phút trước');
  assert.equal(past(25 * 60), '1 ngày trước');
  assert.equal(past(73 * 60), '3 ngày trước');
});

test('hơn 50 hồ sơ thì nói rõ đang hiện bao nhiêu', () => {
  const names = Array.from({ length: 50 }, () => 'e3Awaiting');
  const view = queueView({ queue: queueOf(names, { total: 73, decidable: 73 }), me: REVIEWER, now: NOW });
  assert.equal(view.headline, '73 hồ sơ chờ bạn duyệt');
  assert.equal(view.count, 73);
  assert.equal(view.more, 'Đang hiện 50 hồ sơ nộp sớm nhất.');
  assert.equal(queueView({ queue: queueOf(names), me: REVIEWER, now: NOW }).more, null);
});

test('hồ sơ kế tiếp: bỏ hồ sơ vừa quyết định và hồ sơ tự nộp', () => {
  const id = (name) => all[name].claim.claimId;
  const names = ['e3Awaiting', 'h4Awaiting', 'h5Awaiting'];
  const mine = (item, name) => { item.submittedBy = name === 'h5Awaiting' ? REVIEWER : OFFICER; };
  const next = (queue, current) => nextView({ queue, me: REVIEWER, current });

  assert.deepEqual(next(queueOf(names, { change: mine }), 'CLM-2026-000000000000'), { text: 'Còn 2 hồ sơ chờ bạn.', id: id('e3Awaiting') });
  // Câu trả lời có thể được lập trước khi quyết định vừa ghi xong
  assert.deepEqual(next(queueOf(names, { change: mine }), id('e3Awaiting')), { text: 'Còn 1 hồ sơ chờ bạn.', id: id('h4Awaiting') });
  assert.deepEqual(next(queueOf(['h5Awaiting'], { change: mine }), id('e3Awaiting')), { text: 'Không còn hồ sơ nào chờ bạn duyệt.', id: null });
});

test('hồ sơ kế tiếp: người khác quyết định trước thì nói ra, kể cả khi chưa hỏi được danh sách', () => {
  const queue = queueOf(['h4Awaiting']);
  const next = (decidedBy, answer = queue) => nextView({ queue: answer, me: REVIEWER, current: null, decidedBy });
  const id = all.h4Awaiting.claim.claimId;
  assert.deepEqual(next(OFFICER), { text: 'Người khác vừa quyết định hồ sơ này. Còn 1 hồ sơ chờ bạn.', id });
  assert.deepEqual(next(OFFICER, null), { text: 'Người khác vừa quyết định hồ sơ này.', id: null });
  assert.deepEqual(next(REVIEWER), { text: 'Còn 1 hồ sơ chờ bạn.', id });
  assert.equal(next(REVIEWER, null), null);
  assert.equal(next(null).text, 'Còn 1 hồ sơ chờ bạn.', 'không rõ ai quyết định thì không đoán');
});

test('hồ sơ kế tiếp bỏ qua hồ sơ có báo cáo hỏng khi còn hồ sơ khác: mở nó ra chỉ thấy lỗi', () => {
  const broken = (item, name) => { if (name === 'e3Awaiting') item.assessment = null; };
  const next = (names) => nextView({ queue: queueOf(names, { change: broken }), me: REVIEWER, current: null });
  assert.deepEqual(next(['e3Awaiting', 'h4Awaiting']), { text: 'Còn 2 hồ sơ chờ bạn.', id: all.h4Awaiting.claim.claimId });
  assert.equal(next(['e3Awaiting']).id, all.e3Awaiting.claim.claimId);
});
